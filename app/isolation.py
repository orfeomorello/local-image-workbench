"""Isolamento del core di inferenza mantenendo l'accelerazione GPU.

- Windows: AppContainer senza capabilities di rete (il processo non puo' aprire socket).
- Linux: container Podman/Docker effimero con --network=none --read-only --tmpfs e /dev/dri.
- Airgap Mode: blocca comunque ogni download dei pesi lato host.
"""

from __future__ import annotations

import ctypes
import os
import struct
import platform
import shutil
import subprocess
from ctypes import wintypes
from pathlib import Path

from config import HOST_IP, MODELS, RUNTIME, ROOT, SDCPP_PORT, VAULT_DIR

APP_CONTAINER_SID = "S-1-15-2-1958404141-86561845-1752922682-3030337425-3662831143-1784631803-1129087"


class LaunchResult:
    def __init__(self, proc=None, method: str = "none", note: str = ""):
        self.proc = proc
        self.method = method
        self.note = note


def _grant_read(principal: str, path: Path) -> None:
    if not path.exists():
        return
    icacls = shutil.which("icacls.exe")
    if icacls:
        subprocess.run(
            [icacls, str(path), "/grant", f"*{principal}:(OI)(CI)(RX)"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            check=False,
        )


def _sid_to_bytes(sid_string: str):
    advapi32 = ctypes.windll.advapi32
    kernel32 = ctypes.windll.kernel32
    convert = advapi32.ConvertStringSidToSidW
    convert.argtypes = [wintypes.LPCWSTR, ctypes.POINTER(ctypes.c_void_p)]
    convert.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]

    ptr = ctypes.c_void_p()
    if not convert(sid_string, ctypes.byref(ptr)):
        raise OSError("ConvertStringSidToSidW fallita")
    try:
        sid_len = advapi32.GetLengthSid(ptr)
        return ctypes.string_at(ptr, sid_len)
    finally:
        kernel32.LocalFree(ptr)


