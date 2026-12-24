"""
NEXORA AI - Windows System Power Control & Wake-on-LAN Helper
Supports:
  - Sleep (Suspend S3 / Modern Standby)
  - Safe Shutdown (with grace countdown) & Restart
  - Cancel Shutdown (shutdown /a)
  - Wake Screen & Keep Awake
  - Wake-on-LAN (Magic Packet UDP port 9) to turn on a PC over LAN/Wi-Fi
  - Scheduled Wake Timer from Sleep (Windows Waitable Timer with fResume=True)
"""

import ctypes
import re
import socket
import subprocess
import sys
import threading
import time
import uuid


def is_windows() -> bool:
    return sys.platform == "win32"


def get_local_network_info() -> dict:
    """Return local PC hostname, LAN IP, and primary MAC address for Wake-on-LAN."""
    hostname = socket.gethostname()
    lan_ip = "127.0.0.1"
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        lan_ip = s.getsockname()[0]
        s.close()
    except Exception:
        pass

    node = uuid.getnode()
    mac = ":".join(f"{(node >> ele) & 0xFF:02X}" for ele in range(40, -1, -8))
    return {
        "hostname": hostname,
        "lan_ip": lan_ip,
        "mac_address": mac,
        "is_windows": is_windows(),
    }


def _do_sleep_now():
    if not is_windows():
        return
    try:
        # SetSuspendState(bHibernate=False -> Sleep, bForceCritical=False, bDisableWakeEvent=False)
        ok = ctypes.windll.powrprof.SetSuspendState(False, False, False)
        if not ok:
            subprocess.Popen(
                ["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"],
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
    except Exception:
        try:
            subprocess.Popen(
                ["rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"],
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
        except Exception:
            pass


def sleep_pc(delay_sec: float = 0.8) -> dict:
    """Put Windows PC cleanly into Sleep mode after a short delay so voice/HTTP finishes."""
    if not is_windows():
        return {"success": False, "error": "Chế độ Sleep chỉ hỗ trợ trên máy tính Windows cục bộ."}

    def _delayed():
        if delay_sec > 0:
            time.sleep(delay_sec)
        _do_sleep_now()

    threading.Thread(target=_delayed, daemon=True).start()
    return {"success": True, "action": "sleep", "message": "Đang đưa máy tính vào chế độ ngủ (Sleep)..."}


def shutdown_pc(delay_sec: int = 15) -> dict:
    """Schedule a safe Windows shutdown with countdown so user can still say 'hủy tắt máy'."""
    if not is_windows():
        return {"success": False, "error": "Chức năng tắt máy chỉ hỗ trợ trên máy tính Windows cục bộ."}
    secs = max(3, min(3600, int(delay_sec)))
    try:
        subprocess.run(
            ["shutdown", "/s", "/t", str(secs), "/c", f"NEXORA Seri se tat may sau {secs} giay. Noi 'Huy tat may' de dung lai."],
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return {"success": True, "action": "shutdown", "delay_sec": secs}
    except Exception as e:
        return {"success": False, "error": str(e)}


def restart_pc(delay_sec: int = 15) -> dict:
    """Schedule a safe Windows restart with countdown."""
    if not is_windows():
        return {"success": False, "error": "Chức năng khởi động lại chỉ hỗ trợ trên máy tính Windows cục bộ."}
    secs = max(3, min(3600, int(delay_sec)))
    try:
        subprocess.run(
            ["shutdown", "/r", "/t", str(secs), "/c", f"NEXORA Seri se khoi dong lai sau {secs} giay."],
            check=False,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return {"success": True, "action": "restart", "delay_sec": secs}
    except Exception as e:
        return {"success": False, "error": str(e)}


def cancel_shutdown() -> dict:
    """Abort any pending Windows shutdown or restart."""
    if not is_windows():
        return {"success": False, "error": "Chỉ hỗ trợ trên Windows cục bộ."}
    try:
        r = subprocess.run(
            ["shutdown", "/a"],
            check=False,
            capture_output=True,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        return {"success": True, "action": "cancel_shutdown", "aborted": r.returncode == 0}
    except Exception as e:
        return {"success": False, "error": str(e)}


def wake_screen() -> dict:
    """Wake up Windows display immediately and reset idle sleep timers."""
    if not is_windows():
        return {"success": False, "error": "Chỉ hỗ trợ trên Windows cục bộ."}
    try:
        ES_SYSTEM_REQUIRED = 0x00000001
        ES_DISPLAY_REQUIRED = 0x00000002
        ctypes.windll.kernel32.SetThreadExecutionState(ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED)
        # Wake monitor on (-1 = Monitor On)
        HWND_BROADCAST = 0xFFFF
        WM_SYSCOMMAND = 0x0112
        SC_MONITORPOWER = 0xF170
        ctypes.windll.user32.PostMessageW(HWND_BROADCAST, WM_SYSCOMMAND, SC_MONITORPOWER, -1)
        # Gentle zero-delta input pulse to bring screen out of standby
        MOUSEEVENTF_MOVE = 0x0001
        ctypes.windll.user32.mouse_event(MOUSEEVENTF_MOVE, 0, 0, 0, 0)
        return {"success": True, "action": "wake_screen"}
    except Exception as e:
        return {"success": False, "error": str(e)}


def send_wol_magic_packet(mac_address: str, broadcast_ip: str = "255.255.255.255", port: int = 9) -> dict:
    """Send a standard 102-byte Wake-on-LAN Magic Packet to power on a PC over LAN/Wi-Fi."""
    cleaned = re.sub(r"[^0-9A-Fa-f]", "", (mac_address or "").strip())
    if len(cleaned) != 12:
        return {"success": False, "error": "Địa chỉ MAC không hợp lệ (cần đủ 12 ký tự hex, VD: AA:BB:CC:DD:EE:FF)."}
    try:
        mac_bytes = bytes.fromhex(cleaned)
        magic_packet = b"\xff" * 6 + mac_bytes * 16
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.sendto(magic_packet, (broadcast_ip or "255.255.255.255", int(port)))
        pretty_mac = ":".join(cleaned[i:i+2].upper() for i in range(0, 12, 2))
        return {"success": True, "action": "wol", "mac_address": pretty_mac}
    except Exception as e:
        return {"success": False, "error": f"Không gửi được gói Wake-on-LAN: {e}"}


def schedule_wake_timer(delay_seconds: int) -> dict:
    """Create a Windows hardware wake timer (fResume=True) to auto-wake PC from Sleep after delay_seconds."""
    if not is_windows():
        return {"success": False, "error": "Hẹn giờ tự bật máy từ Sleep chỉ hỗ trợ trên Windows."}
    secs = max(5, min(86400, int(delay_seconds)))

    def _wait_and_wake():
        try:
            k32 = ctypes.windll.kernel32
            h_timer = k32.CreateWaitableTimerW(None, True, None)
            if not h_timer:
                time.sleep(secs)
                wake_screen()
                return
            # Relative time in negative 100-nanosecond intervals
            due_time = ctypes.c_longlong(-secs * 10_000_000)
            k32.SetWaitableTimer(h_timer, ctypes.byref(due_time), 0, None, None, True)
            k32.WaitForSingleObject(h_timer, (secs + 15) * 1000)
            k32.CloseHandle(h_timer)
            wake_screen()
        except Exception:
            pass

    threading.Thread(target=_wait_and_wake, daemon=True).start()
    return {"success": True, "action": "wake_timer", "delay_seconds": secs}
