"""InferenceBackend: astrazione comune e implementazione locale via sd-server (Vulkan)."""

from __future__ import annotations

import abc
import atexit
import ctypes
import json
import os
import secrets
import socket
import subprocess
import tempfile
import threading
import time
import urllib.error
import urllib.request
from pathlib import Path

import isolation
from config import (
    AIRGAP, HOST_IP, LOGS, MODEL_CATALOG, RUNTIME, ROOT, SDCPP_PORT,
    SIGMAS_TURBO, VARIANTS, load_settings, model_path, needed_models,
)
from model_manager import ensure_models, missing


class InferenceBackend(abc.ABC):
    @abc.abstractmethod
    def start(self) -> None: ...

    @abc.abstractmethod
    def stop(self) -> None: ...

    @abc.abstractmethod
    def healthy(self) -> bool: ...

    @abc.abstractmethod
    def submit(self, payload: dict) -> str: ...

    @abc.abstractmethod
    def job(self, job_id: str) -> dict: ...

    @abc.abstractmethod
    def cancel(self, job_id: str) -> dict: ...


def _pick_free_port(preferred: int) -> int:
    """Restituisce `preferred` se libera su HOST_IP, altrimenti una porta effimera libera."""
    try:
        with socket.create_connection((HOST_IP, preferred), timeout=0.2):
            occupied = True
    except OSError:
        occupied = False

    if not occupied:
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
                if os.name == "nt" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
                    s.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                s.bind((HOST_IP, preferred))
            return preferred
        except OSError:
            pass

    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        if os.name == "nt" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            s.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        s.bind((HOST_IP, 0))
        return int(s.getsockname()[1])


def _attach_kill_on_close_job(proc) -> int | None:
    """Su Windows associa `proc` a un Job Object con JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE."""
    if os.name != "nt":
        return None
    proc_handle = getattr(proc, "_handle", None)
    if proc_handle is None:
        return None
    job_handle = None
    try:
        from ctypes import wintypes

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

        class IO_COUNTERS(ctypes.Structure):
            _fields_ = [
                ("ReadOperationCount", ctypes.c_uint64),
                ("WriteOperationCount", ctypes.c_uint64),
                ("OtherOperationCount", ctypes.c_uint64),
                ("ReadTransferCount", ctypes.c_uint64),
                ("WriteTransferCount", ctypes.c_uint64),
                ("OtherTransferCount", ctypes.c_uint64),
            ]

        class JOBOBJECT_BASIC_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("PerProcessUserTimeLimit", ctypes.c_int64),
                ("PerJobUserTimeLimit", ctypes.c_int64),
                ("LimitFlags", wintypes.DWORD),
                ("MinimumWorkingSetSize", ctypes.c_size_t),
                ("MaximumWorkingSetSize", ctypes.c_size_t),
                ("ActiveProcessLimit", wintypes.DWORD),
                ("Affinity", ctypes.c_size_t),
                ("PriorityClass", wintypes.DWORD),
                ("SchedulingClass", wintypes.DWORD),
            ]

        class JOBOBJECT_EXTENDED_LIMIT_INFORMATION(ctypes.Structure):
            _fields_ = [
                ("BasicLimitInformation", JOBOBJECT_BASIC_LIMIT_INFORMATION),
                ("IoInfo", IO_COUNTERS),
                ("ProcessMemoryLimit", ctypes.c_size_t),
                ("JobMemoryLimit", ctypes.c_size_t),
                ("PeakProcessMemoryUsed", ctypes.c_size_t),
                ("PeakJobMemoryUsed", ctypes.c_size_t),
            ]

        kernel32.CreateJobObjectW.argtypes = [ctypes.c_void_p, wintypes.LPCWSTR]
        kernel32.CreateJobObjectW.restype = wintypes.HANDLE
        kernel32.SetInformationJobObject.argtypes = [
            wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD
        ]
        kernel32.SetInformationJobObject.restype = wintypes.BOOL
        kernel32.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
        kernel32.AssignProcessToJobObject.restype = wintypes.BOOL
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL

        job_handle = kernel32.CreateJobObjectW(None, None)
        if not job_handle:
            return None

        info = JOBOBJECT_EXTENDED_LIMIT_INFORMATION()
        info.BasicLimitInformation.LimitFlags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        ok = kernel32.SetInformationJobObject(
            job_handle, 9, ctypes.byref(info), ctypes.sizeof(info)
        )
        if not ok:
            kernel32.CloseHandle(job_handle)
            return None

        if not kernel32.AssignProcessToJobObject(job_handle, wintypes.HANDLE(int(proc_handle))):
            kernel32.CloseHandle(job_handle)
            return None
        return int(job_handle)
    except Exception:
        if job_handle:
            try:
                ctypes.WinDLL("kernel32", use_last_error=True).CloseHandle(job_handle)
            except Exception:
                pass
        return None


