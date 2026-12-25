"""Vault cifrato con crypto-shredding (AES-256-GCM + chiave per file protetta da DPAPI).

Nessun prompt, EXIF o metadato viene salvato. Su SSD/UFS la sovrascrittura fisica non e'
garantita: l'eliminazione sicura si basa sulla distruzione della chiave univoca del file.
"""

from __future__ import annotations

import ctypes
import hashlib
import json
import os
import platform
import secrets
import struct
import threading
import time
import zlib
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM
from cryptography.hazmat.primitives.kdf.pbkdf2 import PBKDF2HMAC
from cryptography.hazmat.primitives import hashes

from config import VAULT_DIR

_TIMERS: dict[str, threading.Timer] = {}
LOCK = threading.RLock()


def secure_zero(buf: bytearray | memoryview) -> None:
    """Azzeramento esplicito in memoria prima del rilascio."""
    n = len(buf)
    if n <= 0:
        return
    try:
        ctypes.memset(ctypes.addressof(ctypes.c_char.from_buffer(buf)), 0, n)
    except (TypeError, ValueError, BufferError):
        for i in range(n):
            buf[i] = 0


def _dpapi_protect(data: bytes) -> bytes:
    if platform.system() != "Windows":
        raise RuntimeError("DPAPI disponibile solo su Windows")
    from ctypes import wintypes

    class DATA_BLOB(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_ubyte))]

    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    crypt32.CryptProtectData.argtypes = [
        ctypes.POINTER(DATA_BLOB), wintypes.LPCWSTR, ctypes.POINTER(DATA_BLOB),
        ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(DATA_BLOB),
    ]
    crypt32.CryptProtectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.restype = ctypes.c_void_p

    src = (ctypes.c_ubyte * len(data)).from_buffer_copy(data)
    blob_in = DATA_BLOB(len(data), src)
    blob_out = DATA_BLOB()
    if not crypt32.CryptProtectData(ctypes.byref(blob_in), "LocalImageWorkbenchVault", None, None, None, 0, ctypes.byref(blob_out)):
        raise OSError("CryptProtectData fallita")
    out = ctypes.string_at(blob_out.pbData, blob_out.cbData)
    kernel32.LocalFree(blob_out.pbData)
    return out


def _dpapi_unprotect(data: bytes) -> bytes:
    if platform.system() != "Windows":
        raise RuntimeError("DPAPI disponibile solo su Windows")
    from ctypes import wintypes

    class DATA_BLOB(ctypes.Structure):
        _fields_ = [("cbData", wintypes.DWORD), ("pbData", ctypes.POINTER(ctypes.c_ubyte))]

    crypt32 = ctypes.windll.crypt32
    kernel32 = ctypes.windll.kernel32
    crypt32.CryptUnprotectData.argtypes = [
        ctypes.POINTER(DATA_BLOB), ctypes.POINTER(wintypes.LPWSTR), ctypes.POINTER(DATA_BLOB),
        ctypes.c_void_p, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(DATA_BLOB),
    ]
    crypt32.CryptUnprotectData.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]

    src = (ctypes.c_ubyte * len(data)).from_buffer_copy(data)
    blob_in = DATA_BLOB(len(data), src)
    blob_out = DATA_BLOB()
    desc = wintypes.LPWSTR()
    if not crypt32.CryptUnprotectData(ctypes.byref(blob_in), ctypes.byref(desc), None, None, None, 0, ctypes.byref(blob_out)):
        raise OSError("CryptUnprotectData fallita")
    out = ctypes.string_at(blob_out.pbData, blob_out.cbData)
    kernel32.LocalFree(blob_out.pbData)
    if desc:
        kernel32.LocalFree(desc)
    return out


