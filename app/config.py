"""Configurazione condivisa e manifest dei modelli per Qwen-Image-2.1 (PC + Android)."""

from __future__ import annotations

import json
import os
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
MODELS = ROOT / "models"
RUNTIME = ROOT / "runtime" / "sdcpp"
WEB = Path(__file__).resolve().parent / "web"
LOGS = ROOT / "runtime" / "logs"
VAULT_DIR = ROOT / "runtime" / "vault"
CONFIG_LOCAL = ROOT / "config.local.json"
SETTINGS = ROOT / "settings.json"

HOST_IP = "127.0.0.1"
HOST_PORT = int(os.environ.get("QWEN21_PORT", "8369"))
SDCPP_PORT = int(os.environ.get("QWEN21_SDCPP_PORT", "8368"))
AIRGAP = os.environ.get("QWEN21_AIRGAP", "0") == "1"
SDCPP_RELEASE = "master-1307-0a45f1e"
SDCPP_ZIP_SHA256 = "C5243240D92027D2B59E835E8E863D83BFAD5494B2BA551707189767EF56B8F8"
SDCPP_ZIP_URL = (
    "https://github.com/leejet/stable-diffusion.cpp/releases/download/"
    f"{SDCPP_RELEASE}/sd-master-0a45f1e-bin-win-vulkan-x64.zip"
)

SIGMAS_TURBO = [
    1.0, 0.978453, 0.95418, 0.926626, 0.89508,
    0.845148, 0.704534, 0.414568, 0.0,
]

# SHA-256 verificati. I pesi NON sono inclusi nel repository:
# l'utente li fornisce oppure l'app li scarica dopo accettazione esplicita della licenza.
MODEL_CATALOG = {
    "dit_turbo": {
        "id": "dit_turbo",
        "label": "Image Generator · Turbo Q4_K_M (default · 8 steps)",
        "category": "diffusion_models",
        "filename": "qwen-image-2.1-turbo-Q4_K_M.gguf",
        "source_dir": "UNET",
        "size": 4199565120,
        "sha256": "8940E8B522AF886E0C0F5AFDDF720E82DD223CB9A43580B5F61C4D740452AC20",
        "url": "https://huggingface.co/unsloth/Qwen-Image-2.1-Turbo-GGUF/resolve/main/qwen-image-2.1-turbo-Q4_K_M.gguf",
        "license": "Qwen Research License (research / non-commercial use)",
        "required": True,
        "tier": "core",
        "group": "turbo",
    },
    "text_encoder": {
        "id": "text_encoder",
        "label": "Prompt & Vision Reader · Qwen3-VL-8B W4A8",
        "category": "text_encoders",
        "filename": "qwen3vl_8b_w4a8.safetensors",
        "source_dir": "Text-encoder",
        "size": 6312105364,
        "sha256": "7754425E55E7BEA2BFDE4DDE59A4CC236CB44E5EE9C215EA66EF8D47012824EB",
        "url": "https://huggingface.co/Comfy-Org/Qwen-Image-2.1/resolve/main/text_encoders/qwen3vl_8b_w4a8.safetensors",
        "license": "Qwen Research License (research / non-commercial use)",
        "required": True,
        "tier": "core",
        "group": "turbo",
    },
    "vae": {
        "id": "vae",
        "label": "Image Decoder · VAE BF16 (high fidelity / RGBA)",
        "category": "vae",
        "filename": "qwen_image_2.1_vae_bf16.safetensors",
        "source_dir": "VAE",
        "size": 675509688,
        "sha256": "BB21F7473051E1AC368515DD3F2E15CD44D7A11748EE8823E1DDCA3E4876B7C9",
        "url": "https://huggingface.co/Comfy-Org/Qwen-Image-2.1/resolve/main/vae/qwen_image_2.1_vae_bf16.safetensors",
        "license": "Qwen Research License (research / non-commercial use)",
        "required": True,
        "tier": "core",
        "group": "turbo",
    },
    "tae": {
        "id": "tae",
        "label": "Fast Decoder · TAEQI2.1 (optional · fast preview)",
        "category": "vae",
        "filename": "taeqi2_1.safetensors",
        "source_dir": "TAE",
        "size": 30591264,
        "sha256": "6578B31CC5E336233A2C842EBA61B56425BBCAC97C7088705F7C7DB93291887E",
        "url": "https://huggingface.co/madebyollin/taeqi2_1/resolve/main/taeqi2_1.safetensors",
        "license": "MIT / Qwen Research License for derivative weights",
        "required": False,
        "tier": "optional",
        "group": "turbo",
    },
    "dit_standard": {
        "id": "dit_standard",
        "label": "Image Generator · Standard Q4_K_M (optional · 20 steps)",
        "category": "diffusion_models",
        "filename": "qwen_image_2.1_Q4_K_M.gguf",
        "source_dir": "UNET",
        "size": 4189343904,
        "sha256": "DC956C958FBFA1D5C64EC316D7E865283D17D97A9EB332A4A74A4D63AFAAE9A5",
        "url": "https://huggingface.co/leejet/Qwen-Image-2.1-GGUF/resolve/main/qwen_image_2.1-Q4_K_M.gguf",
        "license": "Qwen Research License (research / non-commercial use)",
        "required": False,
        "tier": "optional",
        "group": "standard",
    },
    "lora_turbo": {
        "id": "lora_turbo",
        "label": "↳ Turbo LoRA 8-step (optional · speeds up Standard DiT)",
        "category": "loras",
        "filename": "qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors",
        "source_dir": "LoRA",
        "size": 913314512,
        "sha256": "208DD43250E1E01467BA190572AE2E7107A7870EC1FF026BC65F791FA1E80E95",
        "url": "https://huggingface.co/Comfy-Org/Qwen-Image-2.1/resolve/main/loras/qwen_image_2.1_turbo_lora_avg_rank_178_bf16.safetensors",
        "license": "Qwen Research License (research / non-commercial use)",
        "required": False,
        "tier": "optional",
        "group": "standard",
    },
}