def _close_job_handle(handle: int | None) -> None:
    if os.name != "nt" or not handle:
        return
    try:
        from ctypes import wintypes

        kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL
        kernel32.CloseHandle(wintypes.HANDLE(int(handle)))
    except Exception:
        pass


class SdServerBackend(InferenceBackend):
    """Core C++ stable-diffusion.cpp (sd-server) su loopback, con API nativa /sdcpp/v1."""

    def __init__(self, port: int = SDCPP_PORT, settings: dict | None = None):
        self.port = port
        self.active_port = port
        self.settings = settings or load_settings()
        self.proc = None
        self.isolation_method = "none"
        self.isolation_note = ""
        self._lock = threading.RLock()
        self._api_key = ""
        self._key_file: Path | None = None
        self._log_file = None
        self._job_handle: int | None = None
        self._helper_job_handle: int | None = None
        atexit.register(self.stop)

    @property
    def base(self) -> str:
        return f"http://{HOST_IP}:{self.active_port}"

    def update_settings(self, settings: dict) -> bool:
        """Aggiorna le impostazioni; riavvia il core se richiesto."""
        need_restart = any(
            settings.get(k) != self.settings.get(k)
            for k in ("isolation", "backend", "sequential_mode", "decoder", "lora")
        )
        self.settings = dict(settings)
        if need_restart and self.proc:
            self.stop()
            self.start()
        return need_restart

    @property
    def headers(self) -> dict[str, str]:
        return {
            "Authorization": f"Bearer {self._api_key}",
            "Content-Type": "application/json",
        }

    def _request(self, method: str, path: str, body: dict | None = None, timeout: int = 30) -> dict:
        data = json.dumps(body).encode("utf-8") if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, headers=self.headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=timeout) as resp:
                raw = resp.read()
                return json.loads(raw) if raw else {}
        except urllib.error.HTTPError as e:
            detail = e.read().decode("utf-8", errors="replace")
            msg = detail[:400]
            try:
                parsed = json.loads(detail)
                if isinstance(parsed, dict):
                    err = parsed.get("error")
                    if isinstance(err, dict):
                        msg = str(err.get("message") or detail[:400])
                    elif err:
                        msg = str(err)
            except json.JSONDecodeError:
                pass
            raise RuntimeError(f"sd-server HTTP {e.code}: {msg}") from None
        except urllib.error.URLError as e:
            raise RuntimeError(f"sd-server non raggiungibile: {e.reason}") from None
        except (ConnectionResetError, BrokenPipeError, OSError) as e:
            if self.proc is not None and self.proc.poll() is not None:
                # Il processo sd-server e' terminato inaspettatamente: ripulisci lo stato
                # cosi' la prossima richiesta lo riavvia automaticamente.
                self.stop()
            raise RuntimeError(
                f"Connessione chiusa da sd-server ({e}). "
                "Possibile payload troppo grande o riavvio del core C++: riprova."
            ) from None

    def start(self) -> None:
        with self._lock:
            if self.healthy():
                return
            exe = RUNTIME / "sd-server.exe"
            if not exe.is_file():
                raise RuntimeError(f"Binario Vulkan non trovato: {exe}; eseguire setup.py")

            LOGS.mkdir(parents=True, exist_ok=True)
            self._api_key = secrets.token_hex(32)
            fd, key_name = tempfile.mkstemp(prefix="sdcpp_key_", suffix=".txt", dir=str(LOGS))
            os.close(fd)
            self._key_file = Path(key_name)
            self._key_file.write_text(self._api_key + "\n", encoding="utf-8")
            try:
                os.chmod(self._key_file, 0o600)
            except OSError:
                pass

            mode = self.settings.get("isolation", "off")
            self.active_port = self.port if mode == "container" else _pick_free_port(self.port)
            if self.active_port != self.port:
                print(
                    f"[sd-server] Port {self.port} is busy: starting core on {HOST_IP}:{self.active_port}",
                    flush=True,
                )

            dit = model_path(MODEL_CATALOG["dit_turbo"])
            llm = model_path(MODEL_CATALOG["text_encoder"])
            vae_path = model_path(MODEL_CATALOG["vae"])
            args = [
                str(exe),
                "--model-dir", str(ROOT / "models"),
                "--listen-ip", HOST_IP,
                "--listen-port", str(self.active_port),
                "--api-key-file", str(self._key_file),
                "--weight-residency-ttl", "0",
                "--no-media-view",
                "--disable-image-metadata",
                "--diffusion-model", str(dit),
                "--llm", str(llm),
                "--vae", str(vae_path),
                "--sigmas", "qwen-image-2.1-turbo",
                "--steps", "8",
                "--cfg-scale", "1.0",
                "--sampling-method", "euler",
                "--attn-type", "off,diffusion=flash",
                "--model-args", "qwen_image_2_1_prefix_cache_type=q8_0",
            ]

            # Pipeline strettamente sequenziale / risparmio VRAM (§3.2 specifica).
            if self.settings.get("sequential_mode", True):
                args += ["--offload-to-cpu", "--vae-tiling", "--vae-tile-size", "512"]

            # TAEQI2.1 come decoder leggero (§2, §7).
            if self.settings.get("decoder") == "tae" and model_path(MODEL_CATALOG["tae"]).is_file():
                args += ["--tae", str(model_path(MODEL_CATALOG["tae"]))]

            # LoRA Turbo (§2).
            if self.settings.get("lora") and model_path(MODEL_CATALOG["lora_turbo"]).is_file():
                args += ["--lora-model-dir", str(ROOT / "models" / "loras")]

            # Backend alternativo Intel (§5.2 v1.5): SYCL richiede build sd.cpp con SYCL.
            backend = self.settings.get("backend", "auto")
            if backend == "sycl" and "SD_SYCL" in os.environ:
                args += ["--backend", "diffusion=sycl0"]
            elif backend == "openvino":
                # OpenVINO GenAI richiede pesi IR separati dal GGUF: non e' attivabile
                # sul core sd.cpp senza conversione. Rimane disponibile come profilo dedicato.
                pass

            LOGS.mkdir(parents=True, exist_ok=True)
            self._log_path = LOGS / "sd-server.log"
            self._log_file = open(self._log_path, "wb")
            def launch_plain(note: str):
                self.isolation_method = "off"
                self.isolation_note = note
                self.proc = subprocess.Popen(
                    args, cwd=str(ROOT), stdout=self._log_file, stderr=subprocess.STDOUT,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )

            try:
                if os.name == "nt" and mode in ("auto", "firewall"):
                    fw_ok, fw_note = isolation.ensure_firewall_isolation(exe)
                    if fw_ok:
                        self.isolation_method = "firewall"
                        self.isolation_note = fw_note
                        self.proc = subprocess.Popen(
                            args, cwd=str(ROOT), stdout=self._log_file, stderr=subprocess.STDOUT,
                            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                        )
                    else:
                        launch_plain(f"{fw_note} Fallback su loopback.")
                elif mode == "appcontainer":
                    try:
                        result = isolation.launch_appcontainer(args, ROOT, self._log_file)
                        self.proc = result.proc
                        self.isolation_method = result.method
                        self.isolation_note = result.note
                    except Exception as e:
                        launch_plain(f"AppContainer non disponibile ({e}); fallback su loopback. "
                                     "Eseguire elevate o usare Airgap Mode / container Linux.")
                elif mode == "container":
                    try:
                        cmd = isolation.container_command(args)
                        self.proc = subprocess.Popen(cmd, cwd=str(ROOT), stdout=self._log_file,
                                                     stderr=subprocess.STDOUT)
                        self.isolation_method = "container"
                        self.isolation_note = "Container effimero --network=none --tmpfs /output con /dev/dri."
                    except Exception as e:
                        launch_plain(f"Container non disponibile ({e}); fallback su loopback.")
                else:
                    launch_plain("Processo locale su loopback (Airgap Mode disponibile).")
            except Exception:
                self.stop()
                raise

            self._job_handle = _attach_kill_on_close_job(self.proc)
            helper = getattr(self.proc, "helper_proc", None)
            if helper is not None:
                self._helper_job_handle = _attach_kill_on_close_job(helper)

            if self.isolation_method == "appcontainer" and mode == "auto":
                try:
                    self._wait_ready(20.0)
                    return
                except RuntimeError as e:
                    # Fallback sicuro su loopback se AppContainer blocca Vulkan o loopback a runtime.
                    try:
                        if self.proc is not None and self.proc.poll() is None:
                            self.proc.terminate()
                            self.proc.wait(timeout=2.0)
                    except BaseException:
                        pass
                    self.proc = None
                    _close_job_handle(self._job_handle)
                    self._job_handle = None
                    _close_job_handle(self._helper_job_handle)
                    self._helper_job_handle = None
                    launch_plain(f"AppContainer non operativo ({e}); fallback su loopback.")
                    self._job_handle = _attach_kill_on_close_job(self.proc)

            self._wait_ready(90.0)

    def _wait_ready(self, timeout_s: float) -> None:
        deadline = time.time() + timeout_s
        while time.time() < deadline:
            if self.proc is None or self.proc.poll() is not None:
                raise RuntimeError("sd-server terminato all'avvio; vedere runtime/logs/sd-server.log")
            try:
                self._request("GET", "/sdcpp/v1/capabilities", timeout=2)
                return
            except RuntimeError:
                time.sleep(0.4)
        raise RuntimeError("Timeout avvio sd-server")

    def healthy(self) -> bool:
        if self.proc is None or self.proc.poll() is not None or not self._api_key:
            return False
        try:
            self._request("GET", "/sdcpp/v1/capabilities", timeout=2)
            return True
        except Exception:
            return False

    def stop(self) -> None:
        with self._lock:
            try:
                if self.proc is not None:
                    try:
                        if self.proc.poll() is None:
                            self.proc.terminate()
                            try:
                                self.proc.wait(timeout=2.0)
                            except BaseException:
                                try:
                                    self.proc.kill()
                                    self.proc.wait(timeout=1.5)
                                except BaseException:
                                    pass
                    except BaseException:
                        try:
                            self.proc.kill()
                        except BaseException:
                            pass
            finally:
                self.proc = None
                _close_job_handle(self._job_handle)
                self._job_handle = None
                _close_job_handle(self._helper_job_handle)
                self._helper_job_handle = None
                if self._log_file:
                    try:
                        self._log_file.close()
                    except OSError:
                        pass
                    self._log_file = None
                log_p = getattr(self, "_log_path", None) or (LOGS / "sd-server.log")
                try:
                    if log_p.is_file():
                        log_p.unlink(missing_ok=True)
                except OSError:
                    pass
                if self._key_file:
                    try:
                        self._key_file.write_bytes(b"\x00" * max(64, len(self._api_key)))
                    except OSError:
                        pass
                    try:
                        self._key_file.unlink(missing_ok=True)
                    except OSError:
                        pass
                    self._key_file = None
                self._api_key = ""

    def capabilities(self) -> dict:
        return self._request("GET", "/sdcpp/v1/capabilities")

    def ensure_ready(self, variant: str, decoder: str, use_lora: bool) -> list[str]:
        """Scarica automaticamente i modelli mancanti (se consentito) prima della generazione."""
        ids = needed_models(variant, decoder, use_lora)
        settings = self.settings
        return ensure_models(ids, settings.get("auto_download", True), settings.get("license_accepted", False))

    def submit(self, payload: dict) -> str:
        resp = self._request("POST", "/sdcpp/v1/img_gen", payload, timeout=60)
        if "id" not in resp:
            raise RuntimeError(json.dumps(resp, ensure_ascii=False)[:400])
        return resp["id"]

    def job(self, job_id: str) -> dict:
        return self._request("GET", f"/sdcpp/v1/jobs/{job_id}")

    def cancel(self, job_id: str) -> dict:
        return self._request("POST", f"/sdcpp/v1/jobs/{job_id}/cancel")

    def build_payload(
        self,
        prompt: str,
        variant: str = "turbo",
        width: int = 1024,
        height: int = 1024,
        steps: int | None = None,
        cfg: float | None = None,
        seed: int = -1,
        ref_images: list[str] | None = None,
        mask_image: str | None = None,
        strength: float = 0.9,
        preview: str = "none",
        rgba: bool = False,
    ) -> dict:
        if variant not in VARIANTS:
            raise ValueError(f"Variante non supportata: {variant}")
        v = VARIANTS[variant]
        sigmas = list(v["sigmas"])
        n_steps = int(steps or v["steps"])
        if variant == "turbo":
            n_steps = len(sigmas) - 1
        cfg_val = float(cfg if cfg is not None else v["cfg"])

        if rgba:
            p = prompt.strip()
            if not p.startswith("This is an RGBA image with transparency."):
                prompt = "This is an RGBA image with transparency. " + p
            if "alpha channel" not in p.lower():
                prompt = prompt + " The image has alpha channel and the background is transparent."

        required = needed_models(variant, self.settings.get("decoder", "vae"), self.settings.get("lora", False))
        still_missing = missing(required)
        if still_missing:
            raise RuntimeError(
                "Modelli mancanti: " + ", ".join(still_missing)
                + ". Accetta la licenza e avvia il download nella scheda Modelli."
            )

        model_files = {
            "diffusion_model": f"diffusion_models/{MODEL_CATALOG[v['dit']]['filename']}",
            "llm": f"text_encoders/{MODEL_CATALOG['text_encoder']['filename']}",
            "vae": f"vae/{MODEL_CATALOG['vae']['filename']}",
        }
        if self.settings.get("decoder") == "tae":
            model_files["tae"] = f"vae/{MODEL_CATALOG['tae']['filename']}"
        lora_entries = []
        if self.settings.get("lora") and model_path(MODEL_CATALOG["lora_turbo"]).is_file():
            lora_entries = [{"path": MODEL_CATALOG["lora_turbo"]["filename"], "multiplier": 1.0}]

        payload = {
            "prompt": prompt,
            "negative_prompt": "",
            "width": width,
            "height": height,
            "seed": seed,
            "batch_count": 1,
            "embed_image_metadata": False,
            "ref_images": ref_images or [],
            "preview": preview,
            "preview_interval": 2,
            "sample_params": {
                "scheduler": "discrete",
                "sample_method": v["sampling_method"],
                "sample_steps": n_steps,
                "custom_sigmas": sigmas,
                "guidance": {"txt_cfg": cfg_val},
            },
            "lora": lora_entries,
            "vae_tiling_params": {
                "enabled": max(width, height) > 768,
                "tile_size_w": 512,
                "tile_size_h": 512,
            },
            "output_format": "png",
            "output_compression": 100,
            "model": {
                "recipe": v["recipe"],
                "models": model_files,
            },
        }
        if mask_image and ref_images:
            s_val = max(0.05, min(1.0, float(strength)))
            payload["init_image"] = ref_images[0]
            payload["mask_image"] = mask_image
            payload["strength"] = s_val
        return payload
