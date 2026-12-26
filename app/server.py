"""Host locale Web-UI per Qwen-Image-2.1 PC (Zero-Trace, loopback-only, Vault, isolamento)."""

from __future__ import annotations

import base64
import ctypes
import json
import os
import re
import secrets
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlparse

import isolation
import vault
from config import (
    AIRGAP, HOST_IP, HOST_PORT, LOGS, MODEL_CATALOG, ROOT, RUNTIME,
    SDCPP_PORT, STANDARD_PACK_IDS, TURBO_PACK_IDS, VARIANTS, WEB,
    load_settings, save_settings,
)
from hardware_profiler import profile as hardware_profile
from inference_backend import SdServerBackend
from model_manager import (
    cancel_download, delete_model, downloads, ensure_links, missing,
    pause_download, start_download, status as model_status,
)

BACKEND = SdServerBackend(settings=load_settings())
STATE_LOCK = threading.RLock()
SESSION_TOKEN = secrets.token_hex(32)
JOBS: dict[str, dict] = {}
MAX_JOBS = 16


def _wipe_job(job: dict) -> None:
    for key in ("image", "preview"):
        val = job.get(key)
        if isinstance(val, bytearray):
            vault.secure_zero(val)
        elif isinstance(val, str):
            buf = bytearray(val.encode("utf-8"))
            vault.secure_zero(buf)
            del buf
        job[key] = None
    job["payload"] = None


def _trim_jobs() -> None:
    with STATE_LOCK:
        while len(JOBS) > MAX_JOBS:
            oldest = next(iter(JOBS))
            _wipe_job(JOBS.pop(oldest))


def _wait_for_models(variant: str, decoder: str, use_lora: bool) -> list[str]:
    ids = [VARIANTS[variant]["dit"], "text_encoder", decoder] + (["lora_turbo"] if use_lora else [])
    BACKEND.ensure_ready(variant, decoder, use_lora)
    deadline = time.time() + 900
    while time.time() < deadline:
        miss = missing(ids)
        if not miss:
            return []
        active = [t for t in downloads() if t["id"] in miss and t["state"] in ("queued", "downloading", "verifying")]
        if not active:
            return miss
        time.sleep(0.5)
    return missing(ids)


def _worker(local_id: str) -> None:
    job = JOBS.get(local_id)
    if job is None:
        return
    try:
        miss = _wait_for_models(job["variant"], job["decoder"], job["lora"])
        if miss:
            raise RuntimeError("Modelli non disponibili: " + ", ".join(miss))
        remote_id = BACKEND.submit(job["payload"])
        with STATE_LOCK:
            job["remote_id"] = remote_id
            job["payload"] = None
        while True:
            info = BACKEND.job(remote_id)
            st = info.get("status")
            prog = info.get("progress") or {}
            with STATE_LOCK:
                job["status"] = st
                job["progress"] = {
                    "stage": prog.get("stage", ""),
                    "detail": prog.get("detail", ""),
                    "completed": prog.get("completed"),
                    "total": prog.get("total"),
                    "unit": prog.get("unit"),
                    "elapsed_ms": prog.get("elapsed_ms", 0),
                }
                _wipe_job(job)
                pv = info.get("preview")
                if st == "generating" and pv and pv.get("b64_json"):
                    job["preview"] = bytearray(pv["b64_json"].encode("ascii"))
            if st in ("completed", "failed", "cancelled"):
                with STATE_LOCK:
                    _wipe_job(job)
                    if st == "completed":
                        images = (info.get("result") or {}).get("images") or []
                        b64 = images[0]["b64_json"] if images else None
                        job["image"] = bytearray(b64.encode("ascii")) if b64 else None
                        job["output_format"] = (info.get("result") or {}).get("output_format", "png")
                    else:
                        job["error"] = (info.get("error") or {}).get("message", st)
                    job["finished"] = time.time()
                return
            time.sleep(0.35)
    except Exception as e:
        with STATE_LOCK:
            _wipe_job(job)
            job["status"] = "failed"
            job["error"] = str(e)
            job["finished"] = time.time()


