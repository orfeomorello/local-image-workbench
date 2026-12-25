"""HardwareProfiler: rilevamento automatico hardware e profilo consigliato."""

from __future__ import annotations

import ctypes
import os
import platform
import re
import shutil
import subprocess
from dataclasses import asdict, dataclass, field

from config import ROOT


@dataclass
class GpuInfo:
    name: str
    vendor_id: str
    device_id: str
    driver_version: str
    device_type: str
    api_version: str = ""
    vram_mb: int | None = None
    backend: str = "Vulkan"


@dataclass
class HardwareReport:
    os: str
    cpu_count: int
    ram_total_gb: float
    ram_available_gb: float
    disk_free_gb: float
    gpus: list[GpuInfo] = field(default_factory=list)
    has_vulkan: bool = False
    recommended_profile: str = ""
    recommended_backend: str = ""
    recommended_variant: str = "turbo"
    recommended_resolution: int = 1024
    recommended_steps: int = 8
    notes: list[str] = field(default_factory=list)

    def to_dict(self) -> dict:
        return asdict(self)


def _ram_info() -> tuple[float, float]:
    if platform.system() == "Windows":
        class MEMORYSTATUSEX(ctypes.Structure):
            _fields_ = [
                ("dwLength", ctypes.c_ulong),
                ("dwMemoryLoad", ctypes.c_ulong),
                ("ullTotalPhys", ctypes.c_ulonglong),
                ("ullAvailPhys", ctypes.c_ulonglong),
                ("ullTotalPageFile", ctypes.c_ulonglong),
                ("ullAvailPageFile", ctypes.c_ulonglong),
                ("ullTotalVirtual", ctypes.c_ulonglong),
                ("ullAvailVirtual", ctypes.c_ulonglong),
                ("ullAvailExtendedVirtual", ctypes.c_ulonglong),
            ]

        st = MEMORYSTATUSEX()
        st.dwLength = ctypes.sizeof(MEMORYSTATUSEX)
        ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(st))
        return st.ullTotalPhys / 1024**3, st.ullAvailPhys / 1024**3

    with open("/proc/meminfo", encoding="utf-8") as f:
        vals = {}
        for line in f:
            k, _, rest = line.partition(":")
            vals[k] = int(rest.strip().split()[0]) / 1024**2
        return vals.get("MemTotal", 0.0), vals.get("MemAvailable", 0.0)


def _vram_windows() -> dict[str, int]:
    """WMI AdapterRAM e' troncato a 32 bit (>4 GB): usalo solo come fallback."""
    try:
        ps = (
            "Get-CimInstance Win32_VideoController | "
            "Select-Object Name, AdapterRAM | ConvertTo-Json -Compress"
        )
        out = subprocess.check_output(
            ["powershell", "-NoProfile", "-Command", ps],
            text=True,
            timeout=10,
        )
        import json

        data = json.loads(out)
        if isinstance(data, dict):
            data = [data]
        return {str(d["Name"]): int(d.get("AdapterRAM") or 0) // 1024**2 for d in data}
    except Exception:
        return {}


def _detect_vulkan_gpus() -> list[GpuInfo]:
    exe = shutil.which("vulkaninfo")
    if not exe:
        return []
    try:
        out = subprocess.check_output([exe, "--summary"], text=True, timeout=15, errors="replace")
    except Exception:
        return []

    gpus: list[GpuInfo] = []
    current: dict[str, str] = {}
    for line in out.splitlines():
        m = re.match(r"^\s*GPU\d+:\s*$", line)
        if m:
            if current.get("deviceName"):
                gpus.append(_make_gpu(current))
            current = {}
            continue
        kv = re.match(r"^\s*([\w.]+)\s*=\s*(.+?)\s*$", line)
        if kv:
            current[kv.group(1)] = kv.group(2)
    if current.get("deviceName"):
        gpus.append(_make_gpu(current))
    return gpus


def _make_gpu(d: dict[str, str]) -> GpuInfo:
    return GpuInfo(
        name=d.get("deviceName", "Unknown"),
        vendor_id=d.get("vendorID", ""),
        device_id=d.get("deviceID", ""),
        driver_version=d.get("driverVersion", ""),
        device_type=d.get("deviceType", ""),
        api_version=d.get("apiVersion", ""),
    )


def profile() -> HardwareReport:
    total, avail = _ram_info()
    gpus = _detect_vulkan_gpus()
    vram_map = _vram_windows() if platform.system() == "Windows" else {}
    for g in gpus:
        for name, mb in vram_map.items():
            if name and (name.lower() in g.name.lower() or g.name.lower() in name.lower()) and mb > 4096:
                # WMI tronca a 4095 MB il valore reale di schede >= 4 GB.
                g.vram_mb = None
                break

    disk_free = shutil.disk_usage(ROOT).free / 1024**3
    has_vulkan = bool(gpus)
    notes: list[str] = []

    discrete = [g for g in gpus if "DISCRETE" in g.device_type.upper()]
    primary = discrete[0] if discrete else (gpus[0] if gpus else None)
    is_arc = bool(primary and "Intel(R) Arc(TM) A770" in primary.name)
    vram_gb = 16.0 if is_arc else (primary.vram_mb / 1024 if primary and primary.vram_mb else None)

    backend = "sd.cpp (Vulkan)" if has_vulkan else "sd.cpp (CPU)"
    if is_arc:
        recommended_profile = "Top · Intel Arc A770 16 GB"
        resolution = 1024
        steps = 8
        notes.append("Intel Arc A770 rilevata: Vulkan con Flash Attention e Q4_K_M interamente in VRAM.")
    elif vram_gb is not None and vram_gb >= 12:
        recommended_profile = "Top · GPU discreta >= 12 GB"
        resolution = 1024
        steps = 8
    elif vram_gb is not None and vram_gb >= 8:
        recommended_profile = "Medio · GPU 8-12 GB"
        resolution = 768
        steps = 8
        notes.append("Profilo con VAE tiling e prefix cache q8_0 per ridurre il picco VRAM.")
    elif total >= 16:
        recommended_profile = "Medio · CPU/RAM >= 16 GB"
        resolution = 512
        steps = 8
        notes.append("Nessuna GPU Vulkan dedicata: inferenza con offload CPU, tempi piu' lunghi.")
    else:
        recommended_profile = "Entry · RAM limitata"
        resolution = 512
        steps = 8
        notes.append("Risorse minime: usare 512x512 e limitare le immagini di riferimento.")

    if not has_vulkan:
        notes.append("Vulkan non disponibile: verificare driver GPU.")

    return HardwareReport(
        os=f"{platform.system()} {platform.release()}",
        cpu_count=os.cpu_count() or 1,
        ram_total_gb=round(total, 1),
        ram_available_gb=round(avail, 1),
        disk_free_gb=round(disk_free, 1),
        gpus=gpus,
        has_vulkan=has_vulkan,
        recommended_profile=recommended_profile,
        recommended_backend=backend,
        recommended_variant="turbo",
        recommended_resolution=resolution,
        recommended_steps=steps,
        notes=notes,
    )