def _wrap_key(key: bytes) -> bytes:
    if platform.system() == "Windows":
        return _dpapi_protect(key)
    password = os.environ.get("QWEN21_VAULT_PASSWORD", "").encode("utf-8")
    if not password:
        raise RuntimeError("Su Linux impostare QWEN21_VAULT_PASSWORD per il Vault")
    salt = secrets.token_bytes(16)
    kdf = PBKDF2HMAC(algorithm=hashes.SHA256(), length=32, salt=salt, iterations=310_000)
    enc_key = kdf.derive(password)
    nonce = secrets.token_bytes(12)
    ct = AESGCM(enc_key).encrypt(nonce, key, None)
    secure_zero(bytearray(enc_key))
    return salt + nonce + ct


def _unwrap_key(blob: bytes) -> bytes:
    if platform.system() == "Windows":
        return _dpapi_unprotect(blob)
    password = os.environ.get("QWEN21_VAULT_PASSWORD", "").encode("utf-8")
    if not password:
        raise RuntimeError("Su Linux impostare QWEN21_VAULT_PASSWORD per il Vault")
    salt, nonce, ct = blob[:16], blob[16:28], blob[28:]
    kdf = PBKDF2HMAC(algorithm=hashes.SHA256(), length=32, salt=salt, iterations=310_000)
    enc_key = kdf.derive(password)
    try:
        return AESGCM(enc_key).decrypt(nonce, ct, None)
    finally:
        secure_zero(bytearray(enc_key))


def strip_png_metadata(data: bytes) -> bytes:
    """Rimuove tutti i chunk ancillari (EXIF, tEXt, iTXt, zTXt, tIME, prompt)."""
    if not data.startswith(b"\x89PNG\r\n\x1a\n"):
        return data
    keep = {b"IHDR", b"PLTE", b"IDAT", b"IEND", b"tRNS"}
    out = bytearray(data[:8])
    pos = 8
    while pos + 12 <= len(data):
        length = struct.unpack(">I", data[pos:pos + 4])[0]
        ctype = data[pos + 4:pos + 8]
        end = pos + 12 + length
        if end > len(data):
            break
        if ctype in keep:
            out.extend(data[pos:end])
        pos = end
    return bytes(out)


def _make_thumbnail(png_bytes: bytes, max_dim: int = 160) -> bytes | None:
    """Crea una miniatura PNG in RAM (max max_dim px) senza scrivere su disco."""
    try:
        import io
        from PIL import Image

        with Image.open(io.BytesIO(png_bytes)) as im:
            im.thumbnail((max_dim, max_dim))
            out = io.BytesIO()
            im.save(out, format="PNG", optimize=True)
            return strip_png_metadata(out.getvalue())
    except Exception:
        return None


def _paths(entry_id: str) -> tuple[Path, Path, Path]:
    return VAULT_DIR / f"{entry_id}.enc", VAULT_DIR / f"{entry_id}.key", VAULT_DIR / f"{entry_id}.meta"


def _thumb_path(entry_id: str) -> Path:
    return VAULT_DIR / f"{entry_id}.thumb.enc"


def _secure_delete(path: Path) -> None:
    if not path.exists():
        return
    size = path.stat().st_size
    with open(path, "r+b") as f:
        block = bytearray(min(size, 1024 * 1024))
        left = size
        while left > 0:
            n = min(len(block), left)
            view = memoryview(block)[:n]
            secure_zero(view)
            f.write(view)
            left -= n
        f.flush()
    path.unlink()


def shred(entry_id: str) -> None:
    """Distrugge la chiave univoca e il ciphertext (crypto-shredding)."""
    with LOCK:
        t = _TIMERS.pop(entry_id, None)
        if t:
            t.cancel()
        enc, key, meta = _paths(entry_id)
        _secure_delete(key)   # distruzione della chiave = cancellazione crittografica
        _secure_delete(enc)
        _secure_delete(_thumb_path(entry_id))
        _secure_delete(meta)


def shred_all() -> int:
    entries = list_entries()
    for e in entries:
        shred(e["id"])
    return len(entries)