def _safe_output_dir(candidate: str) -> Path:
    p = Path(candidate).expanduser().resolve()
    if not p.is_absolute():
        raise ValueError("Cartella di output deve essere un percorso assoluto")
    parts = {x.lower() for x in p.parts}
    forbidden = {"windows", "system32", "program files", "program files (x86)", "programdata", "vault"}
    if parts & forbidden or len(p.parts) < 2:
        raise ValueError("Cartella di output non consentita")
    return p


def _safe_filename(name: str) -> str:
    clean = name.strip()
    if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._-]{0,120}\.png", clean) or ".." in clean:
        raise ValueError("Nome file non valido (usare lettere, numeri, . _ - e suffisso .png)")
    return clean


def _saved_files(out_dir: Path) -> list[dict]:
    if not out_dir.is_dir():
        return []
    return [
        {"name": f.name, "size": f.stat().st_size, "path": str(f),
         "created_at": f.stat().st_mtime}
        for f in sorted(out_dir.glob("*.png"), key=lambda x: x.stat().st_mtime, reverse=True)[:30]
    ]


def panic_wipe(shred_vault: bool = False) -> str:
    """Cancella buffer RAM, opzionalmente il Vault, riavvia il core e ruota il token."""
    global SESSION_TOKEN
    with STATE_LOCK:
        for job in JOBS.values():
            _wipe_job(job)
            job["payload"] = None
        JOBS.clear()
    shredded = vault.shred_all() if shred_vault else 0
    BACKEND.stop()
    BACKEND.start()
    SESSION_TOKEN = secrets.token_hex(32)
    return SESSION_TOKEN, shredded


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "LocalImageWorkbench/1.0"

    def log_message(self, fmt: str, *args) -> None:
        pass

    def _security_headers(self, include_csp: bool = False) -> None:
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("X-Frame-Options", "DENY")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("Cross-Origin-Resource-Policy", "same-origin")
        self.send_header("Permissions-Policy", "camera=(), microphone=(), geolocation=()")
        self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0, private")
        self.send_header("Pragma", "no-cache")
        self.send_header("Expires", "0")
        self.send_header("Vary", "*")
        if include_csp:
            self.send_header(
                "Content-Security-Policy",
                "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; "
                "script-src 'self'; connect-src 'self'; frame-ancestors 'none'; base-uri 'none'",
            )

    def _json(self, obj: dict, code: int = 200, extra_headers: dict[str, str] | None = None) -> None:
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self._security_headers(include_csp=False)
        if extra_headers:
            for k, v in extra_headers.items():
                self.send_header(k, v)
        self.end_headers()
        self.wfile.write(body)

    def _check_local(self) -> bool:
        host = self.headers.get("Host", "")
        origin = self.headers.get("Origin")
        allowed_hosts = {f"{HOST_IP}:{HOST_PORT}", f"localhost:{HOST_PORT}", HOST_IP, "localhost"}
        if host not in allowed_hosts:
            return False
        if origin and origin not in {f"http://{HOST_IP}:{HOST_PORT}", f"http://localhost:{HOST_PORT}"}:
            return False
        return True

    def _auth(self) -> bool:
        return self.headers.get("X-Session-Token") == SESSION_TOKEN

    def _body(self) -> dict:
        n = int(self.headers.get("Content-Length", "0") or "0")
        if n <= 0 or n > 32 * 1024 * 1024:
            raise ValueError("Corpo richiesta non valido")
        return json.loads(self.rfile.read(n).decode("utf-8"))

    def _static(self, path: str) -> None:
        name = "index.html" if path in ("/", "") else path.lstrip("/")
        target = (WEB / name).resolve()
        if not str(target).startswith(str(WEB.resolve())) or not target.is_file():
            self._json({"error": "not found"}, 404)
            return
        ctype = {
            ".html": "text/html; charset=utf-8",
            ".js": "application/javascript; charset=utf-8",
            ".css": "text/css; charset=utf-8",
            ".json": "application/json; charset=utf-8",
        }.get(target.suffix, "application/octet-stream")
        body = target.read_bytes()
        self.send_response(200)
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(body)))
        self._security_headers(include_csp=True)
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self) -> None:
        if not self._check_local():
            self._json({"error": "accesso locale richiesto"}, 403)
            return
        p = urlparse(self.path).path
        if p == "/api/session":
            self._json({"token": SESSION_TOKEN})
            return
        if p.startswith("/api/") and not self._auth():
            self._json({"error": "sessione non valida"}, 401)
            return
        if p == "/api/status":
            s = BACKEND.settings
            self._json({
                "hardware": hardware_profile().to_dict(),
                "models": model_status(verify_hash=False),
                "downloads": downloads(),
                "backend": "online" if BACKEND.healthy() else "offline",
                "isolation": {
                    "method": BACKEND.isolation_method,
                    "note": BACKEND.isolation_note,
                    **isolation.describe(s.get("isolation", "off")),
                },
                "airgap": AIRGAP,
                "settings": s,
                "variants": VARIANTS,
                "vault": vault.list_entries(),
                "saved_files": _saved_files(_safe_output_dir(s.get("output_dir", str(ROOT / "output")))),
            })
            return
        if p == "/api/hardware":
            self._json(hardware_profile().to_dict())
            return
        if p == "/api/downloads":
            self._json({"tasks": downloads()})
            return
        if p == "/api/vault":
            self._json({"entries": vault.list_entries()})
            return
        if p.startswith("/api/vault/"):
            parts = p.strip("/").split("/")
            eid = parts[2] if len(parts) >= 3 else ""
            if len(parts) == 4 and parts[3] == "thumb":
                raw = vault.read_thumbnail(eid)
                if raw is None:
                    self._json({"error": "miniatura non disponibile"}, 404)
                    return
                self._json({"id": eid, "thumb": base64.b64encode(raw).decode("ascii")})
                return
            try:
                raw = vault.read(eid)
                if raw is None:
                    raise FileNotFoundError("voce Vault non trovata")
                self._json({"id": eid, "image": base64.b64encode(raw).decode("ascii")})
            except Exception as e:
                self._json({"error": str(e)}, 404)
            return
        if p.startswith("/api/jobs/"):
            jid = p.rsplit("/", 1)[-1]
            with STATE_LOCK:
                job = JOBS.get(jid)
                if not job:
                    self._json({"error": "job sconosciuto"}, 404)
                    return
                pv = job["preview"]
                im = job["image"]
                out = {
                    "id": jid,
                    "status": job["status"],
                    "progress": job["progress"],
                    "preview": bytes(pv).decode("ascii") if isinstance(pv, bytearray) else pv,
                    "image": bytes(im).decode("ascii") if isinstance(im, bytearray) else im,
                    "output_format": job.get("output_format", "png"),
                    "error": job.get("error"),
                }
            self._json(out)
            return
        self._static(p)

    def do_POST(self) -> None:
        if not self._check_local() or not self._auth():
            self._json({"error": "accesso negato"}, 403)
            return
        p = urlparse(self.path).path
        try:
            data = self._body()
        except Exception as e:
            self._json({"error": f"JSON non valido: {e}"}, 400)
            return

        if p == "/api/panic-wipe":
            try:
                token, shredded = panic_wipe(bool(data.get("shred_vault", False)))
                self._json(
                    {"ok": True, "token": token, "vault_shredded": shredded},
                    extra_headers={"Clear-Site-Data": '"cache", "storage"'},
                )
            except Exception as e:
                self._json({"error": str(e)}, 500)
            return

        if p == "/api/settings":
            try:
                s = save_settings(data)
                BACKEND.update_settings(s)
                self._json({"settings": s, "isolation": {
                    "method": BACKEND.isolation_method,
                    "note": BACKEND.isolation_note,
                    **isolation.describe(s.get("isolation", "off")),
                }})
            except Exception as e:
                self._json({"error": str(e)}, 500)
            return

        if p == "/api/downloads":
            try:
                action = str(data.get("action", "start"))
                if action in ("start_all", "start_turbo"):
                    for mid in TURBO_PACK_IDS:
                        if missing([mid]):
                            start_download(mid)
                elif action == "start_standard":
                    for mid in STANDARD_PACK_IDS:
                        if missing([mid]):
                            start_download(mid)
                else:
                    mid = str(data.get("id", ""))
                    if mid not in MODEL_CATALOG:
                        raise ValueError("Unknown model")
                    if action == "start":
                        start_download(mid)
                    elif action == "pause":
                        pause_download(mid)
                    elif action == "resume":
                        start_download(mid)
                    elif action == "cancel":
                        cancel_download(mid)
                    else:
                        raise ValueError("Azione non valida")
                self._json({"tasks": downloads()})
            except Exception as e:
                self._json({"error": str(e)}, 400)
            return

        if p == "/api/vault":
            try:
                b64 = str(data.get("image", ""))
                raw = base64.b64decode(b64)
                entry = vault.save(raw, int(data.get("ttl_seconds", 0)))
                self._json({"entry": entry})
            except Exception as e:
                self._json({"error": str(e)}, 500)
            return

        if p == "/api/save-disk":
            try:
                raw = base64.b64decode(str(data.get("image", "")))
                if not raw.startswith(b"\x89PNG\r\n\x1a\n"):
                    raise ValueError("Solo immagini PNG valide")
                out_dir = _safe_output_dir(str(data.get("directory") or BACKEND.settings.get("output_dir")))
                name = _safe_filename(str(data.get("filename") or f"qwen21_{time.strftime('%Y%m%d_%H%M%S')}.png"))
                out_dir.mkdir(parents=True, exist_ok=True)
                dest = out_dir / name
                dest.write_bytes(vault.strip_png_metadata(raw))
                self._json({"saved": True, "path": str(dest), "size": dest.stat().st_size,
                            "metadata_stripped": True, "encrypted": False})
            except Exception as e:
                self._json({"error": str(e)}, 400)
            return

        if p == "/api/vault/shred-all":
            self._json({"shredded": vault.shred_all()})
            return

        if p == "/api/generate":
            try:
                prompt = str(data.get("prompt", "")).strip()
                if not prompt or len(prompt) > 8000:
                    raise ValueError("Prompt vuoto o troppo lungo")
                w = int(data.get("width", 1024))
                h = int(data.get("height", 1024))
                if w % 32 or h % 32 or not (256 <= w <= 2048 and 256 <= h <= 2048):
                    raise ValueError("Risoluzione deve essere multipla di 32 tra 256 e 2048")
                refs = data.get("ref_images") or []
                if not isinstance(refs, list) or len(refs) > 3:
                    raise ValueError("Massimo 3 immagini di riferimento")
                for r in refs:
                    if not isinstance(r, str) or len(r) > 24 * 1024 * 1024:
                        raise ValueError("Immagine di riferimento non valida")
                    if not r.startswith(("data:image/png;base64,", "data:image/webp;base64,", "data:image/jpeg;base64,")):
                        raise ValueError("Formato riferimento non supportato (PNG/WebP/JPEG)")

                mask_image = data.get("mask_image")
                if mask_image is not None:
                    if not isinstance(mask_image, str) or len(mask_image) > 24 * 1024 * 1024:
                        raise ValueError("Maschera non valida")
                    if not mask_image.startswith("data:image/png;base64,"):
                        raise ValueError("La maschera deve essere PNG base64")
                    if not refs:
                        raise ValueError("La maschera richiede almeno un'immagine di riferimento")
                strength = float(data.get("strength", 0.9))
                if not (0.05 <= strength <= 1.0):
                    raise ValueError("Strength deve essere tra 0.05 e 1.0")

                variant = str(data.get("variant", "turbo"))
                decoder = BACKEND.settings.get("decoder", "vae")
                use_lora = bool(BACKEND.settings.get("lora", False))
                payload = BACKEND.build_payload(
                    prompt=prompt,
                    variant=variant,
                    width=w,
                    height=h,
                    steps=data.get("steps"),
                    cfg=data.get("cfg"),
                    seed=int(data.get("seed", -1)),
                    ref_images=refs,
                    mask_image=mask_image,
                    strength=strength,
                    preview=str(data.get("preview", "proj")),
                    rgba=bool(data.get("rgba", False)),
                )
                jid = secrets.token_hex(8)
                _trim_jobs()
                with STATE_LOCK:
                    JOBS[jid] = {
                        "status": "queued",
                        "payload": payload,
                        "variant": variant,
                        "decoder": decoder,
                        "lora": use_lora,
                        "progress": {},
                        "preview": None,
                        "image": None,
                        "error": None,
                        "created": time.time(),
                    }
                threading.Thread(target=_worker, args=(jid,), daemon=True).start()
                self._json({"id": jid}, 202)
            except Exception as e:
                self._json({"error": str(e)}, 400)
            return

        if p.startswith("/api/jobs/") and p.endswith("/cancel"):
            jid = p.split("/")[-2]
            with STATE_LOCK:
                job = JOBS.get(jid)
                if not job:
                    self._json({"error": "job sconosciuto"}, 404)
                    return
                rid = job.get("remote_id")
            if rid:
                try:
                    BACKEND.cancel(rid)
                except Exception as e:
                    self._json({"error": str(e)}, 502)
                    return
            self._json({"ok": True})
            return

        self._json({"error": "not found"}, 404)

    def do_DELETE(self) -> None:
        if not self._check_local() or not self._auth():
            self._json({"error": "accesso negato"}, 403)
            return
        p = urlparse(self.path).path
        if p.startswith("/api/vault/"):
            eid = p.rsplit("/", 1)[-1]
            vault.shred(eid)
            self._json({"shredded": eid})
            return
        if p.startswith("/api/models/"):
            mid = p.rsplit("/", 1)[-1]
            try:
                removed = delete_model(mid)
                self._json({"deleted": mid, "removed": removed})
            except Exception as e:
                self._json({"error": str(e)}, 400)
            return
        if p.startswith("/api/saved-files/"):
            name = p.rsplit("/", 1)[-1]
            out_dir = _safe_output_dir(BACKEND.settings.get("output_dir", str(ROOT / "output")))
            try:
                target = (out_dir / _safe_filename(name)).resolve()
                if target.parent != out_dir or not target.is_file():
                    raise ValueError("File non trovato")
                target.unlink()
                self._json({"deleted": name})
            except Exception as e:
                self._json({"error": str(e)}, 400)
            return
        self._json({"error": "not found"}, 404)


