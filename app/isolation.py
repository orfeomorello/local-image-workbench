"""Isolamento del core di inferenza mantenendo l'accelerazione GPU.

- Windows: AppContainer senza capability 'internetClient' (nessun accesso Internet;
  solo 'privateNetworkClientServer' + LoopbackExempt locale per /sdcpp/v1 su 127.0.0.1).
- Linux: container Podman/Docker effimero con --network=none --read-only --tmpfs e /dev/dri.
- Airgap Mode: blocca comunque ogni download dei pesi lato host.
"""

from __future__ import annotations

import ctypes
import json
import os
import platform
import shutil
import struct
import subprocess
import time
from ctypes import wintypes
from pathlib import Path

from config import HOST_IP, MODELS, RUNTIME, ROOT, SDCPP_PORT

APP_CONTAINER_NAME = "LocalImageWorkbench.Core"
PRIVATE_NET_CAP_SID = "S-1-15-3-3"  # privateNetworkClientServer (no internetClient)
FW_RULE_OUT = "LocalImageWorkbench-sd-server-BlockOut"
FW_RULE_IN = "LocalImageWorkbench-sd-server-BlockIn"


class LaunchResult:
    def __init__(self, proc=None, method: str = "none", note: str = ""):
        self.proc = proc
        self.method = method
        self.note = note


def is_admin() -> bool:
    """True se il processo corrente su Windows è elevato (Amministratore)."""
    if platform.system() != "Windows":
        return False
    try:
        return bool(ctypes.windll.shell32.IsUserAnAdmin())
    except Exception:
        return False


def _grant_read(principal_sid: str, path: Path) -> None:
    if not path.exists():
        return
    icacls = shutil.which("icacls.exe") or r"C:\Windows\System32\icacls.exe"
    if icacls and os.path.isfile(icacls):
        subprocess.run(
            [icacls, str(path), "/grant", f"*{principal_sid}:(OI)(CI)(RX)"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=10,
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )


def _grant_traverse(principal_sid: str, path: Path) -> None:
    """Concede RX SOLO sulla cartella stessa (senza ereditarietà su Vault/output/sorgenti)."""
    if not path.exists():
        return
    icacls = shutil.which("icacls.exe") or r"C:\Windows\System32\icacls.exe"
    if icacls and os.path.isfile(icacls):
        subprocess.run(
            [icacls, str(path), "/grant", f"*{principal_sid}:(RX)"],
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=10,
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )


def _is_loopback_exempt(sid_str: str) -> bool:
    checknet = shutil.which("CheckNetIsolation.exe") or r"C:\Windows\System32\CheckNetIsolation.exe"
    if not os.path.isfile(checknet):
        return False
    try:
        res = subprocess.run(
            [checknet, "LoopbackExempt", "-s"],
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return sid_str.lower() in (res.stdout or "").lower()
    except Exception:
        return False


def _ensure_appcontainer_sid() -> tuple[int, str]:
    """Crea o recupera il profilo AppContainer di Windows e restituisce (PSID, SID string)."""
    userenv = ctypes.WinDLL("userenv", use_last_error=True)
    advapi32 = ctypes.WinDLL("advapi32", use_last_error=True)
    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)

    userenv.CreateAppContainerProfile.argtypes = [
        wintypes.LPCWSTR, wintypes.LPCWSTR, wintypes.LPCWSTR,
        ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(ctypes.c_void_p),
    ]
    userenv.CreateAppContainerProfile.restype = ctypes.c_long
    userenv.DeriveAppContainerSidFromAppContainerName.argtypes = [
        wintypes.LPCWSTR, ctypes.POINTER(ctypes.c_void_p),
    ]
    userenv.DeriveAppContainerSidFromAppContainerName.restype = ctypes.c_long
    advapi32.ConvertSidToStringSidW.argtypes = [ctypes.c_void_p, ctypes.POINTER(wintypes.LPWSTR)]
    advapi32.ConvertSidToStringSidW.restype = wintypes.BOOL
    advapi32.FreeSid.argtypes = [ctypes.c_void_p]
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]

    sid_ptr = ctypes.c_void_p()
    hr = userenv.CreateAppContainerProfile(
        APP_CONTAINER_NAME,
        "Local Image Workbench",
        "Isolated local inference engine",
        None,
        0,
        ctypes.byref(sid_ptr),
    )
    if (hr & 0xFFFFFFFF) == 0x800700B7:  # ERROR_ALREADY_EXISTS
        hr = userenv.DeriveAppContainerSidFromAppContainerName(APP_CONTAINER_NAME, ctypes.byref(sid_ptr))
    if hr != 0 or not sid_ptr.value:
        raise OSError(f"CreateAppContainerProfile fallita (HRESULT=0x{hr & 0xFFFFFFFF:08X})")

    str_ptr = wintypes.LPWSTR()
    if not advapi32.ConvertSidToStringSidW(sid_ptr, ctypes.byref(str_ptr)):
        err = ctypes.get_last_error()
        advapi32.FreeSid(sid_ptr)
        raise OSError(err, "ConvertSidToStringSidW fallita")
    try:
        sid_str = str(str_ptr.value)
    finally:
        kernel32.LocalFree(str_ptr)
    return int(sid_ptr.value), sid_str