TURBO_PACK_IDS = ["dit_turbo", "text_encoder", "vae", "tae"]
STANDARD_PACK_IDS = ["dit_standard", "text_encoder", "vae"]

VARIANTS = {
    "turbo": {
        "label": "Turbo · 8 steps",
        "recipe": "qwen-image-21-turbo",
        "dit": "dit_turbo",
        "steps": 8,
        "cfg": 1.0,
        "sigmas": SIGMAS_TURBO,
        "sampling_method": "euler",
    },
    "standard": {
        "label": "Standard · 20 steps",
        "recipe": "qwen-image-21",
        "dit": "dit_standard",
        "steps": 20,
        "cfg": 6.0,
        "sigmas": [],
        "sampling_method": "euler",
    },
}

RGBA_PROMPT_PREFIX = "This is an RGBA image with transparency. "
RGBA_PROMPT_SUFFIX = " The image has alpha channel and the background is transparent."

DEFAULT_SETTINGS = {
    "language": "auto",        # auto | en | it | ...
    "license_accepted": False,
    "auto_download": True,
    "isolation": "auto",       # auto | firewall | off | appcontainer | container
    "backend": "auto",         # auto (Vulkan) | sycl | openvino
    "sequential_mode": True,   # pesi uno alla volta, offload CPU
    "decoder": "tae",          # tae (veloce) | vae (alta fedelta' / RGBA)
    "lora": False,             # usa LoRA Turbo sul DiT standard
    "vault_default_ttl": 0,    # secondi, 0 = nessuna auto-distruzione
    "output_dir": str(ROOT / "output"),
}


def load_settings() -> dict:
    s = dict(DEFAULT_SETTINGS)
    if SETTINGS.is_file():
        try:
            s.update(json.loads(SETTINGS.read_text(encoding="utf-8")))
        except Exception:
            pass
    return s


def save_settings(data: dict) -> dict:
    s = load_settings()
    for k in DEFAULT_SETTINGS:
        if k in data:
            s[k] = data[k]
    SETTINGS.write_text(json.dumps(s, indent=2, ensure_ascii=False), encoding="utf-8")
    return s


def model_path(entry: dict) -> Path:
    return MODELS / entry["category"] / entry["filename"]


def source_path(entry: dict) -> Path:
    return ROOT / entry["source_dir"] / entry["filename"]


def needed_models(variant: str = "turbo", decoder: str = "vae", use_lora: bool = False) -> list[str]:
    ids = ["dit_turbo" if variant == "turbo" else "dit_standard", "text_encoder", decoder]
    if use_lora:
        ids.append("lora_turbo")
    return ids