def _find_incognito_browser_cmd(url: str) -> tuple[str, list[str]] | None:
    """Trova un browser installato e restituisce il comando per aprirlo in modalità privata/incognito."""
    if os.name == "nt":
        prog_id = ""
        try:
            import winreg

            with winreg.OpenKey(
                winreg.HKEY_CURRENT_USER,
                r"Software\Microsoft\Windows\Shell\Associations\UrlAssociations\http\UserChoice",
            ) as k:
                prog_id, _ = winreg.QueryValueEx(k, "ProgId")
        except (ImportError, OSError):
            pass

        pf = os.environ.get("ProgramFiles", r"C:\Program Files")
        pf86 = os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)")
        lad = os.environ.get("LOCALAPPDATA", "")

        specs: list[tuple[str, str, list[str | None]]] = [
            (
                "chrome",
                "--incognito",
                [
                    shutil.which("chrome"),
                    os.path.join(pf, "Google", "Chrome", "Application", "chrome.exe"),
                    os.path.join(pf86, "Google", "Chrome", "Application", "chrome.exe"),
                    os.path.join(lad, "Google", "Chrome", "Application", "chrome.exe") if lad else None,
                ],
            ),
            (
                "edge",
                "--inprivate",
                [
                    shutil.which("msedge"),
                    os.path.join(pf86, "Microsoft", "Edge", "Application", "msedge.exe"),
                    os.path.join(pf, "Microsoft", "Edge", "Application", "msedge.exe"),
                ],
            ),
            (
                "brave",
                "--incognito",
                [
                    shutil.which("brave"),
                    os.path.join(pf, "BraveSoftware", "Brave-Browser", "Application", "brave.exe"),
                    os.path.join(lad, "BraveSoftware", "Brave-Browser", "Application", "brave.exe") if lad else None,
                ],
            ),
            (
                "firefox",
                "-private-window",
                [
                    shutil.which("firefox"),
                    os.path.join(pf, "Mozilla Firefox", "firefox.exe"),
                    os.path.join(pf86, "Mozilla Firefox", "firefox.exe"),
                ],
            ),
            (
                "opera",
                "--private",
                [
                    os.path.join(lad, "Programs", "Opera", "opera.exe") if lad else None,
                    os.path.join(lad, "Programs", "Opera GX", "opera.exe") if lad else None,
                ],
            ),
        ]

        preferred = None
        pid_low = prog_id.lower()
        if "chrome" in pid_low:
            preferred = "chrome"
        elif "edge" in pid_low:
            preferred = "edge"
        elif "brave" in pid_low:
            preferred = "brave"
        elif "firefox" in pid_low:
            preferred = "firefox"
        elif "opera" in pid_low:
            preferred = "opera"

        if preferred:
            specs.sort(key=lambda item: 0 if item[0] == preferred else 1)

        for name, flag, candidates in specs:
            for cand in candidates:
                if cand and os.path.isfile(cand):
                    return name, [cand, flag, url]
        return None

    if sys.platform == "darwin":
        mac_specs = [
            ("chrome", "--incognito", "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome"),
            ("brave", "--incognito", "/Applications/Brave Browser.app/Contents/MacOS/Brave Browser"),
            ("edge", "--inprivate", "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"),
            ("firefox", "-private-window", "/Applications/Firefox.app/Contents/MacOS/firefox"),
        ]
        for name, flag, exe in mac_specs:
            if os.path.isfile(exe):
                return name, [exe, flag, url]
        return None

    posix_specs = [
        ("chrome", "--incognito", ["google-chrome", "chromium", "chromium-browser", "brave-browser"]),
        ("edge", "--inprivate", ["microsoft-edge"]),
        ("firefox", "-private-window", ["firefox"]),
    ]
    for name, flag, bins in posix_specs:
        for b in bins:
            exe = shutil.which(b)
            if exe:
                return name, [exe, flag, url]
    return None