def launch_appcontainer(args: list[str], cwd: Path, stdout) -> LaunchResult:
    """Avvia sd-server dentro un AppContainer Windows senza capability 'internetClient'."""
    if platform.system() != "Windows":
        raise RuntimeError("AppContainer disponibile solo su Windows")

    import msvcrt

    kernel32 = ctypes.WinDLL("kernel32", use_last_error=True)
    advapi32 = ctypes.WinDLL("advapi32", use_last_error=True)

    advapi32.FreeSid.argtypes = [ctypes.c_void_p]
    advapi32.ConvertStringSidToSidW.argtypes = [wintypes.LPCWSTR, ctypes.POINTER(ctypes.c_void_p)]
    advapi32.ConvertStringSidToSidW.restype = wintypes.BOOL
    kernel32.LocalFree.argtypes = [ctypes.c_void_p]

    sid_val, sid_str = _ensure_appcontainer_sid()
    admin = is_admin()
    if not admin:
        advapi32.FreeSid(ctypes.c_void_p(sid_val))
        raise RuntimeError("Richiede avvio come Amministratore per abilitare AppContainer + loopback locale")

    priv_sid_ptr = ctypes.c_void_p()
    helper_proc = None

    try:
        # Attraversamento non ereditario su ROOT e runtime/; lettura ricorsiva solo su pesi e runtime/sdcpp.
        _grant_traverse(sid_str, ROOT)
        _grant_traverse(sid_str, ROOT / "runtime")
        for ro_dir in (
            MODELS,
            RUNTIME,
            ROOT / "runtime" / "logs",
            ROOT / "UNET",
            ROOT / "VAE",
            ROOT / "Text-encoder",
            ROOT / "TAE",
            ROOT / "LoRA",
        ):
            if ro_dir.exists():
                _grant_read(sid_str, ro_dir)

        checknet = shutil.which("CheckNetIsolation.exe") or r"C:\Windows\System32\CheckNetIsolation.exe"
        if not os.path.isfile(checknet):
            raise RuntimeError("CheckNetIsolation.exe non trovato")

        if admin:
            subprocess.run(
                [checknet, "LoopbackExempt", "-a", f"-p={sid_str}"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=5,
                check=False,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            helper_proc = subprocess.Popen(
                [checknet, "LoopbackExempt", "-is", f"-p={sid_str}"],
                stdin=subprocess.PIPE,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            time.sleep(0.3)

        if not advapi32.ConvertStringSidToSidW(PRIVATE_NET_CAP_SID, ctypes.byref(priv_sid_ptr)):
            raise OSError(ctypes.get_last_error(), "ConvertStringSidToSidW fallita")

        PROC_THREAD_ATTRIBUTE_SECURITY_CAPABILITIES = 0x00020009
        EXTENDED_STARTUPINFO_PRESENT = 0x00080000
        STARTF_USESTDHANDLES = 0x00000100
        CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0x08000000)

        class SID_AND_ATTRIBUTES(ctypes.Structure):
            _fields_ = [("Sid", ctypes.c_void_p), ("Attributes", wintypes.DWORD)]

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

        osf = msvcrt.get_osfhandle(stdout.fileno())
        kernel32.SetHandleInformation.argtypes = [wintypes.HANDLE, wintypes.DWORD, wintypes.DWORD]
        kernel32.SetHandleInformation.restype = wintypes.BOOL
        kernel32.SetHandleInformation(wintypes.HANDLE(osf), 1, 1)  # HANDLE_FLAG_INHERIT
        kernel32.GetStdHandle.argtypes = [wintypes.DWORD]
        kernel32.GetStdHandle.restype = wintypes.HANDLE

        si = STARTUPINFOEX()
        si.StartupInfo.cb = ctypes.sizeof(STARTUPINFOEX)
        si.StartupInfo.dwFlags = STARTF_USESTDHANDLES
        si.StartupInfo.hStdInput = kernel32.GetStdHandle(wintypes.DWORD(-10))
        si.StartupInfo.hStdOutput = wintypes.HANDLE(osf)
        si.StartupInfo.hStdError = wintypes.HANDLE(osf)

        size = ctypes.c_size_t(0)
        kernel32.InitializeProcThreadAttributeList.argtypes = [
            ctypes.c_void_p, wintypes.DWORD, wintypes.DWORD, ctypes.POINTER(ctypes.c_size_t),
        ]
        kernel32.InitializeProcThreadAttributeList.restype = wintypes.BOOL
        kernel32.InitializeProcThreadAttributeList(None, 1, 0, ctypes.byref(size))
        attr = ctypes.create_string_buffer(size.value)
        if not kernel32.InitializeProcThreadAttributeList(attr, 1, 0, ctypes.byref(size)):
            raise OSError(ctypes.get_last_error(), "InitializeProcThreadAttributeList fallita")

        kernel32.DeleteProcThreadAttributeList.argtypes = [ctypes.c_void_p]
        try:
            cap_attr = SID_AND_ATTRIBUTES(Sid=priv_sid_ptr.value, Attributes=0x00000004)  # SE_GROUP_ENABLED
            cap = SECURITY_CAPABILITIES()
            cap.AppContainerSid = sid_val
            cap.Capabilities = ctypes.addressof(cap_attr)
            cap.CapabilityCount = 1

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
                args[0], cmd, None, None, True,
                EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW,
                None, str(RUNTIME), ctypes.byref(si), ctypes.byref(pi),
            )
            if not ok:
                err = ctypes.get_last_error()
                raise OSError(err, "CreateProcessW (AppContainer) fallita; verificare ACL su models/ e runtime/")
        finally:
            kernel32.DeleteProcThreadAttributeList(attr)

        kernel32.CloseHandle.argtypes = [wintypes.HANDLE]
        kernel32.CloseHandle.restype = wintypes.BOOL
        kernel32.CloseHandle(pi.hThread)

        class ProcWrapper:
            def __init__(self, pid: int, handle: int, helper):
                self.pid = pid
                self._handle = handle
                self._helper = helper
                self.helper_proc = helper
                self._closed = False

            def poll(self):
                if self._closed:
                    return 0
                code = wintypes.DWORD()
                kernel32.GetExitCodeProcess.argtypes = [wintypes.HANDLE, ctypes.POINTER(wintypes.DWORD)]
                kernel32.GetExitCodeProcess.restype = wintypes.BOOL
                if not kernel32.GetExitCodeProcess(self._handle, ctypes.byref(code)):
                    return 0
                return None if code.value == 259 else code.value

            def terminate(self):
                if not self._closed:
                    kernel32.TerminateProcess.argtypes = [wintypes.HANDLE, wintypes.UINT]
                    kernel32.TerminateProcess.restype = wintypes.BOOL
                    kernel32.TerminateProcess(self._handle, 1)
                if self._helper is not None:
                    try:
                        if self._helper.poll() is None:
                            self._helper.terminate()
                    except Exception:
                        pass

            def kill(self):
                self.terminate()

            def wait(self, timeout=None):
                if not self._closed:
                    kernel32.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
                    kernel32.WaitForSingleObject.restype = wintypes.DWORD
                    ms = 0xFFFFFFFF if timeout is None else max(0, int(timeout * 1000))
                    kernel32.WaitForSingleObject(self._handle, ms)
                    kernel32.CloseHandle(self._handle)
                    self._closed = True
                if self._helper is not None:
                    try:
                        self._helper.wait(timeout=1.0)
                    except Exception:
                        try:
                            self._helper.kill()
                        except Exception:
                            pass
                return self.poll() or 0

        wrapper = ProcWrapper(pi.dwProcessId, int(pi.hProcess), helper_proc)
        helper_proc = None  # owned by wrapper
        return LaunchResult(
            wrapper,
            "appcontainer",
            "Core isolato in Windows AppContainer (Internet bloccato, loopback locale consentito, GPU Vulkan attiva).",
        )
    except Exception:
        if helper_proc is not None:
            try:
                helper_proc.terminate()
                helper_proc.wait(timeout=1.0)
            except Exception:
                pass
        raise
    finally:
        if priv_sid_ptr.value:
            kernel32.LocalFree(priv_sid_ptr)
        advapi32.FreeSid(ctypes.c_void_p(sid_val))


def container_command(args: list[str]) -> list[str]:
    """Comando Podman/Docker per container effimero con GPU passthrough e rete disabilitata."""
    tool = shutil.which("podman") or shutil.which("docker")
    if not tool:
        raise RuntimeError("Podman o Docker non installato per l'isolamento in container")
    inner = [
        "/opt/sdcpp/sd-server",
        "--listen-ip", "0.0.0.0", "--listen-port", str(SDCPP_PORT),
    ]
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
    """AppContainer richiede processo elevato / SeImpersonatePrivilege."""
    if platform.system() != "Windows":
        return False
    k = ctypes.WinDLL("kernel32", use_last_error=True)
    adv = ctypes.WinDLL("advapi32", use_last_error=True)

    k.GetCurrentProcess.restype = wintypes.HANDLE
    k.CloseHandle.argtypes = [wintypes.HANDLE]
    k.CloseHandle.restype = wintypes.BOOL
    adv.OpenProcessToken.argtypes = [wintypes.HANDLE, wintypes.DWORD, ctypes.POINTER(wintypes.HANDLE)]
    adv.OpenProcessToken.restype = wintypes.BOOL
    adv.GetTokenInformation.argtypes = [
        wintypes.HANDLE, ctypes.c_int, ctypes.c_void_p, wintypes.DWORD, ctypes.POINTER(wintypes.DWORD),
    ]
    adv.GetTokenInformation.restype = wintypes.BOOL

    tok = wintypes.HANDLE()
    if not adv.OpenProcessToken(k.GetCurrentProcess(), 0x0008, ctypes.byref(tok)):  # TOKEN_QUERY
        return False
    try:
        size = wintypes.DWORD(0)
        adv.GetTokenInformation(tok, 3, None, 0, ctypes.byref(size))  # TokenPrivileges = 3
        if not size.value:
            return False
        buf = ctypes.create_string_buffer(size.value)
        if not adv.GetTokenInformation(tok, 3, buf, size.value, ctypes.byref(size)):
            return False

        class LUID(ctypes.Structure):
            _fields_ = [("LowPart", wintypes.DWORD), ("HighPart", wintypes.LONG)]

        adv.LookupPrivilegeValueW.argtypes = [wintypes.LPCWSTR, wintypes.LPCWSTR, ctypes.POINTER(LUID)]
        adv.LookupPrivilegeValueW.restype = wintypes.BOOL
        luid = LUID()
        if not adv.LookupPrivilegeValueW(None, "SeImpersonatePrivilege", ctypes.byref(luid)):
            return False
        target = (luid.LowPart, luid.HighPart & 0xFFFFFFFF)
        count = struct.unpack_from("<I", buf, 0)[0]
        for i in range(count):
            p_low, p_high, attrs = struct.unpack_from("<III", buf, 4 + i * 12)
            if (p_low, p_high) == target:
                return bool(attrs & 2)  # SE_PRIVILEGE_ENABLED
        return False
    finally:
        k.CloseHandle(tok)


def check_firewall_isolation(exe_path: Path | None = None) -> tuple[bool, str]:
    """Verifica se Windows Firewall (WFP) blocca Internet/LAN in ingresso e uscita per sd-server.exe."""
    if platform.system() != "Windows":
        return False, "Windows Firewall disponibile solo su Windows"

    exe = str((exe_path or (RUNTIME / "sd-server.exe")).resolve()).lower()
    ps_cmd = (
        "$p = Get-NetFirewallProfile | ForEach-Object { @{Name=$_.Name; Enabled=[string]$_.Enabled} }; "
        f"$r = Get-NetFirewallRule -Name '{FW_RULE_OUT}','{FW_RULE_IN}' -ErrorAction SilentlyContinue | "
        "ForEach-Object { @{Name=$_.Name; Enabled=[string]$_.Enabled; Direction=[string]$_.Direction; "
        "Action=[string]$_.Action; Program=($_ | Get-NetFirewallApplicationFilter).Program} }; "
        "@{profiles=@($p); rules=@($r)} | ConvertTo-Json -Depth 4 -Compress"
    )
    try:
        res = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps_cmd],
            capture_output=True,
            text=True,
            timeout=8,
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        raw = (res.stdout or "").strip()
        if not raw:
            return False, "Impossibile interrogare Windows Firewall."
        data = json.loads(raw)
    except Exception as e:
        return False, f"Errore controllo Windows Firewall ({e})."

    profiles = {str(p.get("Name", "")).lower(): str(p.get("Enabled", "")).lower() for p in data.get("profiles", [])}
    if profiles.get("private") not in ("true", "1") or profiles.get("public") not in ("true", "1"):
        return False, "Windows Firewall non attivo sui profili Private/Public."

    rules = {str(r.get("Name", "")): r for r in data.get("rules", []) if isinstance(r, dict)}
    r_out = rules.get(FW_RULE_OUT)
    r_in = rules.get(FW_RULE_IN)
    if not r_out or not r_in:
        return False, "Regole Windows Firewall (WFP) per sd-server.exe non ancora attive."

    def _valid(rule: dict, direction: str) -> bool:
        return (
            str(rule.get("Enabled", "")).lower() == "true"
            and str(rule.get("Direction", "")).lower() == direction
            and str(rule.get("Action", "")).lower() == "block"
            and str(rule.get("Program", "")).lower() == exe
        )

    if _valid(r_out, "outbound") and _valid(r_in, "inbound"):
        return (
            True,
            "Windows Firewall (WFP): sd-server.exe bloccato su Internet e LAN (in/out), "
            "solo loopback 127.0.0.1 + GPU Vulkan attivi.",
        )
    return False, "Regole Windows Firewall (WFP) per sd-server.exe non ancora attive."