def launch_appcontainer(args: list[str], cwd: Path, stdout) -> LaunchResult:
    """Avvia sd-server dentro un AppContainer senza capability 'internetClient'."""
    if platform.system() != "Windows":
        raise RuntimeError("AppContainer disponibile solo su Windows")

    sid_bytes = _sid_to_bytes(APP_CONTAINER_SID)
    _grant_read(APP_CONTAINER_SID, MODELS)
    _grant_read(APP_CONTAINER_SID, RUNTIME)
    _grant_read(APP_CONTAINER_SID, ROOT / "runtime" / "logs")
    VAULT_DIR.mkdir(parents=True, exist_ok=True)
    _grant_read(APP_CONTAINER_SID, VAULT_DIR)

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES = 0x00020009  # 9 | PROC_THREAD_ATTRIBUTE_INPUT
    EXTENDED_STARTUPINFO_PRESENT = 0x00080000
    STARTF_USESTDHANDLES = 0x00000100

    class SECURITY_CAPABILITIES(ctypes.Structure):
        _fields_ = [
            ("AppContainerSid", ctypes.c_void_p),
            ("Capabilities", ctypes.c_void_p),
            ("CapabilityCount", wintypes.DWORD),
            ("Reserved", wintypes.DWORD),
        ]

    class STARTUPINFOW(ctypes.Structure):
        _fields_ = [
            ("cb", wintypes.DWORD), ("lpReserved", wintypes.LPWSTR),
            ("lpDesktop", wintypes.LPWSTR), ("lpTitle", wintypes.LPWSTR),
            ("dwX", wintypes.DWORD), ("dwY", wintypes.DWORD),
            ("dwXSize", wintypes.DWORD), ("dwYSize", wintypes.DWORD),
            ("dwXCountChars", wintypes.DWORD), ("dwYCountChars", wintypes.DWORD),
            ("dwFillAttribute", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
            ("wShowWindow", wintypes.WORD), ("cbReserved2", wintypes.WORD),
            ("lpReserved2", ctypes.c_void_p),
            ("hStdInput", wintypes.HANDLE), ("hStdOutput", wintypes.HANDLE),
            ("hStdError", wintypes.HANDLE),
        ]

    class STARTUPINFOEX(ctypes.Structure):
        _fields_ = [("StartupInfo", STARTUPINFOW), ("lpAttributeList", ctypes.c_void_p)]

    class PROCESS_INFORMATION(ctypes.Structure):
        _fields_ = [
            ("hProcess", wintypes.HANDLE), ("hThread", wintypes.HANDLE),
            ("dwProcessId", wintypes.DWORD), ("dwThreadId", wintypes.DWORD),
        ]

    si = STARTUPINFOEX()
    si.StartupInfo.cb = ctypes.sizeof(STARTUPINFOEX)
    si.StartupInfo.dwFlags = STARTF_USESTDHANDLES
    handle = int(stdout.fileno())
    si.StartupInfo.hStdOutput = handle
    si.StartupInfo.hStdError = handle

    size = wintypes.DWORD()
    kernel32.InitializeProcThreadAttributeList.argtypes = [ctypes.c_void_p, wintypes.DWORD, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD)]
    kernel32.InitializeProcThreadAttributeList.restype = wintypes.BOOL
    kernel32.InitializeProcThreadAttributeList(None, 1, 0, ctypes.byref(size))
    attr = ctypes.create_string_buffer(size.value)
    if not kernel32.InitializeProcThreadAttributeList(attr, 1, 0, ctypes.byref(size)):
        raise OSError("InitializeProcThreadAttributeList fallita")

    cap = SECURITY_CAPABILITIES()
    sid_buf = ctypes.create_string_buffer(sid_bytes)
    cap.AppContainerSid = ctypes.addressof(sid_buf)
    cap.Capabilities = None
    cap.CapabilityCount = 0
    kernel32.UpdateProcThreadAttribute.argtypes = [
        ctypes.c_void_p, wintypes.DWORD, ctypes.c_size_t, ctypes.c_void_p, ctypes.c_size_t,
        ctypes.c_void_p, ctypes.POINTER(ctypes.c_size_t),
    ]
    kernel32.UpdateProcThreadAttribute.restype = wintypes.BOOL
    if not kernel32.UpdateProcThreadAttribute(
        attr, 0, PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES,
        ctypes.byref(cap), ctypes.sizeof(cap), None, None,
    ):
        raise OSError(ctypes.get_last_error(), "UpdateProcThreadAttribute fallita")
    si.lpAttributeList = ctypes.addressof(attr)

    pi = PROCESS_INFORMATION()
    cmd = subprocess.list2cmdline(args)
    kernel32.CreateProcessW.argtypes = [
        wintypes.LPCWSTR, wintypes.LPWSTR, ctypes.c_void_p, ctypes.c_void_p,
        wintypes.BOOL, wintypes.DWORD, ctypes.c_void_p, wintypes.LPCWSTR,
        ctypes.c_void_p, ctypes.POINTER(PROCESS_INFORMATION),
    ]
    kernel32.CreateProcessW.restype = wintypes.BOOL
    ok = kernel32.CreateProcessW(
        None, cmd, None, None, False,
        EXTENDED_STARTUPINFO_PRESENT | getattr(subprocess, "CREATE_NO_WINDOW", 0),
        None, str(cwd), ctypes.byref(si), ctypes.byref(pi),
    )
    if not ok:
        raise OSError(ctypes.get_last_error(), "CreateProcessW (AppContainer) fallita; verificare ACL su models/ e runtime/")

    kernel32.CloseHandle(pi.hThread)

    class ProcWrapper:
        def __init__(self, pid, handle):
            self.pid = pid
            self._handle = handle

        def poll(self):
            code = wintypes.DWORD()
            kernel32.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
            kernel32.GetExitCodeProcess(self._handle, ctypes.byref(code))
            return None if code.value == 259 else code.value

        def terminate(self):
            kernel32.TerminateProcess.argtypes = [wintypes.HANDLE, wintypes.UINT]
            kernel32.TerminateProcess(self._handle, 1)

        def wait(self, timeout=None):
            kernel32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
            ms = 0xFFFFFFFF if timeout is None else int(timeout * 1000)
            return kernel32.WaitForSingleObject(self._handle, ms)

    return LaunchResult(
        ProcWrapper(pi.dwProcessId, pi.hProcess),
        "appcontainer",
        "Core isolato in AppContainer senza capability di rete; GPU Vulkan accessibile.",
    )