def _open_incognito_browser(url: str) -> None:
    """Apre l'URL esclusivamente in una finestra privata/incognito; non usa mai la sessione normale."""
    found = _find_incognito_browser_cmd(url)
    if not found:
        print(
            f"[Privacy] No supported browser found for automatic private/incognito launch. "
            f"Please open manually in a private/incognito window: {url}",
            flush=True,
        )
        return
    name, cmd = found
    try:
        subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, close_fds=True)
        print(f"[Privacy] Opened UI in private/incognito window ({name}): {url}", flush=True)
    except Exception as e:
        print(
            f"[Privacy] Could not launch {name} in private/incognito mode ({e}). "
            f"Please open manually in a private/incognito window: {url}",
            flush=True,
        )


class LocalHTTPServer(ThreadingHTTPServer):
    allow_reuse_address = os.name != "nt"

    def server_bind(self) -> None:
        if os.name == "nt" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        super().server_bind()


def _is_port_listening(port: int) -> bool:
    try:
        with socket.create_connection((HOST_IP, port), timeout=0.15):
            return True
    except OSError:
        return False


def _terminate_pid(pid: int) -> tuple[bool, str]:
    """Termina un processo per PID in modo sicuro. Non termina mai il processo corrente."""
    if pid <= 0 or pid == os.getpid():
        return False, "invalid"
    if os.name == "nt":
        from ctypes import wintypes

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
        kernel32.OpenProcess.restype = wintypes.HANDLE
        kernel32.TerminateProcess.argtypes = [wintypes.HANDLE, wintypes.UINT]
        kernel32.TerminateProcess.restype = wintypes.BOOL
        kernel32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
        kernel32.WaitForSingleObject.restype = wintypes.DWORD
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL

        PROCESS_TERMINATE = 0x0001
        SYNCHRONIZE = 0x00100000
        h = kernel32.OpenProcess(PROCESS_TERMINATE | SYNCHRONIZE, False, int(pid))
        if not h:
            err = ctypes.get_last_error()
            if err == 5:
                return False, "access_denied"
            if err == 87:
                return True, "already_gone"
            return False, f"err_{err}"
        try:
            kernel32.TerminateProcess(h, 0)
            kernel32.WaitForSingleObject(h, 3000)
            return True, "terminated"
        finally:
            kernel32.CloseHandle(h)

    try:
        os.kill(pid, signal.SIGTERM)
    except ProcessLookupError:
        return True, "already_gone"
    except PermissionError:
        return False, "access_denied"
    deadline = time.time() + 1.5
    while time.time() < deadline:
        try:
            os.kill(pid, 0)
            time.sleep(0.1)
        except ProcessLookupError:
            return True, "terminated"
    try:
        os.kill(pid, signal.SIGKILL)
        return True, "terminated"
    except ProcessLookupError:
        return True, "already_gone"
    except PermissionError:
        return False, "access_denied"


