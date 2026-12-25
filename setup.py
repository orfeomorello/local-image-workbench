"""Setup automatico per Qwen-Image-2.1 PC: runtime C++ Vulkan + pesi con SHA-256.

Uso:
  python setup.py --all                 # scarica/verifica binario e modelli core
  python setup.py --all --optional      # include anche TAEQI2.1 e LoRA Turbo
  python setup.py --check               # verifica soltanto i file presenti
  python setup.py --airgap              # solo file locali, nessuna rete
"""

from __future__ import annotations

import argparse
import os
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.request
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent / "app"))

from config import (
    AIRGAP, MODEL_CATALOG, RUNTIME, ROOT, SDCPP_RELEASE, SDCPP_ZIP_SHA256, SDCPP_ZIP_URL,
    save_settings,
)
from hardware_profiler import profile
from model_manager import ensure_links, sha256_file, start_download, downloads

LICENSE_TEXT = """
I pesi Qwen-Image-2.1 e derivati sono distribuiti sotto Qwen RESEARCH LICENSE AGREEMENT
(ricerca / valutazione, uso non commerciale; per uso commerciale serve una licenza separata
da Hangzhou Tongyi Laboratory Technology Co., Ltd. - model-business@notice.qwencloud.com).
Testo integrale: https://huggingface.co/Qwen/Qwen-Image-2.1/blob/main/LICENSE

"Qwen is licensed under the Qwen RESEARCH LICENSE AGREEMENT,
Copyright (c) 2026 Hangzhou Tongyi Laboratory Technology Co., Ltd. All Rights Reserved."

Questo runner e' un progetto indipendente non affiliato: LOCAL IMAGE WORKBENCH e' il nome
del prodotto, mentre "Qwen-Image-2.1" e' citato solo come modello supportato.
I pesi NON sono inclusi nel repository: vengono scaricati esplicitamente dall'utente
e verificati via SHA-256. Il codice dell'app e' sotto Apache-2.0 (vedere LICENSE e NOTICE).
"""


def check_runtime() -> bool:
    exe = RUNTIME / "sd-server.exe"
    return exe.is_file() and (RUNTIME / "stable-diffusion.dll").is_file()


def download_runtime() -> None:
    RUNTIME.parent.mkdir(parents=True, exist_ok=True)
    zip_path = RUNTIME / "sd-win-vulkan.zip"
    ok = zip_path.is_file() and (sha256_file(zip_path) or "").lower() == SDCPP_ZIP_SHA256.lower()
    if not ok:
        if AIRGAP:
            raise RuntimeError("Airgap Mode: runtime sd.cpp mancante o con checksum errato")
        print(f"Download core C++ sd.cpp {SDCPP_RELEASE} (Vulkan Windows x64)…", flush=True)
        urllib.request.urlretrieve(SDCPP_ZIP_URL, zip_path)
    digest = sha256_file(zip_path)
    if digest.lower() != SDCPP_ZIP_SHA256.lower():
        zip_path.unlink(missing_ok=True)
        raise RuntimeError("SHA-256 del runtime non corrispondente")
    print("SHA-256 runtime verificato.", flush=True)
    with zipfile.ZipFile(zip_path) as z:
        z.extractall(RUNTIME)
    print(f"Runtime pronto in {RUNTIME}", flush=True)


def wait_download(ids: list[str]) -> None:
    for mid in ids:
        task = start_download(mid)
        last = -1
        while True:
            d = next((t for t in downloads() if t["id"] == mid), None)
            if not d:
                break
            pct = int(d["done"] / max(1, d["total"]) * 100)
            if pct != last:
                sys.stdout.write(f"\r  {MODEL_CATALOG[mid]['filename']}: {pct}%  ")
                sys.stdout.flush()
                last = pct
            if d["state"] in ("completed", "failed", "cancelled"):
                print()
                if d["state"] != "completed":
                    raise RuntimeError(f"Download {mid} {d['state']}: {d['error'] or ''}")
                break
            time.sleep(0.4)
        _ = task


def install_python_deps() -> None:
    try:
        import cryptography  # noqa: F401
        print("Dipendenze Python (cryptography) già presenti.")
        return
    except ImportError:
        pass
    if AIRGAP:
        raise RuntimeError("cryptography mancante e Airgap Mode attivo: installarla manualmente")
    print("Installazione cryptography (Vault AES-256-GCM)…")
    subprocess.check_call([sys.executable, "-m", "pip", "install", "-r", str(ROOT / "requirements.txt")])


def main() -> int:
    ap = argparse.ArgumentParser(description="Setup Qwen-Image-2.1 PC")
    ap.add_argument("--core", action="store_true", help=" Scarica il runtime sd.cpp Vulkan")
    ap.add_argument("--models", action="store_true", help=" Scarica i modelli core mancanti")
    ap.add_argument("--optional", action="store_true", help=" Include TAEQI2.1 e LoRA Turbo")
    ap.add_argument("--all", action="store_true", help=" Equivalente a --core --models")
    ap.add_argument("--check", action="store_true", help=" Solo verifica, nessun download")
    ap.add_argument("--airgap", action="store_true", help=" Nessun accesso alla rete")
    ap.add_argument("--no-deps", action="store_true", help=" Non installare dipendenze Python")
    ap.add_argument("--yes", action="store_true", help=" Accetta la licenza senza prompt")
    args = ap.parse_args()

    if args.airgap or AIRGAP:
        os.environ["QWEN21_AIRGAP"] = "1"
        args.check = True

    if args.all:
        args.core = args.models = True

    h = profile()
    print("=== Local Image Workbench · Setup PC (runner per Qwen-Image-2.1) ===")
    print(f"Profilo: {h.recommended_profile} | {h.recommended_backend}")
    print(f"RAM: {h.ram_total_gb} GB | Disco libero: {h.disk_free_gb} GB | GPU: "
          + (", ".join(g.name for g in h.gpus) or "nessuna"))
    print(LICENSE_TEXT)

    if not args.check:
        accepted = args.yes or input("Accetti la Qwen Research License (uso non commerciale) per scaricare i pesi? [s/N] ").strip().lower() in ("s", "si", "y", "yes")
        if accepted:
            save_settings({"license_accepted": True, "auto_download": True})
        else:
            print("Licenza non accettata: nessun download automatico verra' effettuato.")
            save_settings({"license_accepted": False, "auto_download": False})
            return 0
        if not args.no_deps:
            install_python_deps()

    ensure_links()
    if args.core:
        download_runtime()

    ids = []
    if args.models:
        ids += ["dit_turbo", "text_encoder", "vae"]
    if args.optional:
        ids += ["tae", "lora_turbo", "dit_standard"]

    print("\nVerifica modelli:")
    for mid, e in MODEL_CATALOG.items():
        p = ROOT / "models" / e["category"] / e["filename"]
        ok = p.is_file()
        digest = sha256_file(p) if ok else None
        valid = digest is not None and digest.lower() == e["sha256"].lower()
        tag = "OK" if valid else ("CHECKSUM ERRATO" if ok else "MANCANTE")
        print(f"  [{tag:^16}] {e['filename']}  ({e['size']/1024**3:.2f} GB)")
    if ids:
        to_get = [mid for mid in ids if not (ROOT / "models" / MODEL_CATALOG[mid]["category"] / MODEL_CATALOG[mid]["filename"]).is_file()]
        if to_get:
            print("\nDownload modelli mancanti (HTTP Range riprendibile + SHA-256):")
            wait_download(to_get)

    print("\nSetup completato. Avvio: .\\run.bat  oppure  python app\\server.py")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
