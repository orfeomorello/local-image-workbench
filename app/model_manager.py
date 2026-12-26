"""Model Manager: verifica SHA-256, layout GGUF, download riprendibile con pausa/ripresa."""

from __future__ import annotations

import hashlib
import os
import shutil
import struct
import threading
import time
import urllib.request
from dataclasses import dataclass, field

from config import AIRGAP, MODEL_CATALOG, MODELS, model_path, source_path

CHUNK = 2 * 1024 * 1024
RESERVE_GB = 2.0
MANAGER_LOCK = threading.RLock()
TASKS: dict[str, "DownloadTask"] = {}


def sha256_file(path: os.PathLike | str, cancel: threading.Event | None = None) -> str | None:
    h = hashlib.sha256()
    try:
        with open(path, "rb") as f:
            while True:
                if cancel and cancel.is_set():
                    return None
                chunk = f.read(4 * 1024 * 1024)
                if not chunk:
                    break
                h.update(chunk)
        return h.hexdigest()
    except OSError:
        return None


def inspect_gguf(path: os.PathLike | str, max_tensors: int = 400) -> dict:
    """Legge header GGUF v3: architettura, quantizzazione, conteggio tensori e layout 265/297."""
    try:
        with open(path, "rb") as f:
            magic = f.read(4)
            if magic != b"GGUF":
                return {"format": "unknown"}
            version = struct.unpack("<I", f.read(4))[0]
            n_tensors, n_kv = struct.unpack("<QQ", f.read(16))

            def read_str() -> str:
                n = struct.unpack("<Q", f.read(8))[0]
                return f.read(n).decode("utf-8", "replace")

            def read_val(t: int):
                fmts = {0: "<B", 1: "<b", 2: "<H", 3: "<h", 4: "<I", 5: "<i", 6: "<f", 7: "<?"}
                if t in fmts:
                    return struct.unpack(fmts[t], f.read(struct.calcsize(fmts[t])))[0]
                if t == 8:
                    return read_str()
                if t == 9:
                    et = struct.unpack("<I", f.read(4))[0]
                    n = struct.unpack("<Q", f.read(8))[0]
                    fmt = fmts[et]
                    return list(struct.unpack(fmt * n, f.read(struct.calcsize(fmt) * n)))
                raise ValueError(f"Unknown GGUF type: {t}")

            kv = {}
            for _ in range(n_kv):
                k = read_str()
                kv[k] = read_val(struct.unpack("<I", f.read(4))[0])
            names = []
            for _ in range(min(n_tensors, max_tensors)):
                name = read_str()
                nd = struct.unpack("<I", f.read(4))[0]
                f.read(8 * nd)
                f.read(12)
                names.append(name)
    except Exception as e:
        return {"error": str(e)}

    fused = any("img_mlp.gate_up.weight" in n for n in names)
    split = any("img_mlp.gate_layer.weight" in n for n in names)
    prefixed = any(n.startswith("model.diffusion_model.") for n in names)
    return {
        "format": "gguf",
        "version": version,
        "architecture": kv.get("general.architecture", ""),
        "file_type": kv.get("general.file_type"),
        "tensors": n_tensors,
        "layout": "265 fused (gate_up)" if fused else ("297 split (gate_layer/proj)" if split else "custom"),
        "prefix": "model.diffusion_model." if prefixed else "nessuno",
        "adapter": "nativo sd.cpp (name_conversion)",
    }


def ensure_links() -> None:
    """Hardlink ai file forniti dall'utente senza duplicarli su disco."""
    for entry in MODEL_CATALOG.values():
        target = model_path(entry)
        src = source_path(entry)
        target.parent.mkdir(parents=True, exist_ok=True)
        if target.exists() or not src.exists():
            continue
        try:
            os.link(src, target)
        except OSError:
            shutil.copy2(src, target)


def status(verify_hash: bool = False) -> list[dict]:
    ensure_links()
    out = []
    for entry in MODEL_CATALOG.values():
        p = model_path(entry)
        present = p.is_file()
        ok = None
        if present and verify_hash:
            digest = sha256_file(p)
            ok = digest is not None and digest.lower() == entry["sha256"].lower()
        elif present:
            ok = p.stat().st_size == entry["size"]
        row = {
            "id": entry["id"],
            "label": entry["label"],
            "filename": entry["filename"],
            "category": entry["category"],
            "path": str(p),
            "size": entry["size"],
            "present": present,
            "sha256_ok": ok,
            "sha256": entry["sha256"],
            "license": entry["license"],
            "required": entry["required"],
            "tier": entry["tier"],
            "group": entry.get("group", "turbo"),
            "url": entry["url"],
        }
        if present and entry["category"] == "diffusion_models":
            row["gguf"] = inspect_gguf(p)
        out.append(row)
    return out