def _cleanup_previous_instances() -> list[int]:
    """Chiude eventuali istanze residue di questo workspace (server.py e sd-server.exe)."""
    pid_file = LOGS / "server.pid"
    if not pid_file.exists() and not _is_port_listening(HOST_PORT) and not _is_port_listening(SDCPP_PORT):
        return []

    old_pid: int | None = None
    if pid_file.is_file():
        try:
            val = int(pid_file.read_text(encoding="utf-8").strip())
            if val > 0 and val != os.getpid():
                old_pid = val
        except (OSError, ValueError):
            pass

    targets: dict[int, str] = {}
    uninspectable: set[int] = set()

    if os.name == "nt":
        ps_cmd = (
            "Get-CimInstance Win32_Process "
            "-Filter \"Name='sd-server.exe' OR Name='python.exe' OR Name='pythonw.exe'\" "
            "| Select-Object ProcessId,Name,ExecutablePath,CommandLine | ConvertTo-Json -Compress"
        )
        try:
            res = subprocess.run(
                ["powershell", "-NoProfile", "-Command", ps_cmd],
                capture_output=True,
                text=True,
                timeout=6,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            raw = (res.stdout or "").strip()
            if raw:
                parsed = json.loads(raw)
                entries = parsed if isinstance(parsed, list) else [parsed]
                expected_sd = str((RUNTIME / "sd-server.exe").resolve()).lower()
                root_low = str(ROOT.resolve()).lower()
                for entry in entries:
                    if not isinstance(entry, dict):
                        continue
                    try:
                        pid = int(entry.get("ProcessId") or 0)
                    except (TypeError, ValueError):
                        continue
                    if pid <= 0 or pid == os.getpid():
                        continue
                    name = str(entry.get("Name") or "").lower()
                    exe = str(entry.get("ExecutablePath") or "").lower()
                    cmd = str(entry.get("CommandLine") or "").lower()
                    if name == "sd-server.exe":
                        if exe == expected_sd or root_low in cmd:
                            targets[pid] = name
                        elif not exe and not cmd:
                            uninspectable.add(pid)
                    else:
                        is_server = "server.py" in cmd and (
                            root_low in cmd or r"app\server.py" in cmd or "app/server.py" in cmd
                        )
                        if is_server or (old_pid is not None and pid == old_pid and (not cmd or "server.py" in cmd)):
                            targets[pid] = name
                        elif old_pid is not None and pid == old_pid and not exe and not cmd:
                            uninspectable.add(pid)
        except Exception:
            if old_pid is not None:
                targets[old_pid] = "python.exe"
    else:
        if old_pid is not None:
            cmdline_path = Path(f"/proc/{old_pid}/cmdline")
            if cmdline_path.is_file():
                try:
                    cmdline = cmdline_path.read_bytes().replace(b"\x00", b" ").decode("utf-8", errors="replace")
                    if "server.py" in cmdline:
                        targets[old_pid] = "server.py"
                except OSError:
                    pass
            else:
                targets[old_pid] = "server.py"

    closed: list[str] = []
    elevated_pids: set[int] = set(uninspectable)
    for pid, name in sorted(targets.items()):
        ok, status = _terminate_pid(pid)
        if status == "terminated":
            closed.append(f"{name} (PID {pid})")
        elif status == "access_denied":
            elevated_pids.add(pid)

    if closed:
        print(f"[Startup] Closed previous instances: {', '.join(closed)}", flush=True)
        deadline = time.time() + 2.5
        while time.time() < deadline:
            if not _is_port_listening(HOST_PORT) and not _is_port_listening(SDCPP_PORT):
                break
            time.sleep(0.15)

    if pid_file.is_file() and (old_pid is None or old_pid in targets):
        try:
            pid_file.unlink(missing_ok=True)
        except OSError:
            pass

    return sorted(elevated_pids)


def main() -> None:
    args = sys.argv[1:]
    no_browser = "--no-browser" in args or os.environ.get("QWEN21_NO_BROWSER") == "1"
    open_incognito = (
        "--open-incognito" in args or os.environ.get("QWEN21_OPEN_BROWSER", "").lower() in ("1", "incognito")
    ) and not no_browser
    replace_existing = (
        "--replace" in args or os.environ.get("QWEN21_REPLACE") == "1"
    ) and "--no-replace" not in args

    blocked_elevated = _cleanup_previous_instances() if replace_existing else []

    url = f"http://{HOST_IP}:{HOST_PORT}/"
    try:
        srv = LocalHTTPServer((HOST_IP, HOST_PORT), Handler)
    except OSError as e:
        already_running = False
        try:
            with urllib.request.urlopen(f"{url}api/session", timeout=1.5) as resp:
                data = json.loads(resp.read().decode("utf-8", errors="replace"))
                already_running = isinstance(data, dict) and "token" in data
        except Exception:
            pass
        if blocked_elevated or (already_running and replace_existing):
            pids_txt = f" (PID: {', '.join(map(str, blocked_elevated))})" if blocked_elevated else ""
            print(
                f"A previous Local Image Workbench instance is still holding port {HOST_PORT}{pids_txt} "
                "(likely started as Administrator). Close that window or run "
                "'taskkill /F /IM sd-server.exe /IM python.exe' as Administrator.",
                flush=True,
            )
            sys.exit(1)
        if already_running:
            print(
                f"Local Image Workbench is already running at {url} "
                "(close the previous window/process to restart with an updated build).",
                flush=True,
            )
            if open_incognito:
                _open_incognito_browser(url)
            return
        print(
            f"Unable to start server on {HOST_IP}:{HOST_PORT} ({e}). "
            "Close the process using this port or set QWEN21_PORT=8370.",
            flush=True,
        )
        sys.exit(1)

    LOGS.mkdir(parents=True, exist_ok=True)
    pid_file = LOGS / "server.pid"
    try:
        pid_file.write_text(str(os.getpid()), encoding="utf-8")
    except OSError:
        pass

    def _request_shutdown(_signum=None, _frame=None) -> None:
        threading.Thread(target=srv.shutdown, daemon=True).start()

    for sig_name in ("SIGTERM", "SIGBREAK"):
        sig = getattr(signal, sig_name, None)
        if sig is not None:
            try:
                signal.signal(sig, _request_shutdown)
            except (OSError, ValueError):
                pass

    try:
        ensure_links()
        vault.restore_timers()
        s = BACKEND.settings
        if s.get("auto_download") and s.get("license_accepted") and not AIRGAP:
            for mid in ("dit_turbo", "text_encoder", "vae"):
                if missing([mid]):
                    start_download(mid)
        BACKEND.start()
    except Exception:
        srv.server_close()
        try:
            pid_file.unlink(missing_ok=True)
        except OSError:
            pass
        raise

    print(f"Local Image Workbench: {url}  "
          f"(Zero-Trace, Airgap={AIRGAP}, Isolation={BACKEND.isolation_method})", flush=True)
    if open_incognito:
        t = threading.Timer(0.5, _open_incognito_browser, args=(url,))
        t.daemon = True
        t.start()
    try:
        srv.serve_forever(poll_interval=0.25)
    except KeyboardInterrupt:
        pass
    finally:
        print("\n[Shutdown] Stopping (wiping RAM buffers and terminating C++ core)...", flush=True)
        with STATE_LOCK:
            for job in JOBS.values():
                _wipe_job(job)
        try:
            srv.server_close()
        except Exception:
            pass
        try:
            BACKEND.stop()
        except BaseException:
            BACKEND.stop()
        try:
            if pid_file.is_file() and pid_file.read_text(encoding="utf-8").strip() == str(os.getpid()):
                pid_file.unlink(missing_ok=True)
        except OSError:
            pass


if __name__ == "__main__":
    main()