def container_command(args: list[str]) -> list[str]:
    """Comando Podman/Docker per container effimero con GPU passthrough e rete disabilitata."""
    tool = shutil.which("podman") or shutil.which("docker")
    if not tool:
        raise RuntimeError("Podman o Docker non installato per l'isolamento in container")
    inner = [
        "/app/runtime/sdcpp/sd-server.exe" if False else "/opt/sdcpp/sd-server",
        "--listen-ip", "0.0.0.0", "--listen-port", str(SDCPP_PORT),
    ]
    # Rimuove i path Windows dall'elenco argomenti e usa i mount Linux.
    skip = {"--api-key-file", "--model-dir", "--diffusion-model", "--llm", "--vae", "--output-dir"}
    it = iter(args)
    extra = []
    for a in it:
        if a in skip:
            nxt = next(it, "")
            if a == "--model-dir":
                continue
            if a == "--api-key-file":
                extra += ["--api-key-file", "/run/secrets/sdcpp.key"]
            elif a == "--output-dir":
                extra += ["--output-dir", "/output"]
            elif a == "--diffusion-model":
                extra += ["--diffusion-model", "/models/" + Path(nxt).name]
            else:
                extra += [a, "/models/" + Path(nxt).name]
        else:
            extra.append(a)
    inner += extra
    gpu_args = ["--gpus", "all"] if shutil.which("nvidia-smi") else ["--device", "/dev/dri"]
    return [
        tool, "run", "--rm", "--network=none", "--read-only",
        "-p", f"127.0.0.1:{SDCPP_PORT}:{SDCPP_PORT}",
        "--tmpfs", "/run:rw,noexec,nosuid,size=64m",
        "--tmpfs", "/output:rw,nosuid,size=512m",
    ] + gpu_args + [
        "-v", f"{MODELS}:/models:ro",
        "-v", f"{RUNTIME}:/opt/sdcpp:ro",
        "-w", "/app",
        "ghcr.io/leejet/stable-diffusion.cpp:master-vulkan",
    ] + inner


def has_impersonate_privilege() -> bool:
    """AppContainer richiede SeImpersonatePrivilege (processo elevato)."""
    if platform.system() != "Windows":
        return False
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    tok = ctypes.c_void_p()
    if not k.OpenProcessToken(k.GetCurrentProcess(), 0x0008, ctypes.byref(tok)):  # TOKEN_QUERY
        return False
    try:
        size = wintypes.DWORD()
        k.GetTokenInformation(tok, 8, None, 0, ctypes.byref(size))  # TokenPrivileges
        buf = ctypes.create_string_buffer(size.value)
        if not k.GetTokenInformation(tok, 8, buf, size.value, ctypes.byref(size)):
            return False
        adv = ctypes.WinDLL("advapi32", use_last_error=True)

        class LUID(ctypes.Structure):
            _fields_ = [("LowPart", wintypes.DWORD), ("HighPart", wintypes.LONG)]

        luid = LUID()
        if not adv.LookupPrivilegeValueW(None, "SeImpersonatePrivilege", ctypes.byref(luid)):
            return False
        target = (luid.LowPart, luid.HighPart & 0xffffffff)
        count = struct.unpack_from("<I", buf, 0)[0]
        for i in range(count):
            p_low, p_high, attrs = struct.unpack_from("<IIQ", buf, 4 + i * 12)
            if (p_low, p_high) == target:
                return bool(attrs & 2)  # SE_PRIVILEGE_ENABLED
        return False
    finally:
        k.CloseHandle(tok)


def describe(mode: str) -> dict:
    return {
        "mode": mode,
        "available": mode == "off"
        or (mode == "appcontainer" and platform.system() == "Windows" and has_impersonate_privilege())
        or (mode == "container" and bool(shutil.which("podman") or shutil.which("docker"))),
        "elevation_required": mode in ("appcontainer", "auto") and platform.system() == "Windows"
        and not has_impersonate_privilege(),
        "airgap": os.environ.get("QWEN21_AIRGAP", "0") == "1",
    }