@dataclass
class DownloadTask:
    model_id: str
    state: str = "queued"
    done: int = 0
    total: int = 0
    speed: float = 0.0
    error: str | None = None
    pause: threading.Event = field(default_factory=threading.Event)
    cancel: threading.Event = field(default_factory=threading.Event)
    thread: threading.Thread | None = None

    def to_dict(self) -> dict:
        return {
            "id": self.model_id,
            "label": MODEL_CATALOG[self.model_id]["label"],
            "state": self.state,
            "done": self.done,
            "total": self.total or MODEL_CATALOG[self.model_id]["size"],
            "speed": round(self.speed, 1),
            "error": self.error,
        }


def _run_download(task: DownloadTask) -> None:
    entry = MODEL_CATALOG[task.model_id]
    dest = model_path(entry)
    dest.parent.mkdir(parents=True, exist_ok=True)
    expected = entry["sha256"].lower()
    total = entry["size"]
    task.total = total

    try:
        if AIRGAP:
            raise RuntimeError("Airgap Mode enabled: downloads are disabled")
        offset = dest.stat().st_size if dest.exists() else 0
        if offset > total:
            offset = 0
            dest.unlink()
        task.done = offset

        while offset < total:
            if task.cancel.is_set():
                task.state = "cancelled"
                return
            if task.pause.is_set():
                task.state = "paused"
                time.sleep(0.25)
                continue

            free_gb = shutil.disk_usage(dest.parent).free / 1024**3
            if free_gb < (total - offset) / 1024**3 + RESERVE_GB:
                raise RuntimeError("Insufficient disk space")

            req = urllib.request.Request(entry["url"])
            req.add_header("Range", f"bytes={offset}-")
            t0 = time.time()
            b0 = offset
            with urllib.request.urlopen(req, timeout=60) as resp:
                mode = "ab" if (offset and resp.status == 206) else "wb"
                if mode == "wb":
                    offset = 0
                    task.done = 0
                with open(dest, mode) as f:
                    while offset < total:
                        if task.cancel.is_set():
                            task.state = "cancelled"
                            return
                        if task.pause.is_set():
                            task.state = "paused"
                            break
                        try:
                            chunk = resp.read(CHUNK)
                        except Exception:
                            chunk = b""
                        if not chunk:
                            break
                        f.write(chunk)
                        offset += len(chunk)
                        task.done = offset
                        dt = max(0.001, time.time() - t0)
                        task.speed = (offset - b0) / dt
                        task.state = "downloading"
                    f.flush()
            # Connessione chiusa o pausa: riparte dal byte esatto (HTTP Range).
            if task.pause.is_set():
                continue
            if offset < total:
                time.sleep(0.5)

        if task.cancel.is_set():
            task.state = "cancelled"
            return
        task.state = "verifying"
        digest = sha256_file(dest, task.cancel)
        if digest != expected:
            dest.unlink(missing_ok=True)
            raise RuntimeError("SHA-256 verification failed: file removed, please retry download")
        task.state = "completed"
        task.speed = 0.0
    except Exception as e:
        if task.cancel.is_set():
            task.state = "cancelled"
        else:
            task.state = "failed"
            task.error = str(e)


def start_download(model_id: str) -> DownloadTask:
    if model_id not in MODEL_CATALOG:
        raise ValueError(f"Unknown model: {model_id}")
    with MANAGER_LOCK:
        task = TASKS.get(model_id)
        if task and task.thread and task.thread.is_alive():
            if task.state == "paused":
                task.pause.clear()
                task.state = "queued"
            return task
        task = DownloadTask(model_id=model_id, total=MODEL_CATALOG[model_id]["size"])
        task.thread = threading.Thread(target=_run_download, args=(task,), daemon=True)
        TASKS[model_id] = task
        task.thread.start()
        return task


def pause_download(model_id: str) -> None:
    with MANAGER_LOCK:
        task = TASKS.get(model_id)
        if task:
            task.pause.set()
            task.state = "paused"


def cancel_download(model_id: str) -> None:
    with MANAGER_LOCK:
        task = TASKS.get(model_id)
        if task:
            task.cancel.set()
            task.pause.clear()
            task.state = "cancelled"


def delete_model(model_id: str) -> bool:
    if model_id not in MODEL_CATALOG:
        raise ValueError(f"Unknown model: {model_id}")
    cancel_download(model_id)
    entry = MODEL_CATALOG[model_id]
    dest = model_path(entry)
    part = dest.with_suffix(dest.suffix + ".part")
    removed = False
    for p in (dest, part):
        if p.is_file():
            p.unlink(missing_ok=True)
            removed = True
    return removed


def downloads() -> list[dict]:
    with MANAGER_LOCK:
        return [t.to_dict() for t in TASKS.values()]


def missing(models: list[str]) -> list[str]:
    return [mid for mid in models if not model_path(MODEL_CATALOG[mid]).is_file()]


def ensure_models(models: list[str], auto_download: bool, license_accepted: bool) -> list[str]:
    """Scarica automaticamente i file mancanti se autorizzato; restituisce quelli ancora mancanti."""
    need = missing(models)
    if need and auto_download and license_accepted and not AIRGAP:
        for mid in need:
            start_download(mid)
    return need