def ensure_firewall_isolation(exe_path: Path | None = None) -> tuple[bool, str]:
    """Verifica o installa (se Amministratore) le regole Windows Firewall per sd-server.exe."""
    ok, note = check_firewall_isolation(exe_path)
    if ok:
        return True, note
    if not is_admin():
        return (
            False,
            "Regole Windows Firewall (WFP) non ancora installate: avvia una sola volta run.bat come Amministratore "
            "per installarle (resteranno attive anche negli avvii normali).",
        )

    exe = str((exe_path or (RUNTIME / "sd-server.exe")).resolve())
    env = dict(os.environ)
    env["LIW_FW_EXE"] = exe
    ps_cmd = (
        f"Remove-NetFirewallRule -Name '{FW_RULE_OUT}','{FW_RULE_IN}' -ErrorAction SilentlyContinue; "
        f"New-NetFirewallRule -Name '{FW_RULE_OUT}' -DisplayName 'Local Image Workbench: Block sd-server Outbound' "
        "-Direction Outbound -Program $env:LIW_FW_EXE -Action Block -Profile Any -Enabled True | Out-Null; "
        f"New-NetFirewallRule -Name '{FW_RULE_IN}' -DisplayName 'Local Image Workbench: Block sd-server Inbound' "
        "-Direction Inbound -Program $env:LIW_FW_EXE -Action Block -Profile Any -Enabled True | Out-Null"
    )
    try:
        res = subprocess.run(
            ["powershell", "-NoProfile", "-Command", ps_cmd],
            env=env,
            capture_output=True,
            text=True,
            timeout=10,
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if res.returncode != 0:
            err = (res.stderr or res.stdout or "").strip()[:200]
            return False, f"Installazione regole Firewall fallita ({err})."
    except Exception as e:
        return False, f"Installazione regole Firewall fallita ({e})."
    return check_firewall_isolation(exe_path)


def describe(mode: str) -> dict:
    is_win = platform.system() == "Windows"
    elevated = is_win and (is_admin() or has_impersonate_privilege())
    fw_active = check_firewall_isolation()[0] if is_win else False
    if mode == "off":
        avail = True
        elev_req = False
    elif mode in ("auto", "firewall"):
        avail = fw_active or elevated
        elev_req = is_win and not fw_active and not elevated
    elif mode == "appcontainer":
        avail = elevated
        elev_req = is_win and not elevated
    elif mode == "container":
        avail = bool(shutil.which("podman") or shutil.which("docker"))
        elev_req = False
    else:
        avail = False
        elev_req = False
    return {
        "mode": mode,
        "available": avail,
        "elevation_required": elev_req,
        "airgap": os.environ.get("QWEN21_AIRGAP", "0") == "1",
    }