def list_entries() -> list[dict]:
    VAULT_DIR.mkdir(parents=True, exist_ok=True)
    out = []
    for mf in sorted(VAULT_DIR.glob("*.meta")):
        try:
            m = json.loads(mf.read_text(encoding="utf-8"))
            if m.get("expires_at") and time.time() >= m["expires_at"]:
                shred(m["id"])
                continue
            out.append(m)
        except Exception:
            continue
    return out


def save(png_bytes: bytes, ttl_seconds: int = 0) -> dict:
    VAULT_DIR.mkdir(parents=True, exist_ok=True)
    clean = strip_png_metadata(png_bytes)
    entry_id = secrets.token_hex(12)
    key = bytearray(AESGCM.generate_key(bit_length=256))
    nonce = secrets.token_bytes(12)
    enc, keyfile, metafile = _paths(entry_id)
    try:
        ct = AESGCM(bytes(key)).encrypt(nonce, clean, None)
        enc.write_bytes(nonce + ct)
        thumb = _make_thumbnail(clean)
        if thumb:
            tnonce = secrets.token_bytes(12)
            tct = AESGCM(bytes(key)).encrypt(tnonce, thumb, None)
            _thumb_path(entry_id).write_bytes(tnonce + tct)
        keyfile.write_bytes(_wrap_key(bytes(key)))
        now = time.time()
        meta = {
            "id": entry_id,
            "created_at": now,
            "ttl_seconds": int(ttl_seconds),
            "expires_at": now + ttl_seconds if ttl_seconds > 0 else None,
            "size": len(clean),
            "has_thumb": bool(thumb),
            "sha256": hashlib.sha256(clean).hexdigest(),
        }
        metafile.write_text(json.dumps(meta), encoding="utf-8")
    finally:
        secure_zero(key)

    if ttl_seconds > 0:
        t = threading.Timer(ttl_seconds, lambda eid=entry_id: shred(eid))
        t.daemon = True
        t.start()
        _TIMERS[entry_id] = t
    return meta


def restore_timers() -> int:
    """Ripristina i timer TTL al riavvio del server ed elimina le voci gia' scadute."""
    VAULT_DIR.mkdir(parents=True, exist_ok=True)
    now = time.time()
    restored = 0
    for mf in sorted(VAULT_DIR.glob("*.meta")):
        try:
            m = json.loads(mf.read_text(encoding="utf-8"))
            eid = m.get("id")
            exp = m.get("expires_at")
            if not eid or not exp:
                continue
            remaining = exp - now
            if remaining <= 0:
                shred(eid)
            elif eid not in _TIMERS:
                t = threading.Timer(remaining, lambda entry_id=eid: shred(entry_id))
                t.daemon = True
                t.start()
                _TIMERS[eid] = t
                restored += 1
        except Exception:
            continue
    return restored


def read(entry_id: str) -> bytes | None:
    enc, keyfile, _ = _paths(entry_id)
    if not enc.is_file() or not keyfile.is_file():
        return None
    wrapped = keyfile.read_bytes()
    key = bytearray(_unwrap_key(wrapped))
    secure_zero(bytearray(wrapped))
    try:
        blob = enc.read_bytes()
        return AESGCM(bytes(key)).decrypt(blob[:12], blob[12:], None)
    finally:
        secure_zero(key)


def read_thumbnail(entry_id: str) -> bytes | None:
    tpath = _thumb_path(entry_id)
    _, keyfile, _ = _paths(entry_id)
    if not tpath.is_file() or not keyfile.is_file():
        return None
    wrapped = keyfile.read_bytes()
    key = bytearray(_unwrap_key(wrapped))
    secure_zero(bytearray(wrapped))
    try:
        blob = tpath.read_bytes()
        return AESGCM(bytes(key)).decrypt(blob[:12], blob[12:], None)
    finally:
        secure_zero(key)
