"""
NEXORA AI - Windows Always-On Background Mipu Voice Daemon
Chạy ngầm 24/7 trên Windows ngay cả khi ĐÃ TẮT TRÌNH DUYỆT WEB.
Chỉ cần nói "Hey Mipu" hoặc "Mipu" -> trả lời ngay bằng giọng nữ đáng yêu:
"Dạ, chủ nhân có yêu cầu gì ạ?" và thực thi yêu cầu (Google Live + Gemini + Điều khiển Windows).
"""

import ctypes
import hashlib
import io
import os
import queue
import re
import socket
import sys
import tempfile
import threading
import time
import urllib.parse
import wave
import webbrowser
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta
from pathlib import Path

if hasattr(sys.stdout, "reconfigure"):
    try:
        sys.stdout.reconfigure(encoding="utf-8")
    except Exception:
        pass

BASE_DIR = Path(__file__).resolve().parent
os.chdir(BASE_DIR)

import numpy as np
import requests
import sounddevice as sd
import speech_recognition as sr

from config import Config
from ai_service import get_ai_provider
from web_search_service import WebSearchService
from routes.siri_routes import _synthesize_google_female_tts, _SIRI_SESSION, WMO_WEATHER_VI, CITY_ALIASES, fetch_youtube_videos
from system_power import (
    sleep_pc, shutdown_pc, restart_pc, cancel_shutdown,
    wake_screen, send_wol_magic_packet, schedule_wake_timer, get_local_network_info
)

LOG_FILE = BASE_DIR / "siri_daemon.log"
# Persist voice cache inside project folder so it survives Windows reboots & works immediately at startup
CACHE_DIR = BASE_DIR / ".mipu_cache"
CACHE_DIR.mkdir(parents=True, exist_ok=True)
CLOUD_NEXORA_URL = "https://nexora-ai-sprb.onrender.com"


def get_nexora_web_url(path: str = "") -> str:
    """Use local Flask server if running; otherwise seamlessly open Cloud NEXORA AI (works even when local server is OFF!)."""
    try:
        with socket.create_connection(("127.0.0.1", 5000), timeout=0.15):
            return f"http://localhost:5000{path}"
    except Exception:
        return f"{CLOUD_NEXORA_URL}{path}"
GREETING_TEXT = "Dạ, chủ nhân có yêu cầu gì ạ?"
CREATOR_REPLY = "Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006."
CREATOR_QUERY_RE = re.compile(
    r"(?:(?:người\s+(?:đã\s+)?tạo|ai\s+(?:là\s+người\s+)?(?:đã\s+)?(?:tạo|làm|viết|lập\s+trình|phát\s+triển|sinh|sáng\s+tạo)|cha\s+đẻ|cha\s+của|bố\s+của|tác\s+giả).*(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot|ai\s+này)|"
    r"(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot).*(?:do\s+ai\s+tạo|được\s+ai\s+tạo|ai\s+tạo\s+ra|người\s+tạo\s+ra.*là\s+ai|cha\s+đẻ.*là\s+ai)|"
    r"who\s+(?:created|made|built|invented|developed)\s+(?:you|mipu|nexora)|who\s+is\s+your\s+(?:creator|father|maker|author))",
    re.I,
)
GREETING_MP3 = CACHE_DIR / "greeting_da_chu_nhan.mp3"

SAMPLE_RATE = 16000
BLOCK_DURATION = 0.1  # 100ms chunks
BLOCK_SIZE = int(SAMPLE_RATE * BLOCK_DURATION)

_MIPU_TOKEN = (
    r"(?:mipu|mipoo|mi[\s-]*pu|m[iíìỉĩị][\s-]*p[uúùủũụ]|mipo|mi[\s-]*po|miphu|mi[\s-]*phu|"
    r"meepo|meepoo|meebo|meep|mibo|mi[\s-]*bo|máy[\s-]*bo|mibu|mi[\s-]*bu|m[iíì][\s-]*b[uúùư]|"
    r"midu|mi[\s-]*du|m[iíì][\s-]*d[uúù]|miku|mi[\s-]*ku|mitu|mi[\s-]*tu|minu|mi[\s-]*nu|misu|mi[\s-]*su|mivu|mi[\s-]*vu|"
    r"miu|mi[\s-]*u|mimi|mi[\s-]*mi|baby[\s-]*boo|mini[\s-]*world|mivo|mi[\s-]*v[oô]|mi[\s-]*buồn|"
    r"bipu|bi[\s-]*pu|bipo|bi[\s-]*po|bibu|bi[\s-]*bu|bibo|bi[\s-]*bo|b[iíìị][\s-]*b[oôuú]|bibô|bidu|bi[\s-]*du|"
    r"vipu|vi[\s-]*pu|vibu|vi[\s-]*bu|mepu|me[\s-]*pu|my[\s-]*pu|m[yỹý][\s-]*p[uú]|mi[\s-]*phú|mỹ[\s-]*phú)"
)
_WAKE_PREFIX = r"(?:hey|hi|hay|hây|hãy|hạnh|hai|ảnh|ê|ơi|này|chào)"

WAKE_PATTERNS = [
    re.compile(rf"(?:^|[\s,.;!?]){_WAKE_PREFIX}\s*(?:{_MIPU_TOKEN}|vivo|vi\s*vo|nexora|net\s*sora|nec\s*sora)(?:[\s,.:;!?]+|$)", re.I),
    re.compile(rf"(?:^|[\s,.;!?])(?:{_MIPU_TOKEN}|vivo|vi\s*vo|nexora)\s*(?:ơi|à|nhé|nha)(?:[\s,.:;!?]+|$)", re.I),
    re.compile(rf"(?:^|[\s,.;!?]){_MIPU_TOKEN}(?:[\s,.:;!?]+|$)", re.I),
    re.compile(r"^\s*(?:vivo|vi\s*vo)\s*[,.:;!?]*\s*$", re.I),
]

STANDALONE_WAKE = re.compile(
    rf"^\s*(?:{_WAKE_PREFIX}\s*)?(?:{_MIPU_TOKEN}|vivo|vi\s*vo|nexora|net\s*sora|nec\s*sora)(?:\s*(?:ơi|à|nhé|nha))?\s*[,.:;!?]*\s*$",
    re.I,
)


def log(msg: str):
    ts = datetime.now().strftime("%H:%M:%S")
    line = f"[{ts}] {msg}"
    try:
        print(line, flush=True)
    except Exception:
        pass
    try:
        if LOG_FILE.exists() and LOG_FILE.stat().st_size > 400_000:
            tail = LOG_FILE.read_text(encoding="utf-8", errors="ignore").splitlines()[-150:]
            LOG_FILE.write_text("\n".join(tail) + "\n", encoding="utf-8")
        with open(LOG_FILE, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except Exception:
        pass


def ensure_single_instance():
    """Prevent duplicate background daemons on Windows using a named Mutex."""
    try:
        mutex = ctypes.windll.kernel32.CreateMutexW(None, False, "Global\\NEXORA_SIRI_DAEMON_MUTEX")
        ERROR_ALREADY_EXISTS = 183
        if ctypes.windll.kernel32.GetLastError() == ERROR_ALREADY_EXISTS:
            log("NEXORA Mipu Daemon đã đang chạy ngầm sẵn rồi.")
            sys.exit(0)
        return mutex
    except Exception:
        return None


def play_chime(freq1=587, freq2=880):
    try:
        import winsound
        winsound.Beep(freq1, 90)
        winsound.Beep(freq2, 110)
    except Exception:
        pass


def _mci(cmd: str) -> str:
    buf = ctypes.create_unicode_buffer(256)
    ctypes.windll.winmm.mciSendStringW(cmd, buf, 255, 0)
    return buf.value


def play_mp3_file(mp3_path: Path, cute_speed: int = 1090):
    """Play MP3 natively on Windows via winmm MCI with subtle cute female brightness."""
    alias = f"nexora_{int(time.time() * 1000) % 100000}"
    path_str = str(mp3_path.resolve())
    try:
        _mci(f'open "{path_str}" type mpegvideo alias {alias}')
        # Subtle +9% cute female voice speed/brightness (1000 = normal)
        if cute_speed and cute_speed != 1000:
            _mci(f"set {alias} speed {cute_speed}")
        _mci(f"play {alias} wait")
    finally:
        _mci(f"close {alias}")


def clean_text_for_speech(text: str) -> str:
    if not text:
        return ""
    text = re.sub(r"```[\s\S]*?```", ". Em đã chuẩn bị xong đoạn mã rồi ạ. ", text)
    text = re.sub(r"`([^`]+)`", r"\1", text)
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"[#*_~>|]", " ", text)
    text = re.sub(r"https?://\S+", "", text)
    text = re.sub(r"\s+", " ", text).strip()
    return text


def _cached_mp3_path(text: str) -> Path:
    digest = hashlib.md5(text.encode("utf-8")).hexdigest()[:16]
    return CACHE_DIR / f"tts_{digest}.mp3"


_TTS_EXECUTOR = ThreadPoolExecutor(max_workers=2)


def _split_spoken_sentences(text: str, max_len: int = 165):
    parts = [s.strip() for s in re.split(r"(?<=[.!?;,\n])\s+", text) if s.strip()]
    chunks = []
    buf = ""
    for s in parts:
        if len(buf) + len(s) + 1 <= max_len:
            buf = f"{buf} {s}".strip()
        else:
            if buf:
                chunks.append(buf)
            buf = s[:max_len]
    if buf:
        chunks.append(buf)
    return chunks or [text[:max_len]]


def _fetch_tts_to_file(sentence: str) -> tuple[Path | None, bool]:
    """Synthesize or retrieve cached MP3 path. Returns (path, is_temp)."""
    clean = clean_text_for_speech(sentence)
    if not clean:
        return None, False
    if len(clean) <= 140:
        cached_path = _cached_mp3_path(clean)
        if cached_path.exists() and cached_path.stat().st_size > 1000:
            return cached_path, False
        audio_bytes = _synthesize_google_female_tts(clean, tl="vi")
        if not audio_bytes:
            return None, False
        cached_path.write_bytes(audio_bytes)
        return cached_path, False
    audio_bytes = _synthesize_google_female_tts(clean[:260], tl="vi")
    if not audio_bytes:
        return None, False
    tmp_mp3 = CACHE_DIR / f"stream_{int(time.time() * 1000)}_{threading.get_ident()}.mp3"
    tmp_mp3.write_bytes(audio_bytes)
    return tmp_mp3, True


class StreamingVoiceSpeaker:
    """Real-time pipelined TTS speaker: starts speaking Sentence #1 while Gemini & TTS prepare Sentence #2!"""

    def __init__(self):
        self._q: "queue.Queue" = queue.Queue()
        self._worker = threading.Thread(target=self._play_loop, daemon=True)
        self._worker.start()

    def enqueue(self, sentence: str):
        clean = clean_text_for_speech(sentence)
        if not clean:
            return
        # Kick off TTS download immediately in parallel background pool!
        fut = _TTS_EXECUTOR.submit(_fetch_tts_to_file, clean)
        self._q.put(fut)

    def _play_loop(self):
        while True:
            item = self._q.get()
            if item is None:
                self._q.task_done()
                break
            try:
                mp3_path, is_temp = item.result(timeout=10.0)
                if mp3_path and mp3_path.exists():
                    try:
                        play_mp3_file(mp3_path, cute_speed=1090)
                    finally:
                        if is_temp:
                            try:
                                mp3_path.unlink(missing_ok=True)
                            except Exception:
                                pass
            except Exception as e:
                log(f"Stream TTS warning: {e}")
            finally:
                self._q.task_done()

    def finish(self):
        self._q.put(None)
        self._worker.join(timeout=45.0)


def speak_female(text: str, use_cached_greeting: bool = False):
    """Speak text aloud with pipelined sentence pre-fetching for zero pauses between sentences."""
    clean = clean_text_for_speech(text)
    if not clean:
        return

    if use_cached_greeting and GREETING_MP3.exists() and GREETING_MP3.stat().st_size > 1000:
        play_mp3_file(GREETING_MP3, cute_speed=1090)
        return

    try:
        sentences = _split_spoken_sentences(clean[:650], max_len=165)
        if len(sentences) == 1:
            mp3_path, is_temp = _fetch_tts_to_file(sentences[0])
            if mp3_path and mp3_path.exists():
                try:
                    play_mp3_file(mp3_path, cute_speed=1090)
                finally:
                    if is_temp:
                        try:
                            mp3_path.unlink(missing_ok=True)
                        except Exception:
                            pass
            return

        # Multi-sentence reply: prefetch sentence N+1 while sentence N plays -> silky smooth!
        speaker = StreamingVoiceSpeaker()
        for s in sentences:
            speaker.enqueue(s)
        speaker.finish()
    except Exception as e:
        log(f"TTS playback warning: {e}")


def preload_greeting():
    if not (GREETING_MP3.exists() and GREETING_MP3.stat().st_size > 1000):
        try:
            data = _synthesize_google_female_tts(GREETING_TEXT, tl="vi")
            if data:
                GREETING_MP3.write_bytes(data)
                log(f"Đã tải sẵn giọng chào nữ ({len(data)} bytes).")
        except Exception as e:
            log(f"Chưa preload được câu chào: {e}")

    # Pre-warm common control confirmations in background thread (with boot-time network retry)
    def _prewarm_common():
        # Wait up to 45s on fresh Windows boot for Wi-Fi/Ethernet to come online
        for _ in range(15):
            try:
                socket.create_connection(("translate.google.com", 443), timeout=2).close()
                break
            except Exception:
                time.sleep(3)

        if not (GREETING_MP3.exists() and GREETING_MP3.stat().st_size > 1000):
            try:
                data = _synthesize_google_female_tts(GREETING_TEXT, tl="vi")
                if data:
                    GREETING_MP3.write_bytes(data)
            except Exception:
                pass

        common_phrases = [
            CREATOR_REPLY,
            "Dạ em đã tự động tắt và đóng video YouTube cho chủ nhân rồi ạ!",
            "Dạ em đã dừng phát video cho chủ nhân rồi ạ!",
            "Dạ em đã tăng âm lượng lên cho chủ nhân rồi ạ.",
            "Dạ em đã giảm âm lượng xuống cho chủ nhân rồi ạ.",
            "Dạ em đã tắt tiếng hệ thống ạ.",
            "Dạ em đã mở lại âm thanh cho chủ nhân rồi ạ.",
            "Dạ em sẽ đưa máy tính vào chế độ ngủ ngay bây giờ ạ. Chúc chủ nhân nghỉ ngơi vui vẻ!",
            "Dạ em sẽ tắt máy tính sau 15 giây nữa ạ. Nếu đổi ý chủ nhân chỉ cần nói Hủy tắt máy nhé!",
            "Dạ em đã hủy lệnh tắt máy ngay lập tức cho chủ nhân rồi ạ!",
            "Dạ em đã bật sáng và đánh thức máy tính cho chủ nhân rồi ạ!",
            "Dạ em đã mở TikTok cho chủ nhân lướt rồi ạ!",
            "Dạ em đã đóng TikTok cho chủ nhân rồi ạ!",
        ]
        for phrase in common_phrases:
            try:
                p = _cached_mp3_path(phrase)
                if not (p.exists() and p.stat().st_size > 1000):
                    data = _synthesize_google_female_tts(phrase, tl="vi")
                    if data:
                        p.write_bytes(data)
            except Exception:
                pass

    threading.Thread(target=_prewarm_common, daemon=True).start()


def extract_wake_word(text: str):
    if not text:
        return False, ""
    if STANDALONE_WAKE.match(text):
        return True, ""
    for pat in WAKE_PATTERNS:
        m = pat.search(text)
        if m:
            cmd = text[m.end():].lstrip(" ,.:;!?-").strip()
            return True, cmd
    return False, ""


def windows_volume_key(vk_code: int, steps: int = 4):
    KEYEVENTF_KEYUP = 0x0002
    for _ in range(steps):
        ctypes.windll.user32.keybd_event(vk_code, 0, 0, 0)
        ctypes.windll.user32.keybd_event(vk_code, 0, KEYEVENTF_KEYUP, 0)
        time.sleep(0.02)


def set_windows_volume_percent(percent: int):
    """Set Windows system volume to an approximate percentage (0-100) using native volume keys (2% per step)."""
    pct = max(0, min(100, int(percent)))
    KEYEVENTF_KEYUP = 0x0002
    # Reset cleanly to 0% (50 steps of -2%), then raise to target %
    for _ in range(52):
        ctypes.windll.user32.keybd_event(0xAE, 0, 0, 0)
        ctypes.windll.user32.keybd_event(0xAE, 0, KEYEVENTF_KEYUP, 0)
        time.sleep(0.004)
    up_steps = round(pct / 2)
    for _ in range(up_steps):
        ctypes.windll.user32.keybd_event(0xAF, 0, 0, 0)
        ctypes.windll.user32.keybd_event(0xAF, 0, KEYEVENTF_KEYUP, 0)
        time.sleep(0.006)


def send_windows_media_key(vk_code: int):
    """Send Windows media key (0xB3 Play/Pause, 0xB2 Stop, 0xB0 Next, 0xB1 Prev)."""
    KEYEVENTF_KEYUP = 0x0002
    ctypes.windll.user32.keybd_event(vk_code, 0, 0, 0)
    ctypes.windll.user32.keybd_event(vk_code, 0, KEYEVENTF_KEYUP, 0)


def close_youtube_tab_or_stop_media(site_keywords=("youtube", "tiktok")) -> str:
    """Close active YouTube/TikTok browser tab cleanly (Ctrl+W) if open, otherwise stop/pause system media."""
    user32 = ctypes.windll.user32
    matched_hwnds = []

    WNDENUMPROC = ctypes.WINFUNCTYPE(ctypes.c_bool, ctypes.c_void_p, ctypes.c_void_p)

    def _enum_cb(hwnd, _lparam):
        if user32.IsWindowVisible(hwnd):
            length = user32.GetWindowTextLengthW(hwnd)
            if length > 0:
                buf = ctypes.create_unicode_buffer(length + 1)
                user32.GetWindowTextW(hwnd, buf, length + 1)
                title = buf.value
                low = title.lower()
                # Strictly match ONLY a browser window currently displaying a matching media tab
                is_browser = any(b in low for b in ("chrome", "edge", "firefox", "brave", "opera", "cốc cốc", "coc coc"))
                if is_browser and any(kw in low for kw in site_keywords):
                    matched_hwnds.append((hwnd, title))
        return True

    try:
        user32.EnumWindows(WNDENUMPROC(_enum_cb), 0)
    except Exception as e:
        log(f"EnumWindows warning: {e}")

    if matched_hwnds:
        hwnd, title = matched_hwnds[0]
        try:
            SW_RESTORE = 9
            if user32.IsIconic(hwnd):
                user32.ShowWindow(hwnd, SW_RESTORE)
            # Allow foreground switch cleanly on Windows
            user32.keybd_event(0x12, 0, 0, 0)  # brief Alt tap releases foreground lock
            user32.keybd_event(0x12, 0, 0x0002, 0)
            user32.SetForegroundWindow(hwnd)
            time.sleep(0.12)
            # Send Ctrl+W to close ONLY the active YouTube tab
            VK_CONTROL = 0x11
            VK_W = 0x57
            KEYEVENTF_KEYUP = 0x0002
            user32.keybd_event(VK_CONTROL, 0, 0, 0)
            user32.keybd_event(VK_W, 0, 0, 0)
            time.sleep(0.03)
            user32.keybd_event(VK_W, 0, KEYEVENTF_KEYUP, 0)
            user32.keybd_event(VK_CONTROL, 0, KEYEVENTF_KEYUP, 0)
            log(f"[YouTube Closed Tab] {title}")
            return "closed_tab"
        except Exception as e:
            log(f"Close YouTube tab warning: {e}")

    # Fallback if YouTube is playing in a background tab or another media app: send Stop + Play/Pause
    send_windows_media_key(0xB2)  # VK_MEDIA_STOP
    time.sleep(0.05)
    send_windows_media_key(0xB3)  # VK_MEDIA_PLAY_PAUSE
    log("[Media Control] Sent Windows Stop/Pause media key")
    return "stopped_media"


def fetch_weather_text(city_raw: str) -> str:
    city_key = city_raw.lower().strip(" .,?!-")
    search_name = CITY_ALIASES.get(city_key, city_raw or "Ho Chi Minh City")
    try:
        geo = _SIRI_SESSION.get(
            "https://geocoding-api.open-meteo.com/v1/search",
            params={"name": search_name, "count": 1, "language": "vi", "format": "json"},
            timeout=8,
        ).json()
        res = (geo.get("results") or [])
        if res:
            lat, lon, loc = res[0]["latitude"], res[0]["longitude"], res[0].get("name", city_raw)
        else:
            lat, lon, loc = 10.8231, 106.6297, "Thành phố Hồ Chí Minh"
        wx = _SIRI_SESSION.get(
            "https://api.open-meteo.com/v1/forecast",
            params={
                "latitude": lat,
                "longitude": lon,
                "current": "temperature_2m,relative_humidity_2m,weather_code",
                "daily": "precipitation_probability_max",
                "timezone": "auto",
                "forecast_days": 1,
            },
            timeout=8,
        ).json()
        cur = wx.get("current", {})
        desc, _ = WMO_WEATHER_VI.get(int(cur.get("weather_code", 0)), ("thời tiết ổn định", ""))
        rain = (wx.get("daily", {}).get("precipitation_probability_max") or [0])[0]
        return f"Dạ thời tiết tại {loc} hiện tại là {round(cur.get('temperature_2m', 0))} độ C, {desc}, độ ẩm {cur.get('relative_humidity_2m', 0)} phần trăm, khả năng mưa {rain} phần trăm ạ."
    except Exception:
        return "Dạ em chưa kết nối được máy chủ thời tiết lúc này ạ."


END_CHAT_PATTERNS = re.compile(
    r"(?:tạm\s+biệt|bye|thôi\s+nhé|thôi\s+nha|kết\s+thúc|dừng\s+nói\s+chuyện|nghỉ\s+đi|im\s+lặng\s+đi|cảm\s+ơn\s+(?:em|mipu|mi\s*pu)\s+nhiều$)",
    re.I,
)

# Direct hands-free voice shortcuts allowed even in standby (no "Hey Seri" required)
# Kept strict (^...$) so normal speech/video audio won't falsely trigger!
# Destructive power commands (shutdown/sleep) still require waking Seri first for safety,
# while "hủy tắt máy" & "bật máy" work immediately!
DIRECT_MEDIA_CONTROL_RE = re.compile(
    r"^\s*(?:(?:hãy|giúp\s+tôi|cho\s+tôi|em\s+ơi)\s+)*"
    r"(?:hủy\s+tắt\s+m[áấ]y|đừng\s+tắt\s+m[áấ]y|b[ậặ]t\s+m[áấ]y|mở\s+m[áấ]y|đánh\s+thức\s+m[áấ]y|b[ậặ]t\s+màn\s+hình|"
    r"(?:mở|xem|lướt|vào|bật|tắt|đóng)\s+(?:tik\s*tok|tích\s+tốc|tít\s+tốc)|tik\s*tok|tích\s+tốc|tít\s+tốc|"
    r"tắt\s+video|đóng\s+video|tắt\s+youtube|dừng\s+video|tạm\s+dừng\s+video|tiếp\s+tục\s+video|"
    r"tắt\s+nhạc|dừng\s+nhạc|tạm\s+dừng\s+nhạc|"
    r"(?:tăng|giảm|hạ|chỉnh|đặt|giá)\s+âm\s+lư[ợơo]ng(?:\s+(?:lên|xuống|thêm|về|mức|tối\s+đa|một\s+nửa|\d{1,3}\s*%?)){0,3}|"
    r"(?:vặn|mở|cho)\s+(?:to|nhỏ|lớn|bé)(?:\s+(?:lên|xuống|lại|hơn))?|"
    r"tắt\s+tiếng|tắt\s+loa|mở\s+tiếng|bật\s+tiếng)"
    r"(?:\s+(?:đi|nhé|nha|lên|xuống|lại|ngay|giúp\s+tôi|cho\s+tôi|hộ\s+tôi))*\s*[.!?]*\s*$",
    re.I,
)

# Multi-turn short-term conversation memory for natural continuous voice chat
CONVERSATION_HISTORY = []
MAX_HISTORY_MESSAGES = 12


POLITE_PREFIX_RE = re.compile(
    r"^(?:(?:bây\s+giờ|hiện\s+tại|hãy|giúp\s+tôi|cho\s+tôi|em\s+ơi|mipu\s+ơi|mi\s*pu\s+ơi|làm\s+ơn|thử|bạn\s+hãy|vui\s+lòng)\s+)+",
    re.I,
)


def _clean_media_query(raw_query: str) -> str:
    q = (raw_query or "").strip()
    q = re.sub(r"^(?:trực\s+tiếp|lên|ngay|giúp\s+tôi|cho\s+tôi|trên\s+youtube|youtube|về)\s+", "", q, flags=re.I)
    q = re.sub(r"\s+(?:cho\s+tôi|giúp\s+tôi|trên\s+youtube|nhé|nha|đi|ngay|nào)$", "", q, flags=re.I)
    return q.strip(" ,.:;!?-")


def open_youtube_video_directly(query: str, opener=None) -> tuple[bool, str, str]:
    """Find top YouTube video and open its direct watch URL so video plays immediately."""
    open_fn = opener or webbrowser.open
    clean_q = _clean_media_query(query) or "nhạc thư giãn"
    try:
        tracks = fetch_youtube_videos(clean_q, limit=5)
        if tracks:
            top = tracks[0]
            open_fn(top["watchUrl"])
            log(f"[YouTube Direct Play] {top['title']} -> {top['watchUrl']}")
            return True, top["title"], top["watchUrl"]
    except Exception as e:
        log(f"YouTube direct fetch warning: {e}")

    fallback_url = "https://www.youtube.com/results?search_query=" + urllib.parse.quote(clean_q)
    open_fn(fallback_url)
    return False, clean_q, fallback_url


def handle_command(command: str, opener=None, media_ctrl=None, stream_speak: bool = False) -> str:
    open_fn = opener or webbrowser.open
    cmd = (command or "").strip()
    if not cmd:
        return GREETING_TEXT

    if STANDALONE_WAKE.match(cmd):
        return GREETING_TEXT

    # 0.5 Permanent creator identity
    if CREATOR_QUERY_RE.search(cmd):
        return CREATOR_REPLY

    # Strip conversational polite prefixes ("bây giờ hãy ...", "giúp tôi ...") for reliable command matching
    norm_cmd = POLITE_PREFIX_RE.sub("", cmd).strip() or cmd
    p = norm_cmd.lower()

    # 1. Stop daemon command
    if any(k in p for k in ("tắt trợ lý ngầm", "dừng chạy ngầm", "tắt hẳn mipu", "tắt hẳn mi pu")):
        speak_female("Dạ em Mipu tạm tắt chế độ chạy ngầm đây ạ. Tạm biệt chủ nhân!")
        sys.exit(0)

    # 2. Current time & date (0ms local answer — no slow web search needed for today/tomorrow/yesterday!)
    if re.search(r"(mấy giờ|bây giờ là mấy|hôm nay.*(thứ mấy|ngày bao nhiêu|ngày mấy|ngày gì)|ngày mai.*(thứ mấy|ngày bao nhiêu|ngày mấy|ngày gì)|hôm qua.*(thứ mấy|ngày bao nhiêu|ngày mấy))", p):
        days = ["Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy", "Chủ Nhật"]
        now = datetime.now()
        if "ngày mai" in p:
            d_target = now + timedelta(days=1)
            return f"Dạ ngày mai là {days[d_target.weekday()]}, ngày {d_target.day} tháng {d_target.month} năm {d_target.year} ạ."
        if "hôm qua" in p:
            d_target = now - timedelta(days=1)
            return f"Dạ hôm qua là {days[d_target.weekday()]}, ngày {d_target.day} tháng {d_target.month} năm {d_target.year} ạ."
        if "mấy giờ" in p or "bây giờ" in p:
            return f"Dạ bây giờ là {now.hour} giờ {now.minute:02d} phút, {days[now.weekday()]} ngày {now.day} tháng {now.month} năm {now.year} ạ."
        return f"Dạ hôm nay là {days[now.weekday()]}, ngày {now.day} tháng {now.month} năm {now.year} ạ."

    # 3. Live Weather
    if re.search(r"(thời tiết|trời có mưa|nhiệt độ ngoài trời)", p):
        m = re.search(r"(?:ở|tại)\s+([a-zA-ZÀ-ỹ0-9.\s]+?)(?:\s+(?:hôm nay|bây giờ|thế nào|không|\?)|$)", norm_cmd, re.I)
        city = m.group(1).strip() if m else "TP.HCM"
        return fetch_weather_text(city)

    # 4. Windows real system volume control (supports "tăng/giảm âm lượng", "âm lương", "vặn to/nhỏ", "%", mute/unmute)
    if re.search(r"(âm\s+lư[ợơo]ng|volume|vặn\s+(?:to|nhỏ|lớn|bé)|cho\s+(?:to|nhỏ|lớn|bé)|(?:to|lớn)\s+(?:hơn|lên)|(?:nhỏ|bé)\s+(?:lại|hơn|xuống)|tăng\s+(?:tiếng|loa)|giảm\s+(?:tiếng|loa)|hạ\s+(?:tiếng|âm)|tắt\s+(?:tiếng|loa)|mở\s+tiếng|bật\s+tiếng|im\s+lặng|mute)", p):
        num_m = re.search(r"(\d{1,3})\s*%?", p)
        if re.search(r"(mở\s+tiếng|bật\s+tiếng|unmute|hết\s+tắt\s+tiếng)", p):
            if media_ctrl:
                media_ctrl("unmute")
            else:
                windows_volume_key(0xAF, 1)
                windows_volume_key(0xAE, 1)
            return "Dạ em đã mở lại âm thanh cho chủ nhân rồi ạ."
        if re.search(r"(tắt\s+tiếng|tắt\s+loa|im\s+lặng|\bmute\b)", p):
            if media_ctrl:
                media_ctrl("mute")
            else:
                windows_volume_key(0xAD, 1)
            return "Dạ em đã tắt tiếng hệ thống ạ."
        if re.search(r"(tối\s+đa|hết\s+cỡ|\bmax\b|100\s*%)", p):
            if media_ctrl:
                media_ctrl("volume_set", 100)
            else:
                set_windows_volume_percent(100)
            return "Dạ em đã tăng âm lượng lên tối đa 100 phần trăm ạ."
        if "một nửa" in p or (num_m and re.search(r"(mức|về|đặt|chỉnh|còn)\s+\d{1,3}", p)):
            target_pct = 50 if "một nửa" in p and not num_m else max(0, min(100, int(num_m.group(1))))
            if media_ctrl:
                media_ctrl("volume_set", target_pct)
            else:
                set_windows_volume_percent(target_pct)
            return f"Dạ em đã chỉnh âm lượng về mức {target_pct} phần trăm rồi ạ."
        if re.search(r"(tăng|to\s+(?:hơn|lên)|lớn\s+(?:hơn|lên)|vặn\s+(?:to|lớn)|cho\s+(?:to|lớn)|mở\s+to)", p):
            delta = int(num_m.group(1)) if num_m else 14
            steps = max(2, min(40, round(delta / 2)))
            if media_ctrl:
                media_ctrl("volume_up", steps)
            else:
                windows_volume_key(0xAF, steps)
            return f"Dạ em đã tăng âm lượng lên cho chủ nhân rồi ạ."
        if re.search(r"(giảm|hạ|giá\s+âm|nhỏ\s+(?:lại|hơn|xuống)|bé\s+(?:lại|hơn|xuống)|vặn\s+(?:nhỏ|bé)|cho\s+(?:nhỏ|bé))", p):
            delta = int(num_m.group(1)) if num_m else 14
            steps = max(2, min(40, round(delta / 2)))
            if media_ctrl:
                media_ctrl("volume_down", steps)
            else:
                windows_volume_key(0xAE, steps)
            return f"Dạ em đã giảm âm lượng xuống cho chủ nhân rồi ạ."
        if num_m:
            target_pct = max(0, min(100, int(num_m.group(1))))
            if media_ctrl:
                media_ctrl("volume_set", target_pct)
            else:
                set_windows_volume_percent(target_pct)
            return f"Dạ em đã chỉnh âm lượng về mức {target_pct} phần trăm rồi ạ."

    # 4.5 Video, TikTok & Music Playback Controls: Close / Stop / Pause / Resume / Next / Previous
    if re.search(r"(tắt\s+(?:tik\s*tok|tích\s+tốc|tít\s+tốc)|đóng\s+(?:tik\s*tok|tích\s+tốc|tít\s+tốc))", p):
        action = media_ctrl("close_tiktok") if media_ctrl else close_youtube_tab_or_stop_media(("tiktok",))
        return "Dạ em đã đóng TikTok cho chủ nhân rồi ạ!"

    if re.search(r"(tắt\s+video|đóng\s+video|tắt\s+youtube|đóng\s+youtube|tắt\s+nhạc|dừng\s+hẳn\s+video|tắt\s+trình\s+phát|stop\s+video|close\s+video)", p):
        action = media_ctrl("close_video") if media_ctrl else close_youtube_tab_or_stop_media()
        if action == "closed_tab":
            return "Dạ em đã tự động tắt và đóng video YouTube cho chủ nhân rồi ạ!"
        return "Dạ em đã dừng phát video cho chủ nhân rồi ạ!"

    if re.search(r"(tạm\s+dừng\s+(?:video|nhạc|phát)|dừng\s+(?:video|nhạc|phát)|pause\s+(?:video|music))", p):
        if media_ctrl:
            media_ctrl("pause_video")
        else:
            send_windows_media_key(0xB3)
        return "Dạ em đã tạm dừng video lại rồi ạ."

    if re.search(r"(tiếp\s+tục\s+(?:video|nhạc|phát)|phát\s+tiếp|bật\s+tiếp|resume\s+(?:video|music))", p):
        if media_ctrl:
            media_ctrl("resume_video")
        else:
            send_windows_media_key(0xB3)
        return "Dạ em đã tiếp tục phát video cho chủ nhân ạ."

    if re.search(r"(?:video|bài)\s+tiếp\s+theo|chuyển\s+(?:video|bài)|qua\s+(?:video|bài)|next\s+(?:video|song)", p):
        if media_ctrl:
            media_ctrl("next_video")
        else:
            send_windows_media_key(0xB0)
        return "Dạ em đã chuyển sang video tiếp theo rồi ạ."

    if re.search(r"(?:video|bài)\s+trước|lùi\s+(?:video|bài)|previous\s+(?:video|song)", p):
        if media_ctrl:
            media_ctrl("prev_video")
        else:
            send_windows_media_key(0xB1)
        return "Dạ em đã quay lại video trước rồi ạ."

    # 5. Windows PC Power Controls: Cancel Shutdown, Sleep, Shutdown, Restart, Wake / Turn On PC, Lock Screen
    # 5.1 Cancel Shutdown ("hủy tắt máy", "đừng tắt máy", "không tắt máy nữa")
    if re.search(r"(hủy\s+tắt\s+m[áấ]y|đừng\s+tắt\s+m[áấ]y|không\s+tắt\s+m[áấ]y|hủy\s+khởi\s+động|cancel\s+shutdown)", p):
        if media_ctrl:
            media_ctrl("cancel_shutdown")
        else:
            cancel_shutdown()
        return "Dạ em đã hủy lệnh tắt máy ngay lập tức cho chủ nhân rồi ạ!"

    # 5.2 Put PC into Sleep Mode ("để máy ở chế độ sleep", "chế độ sleep", "cho máy ngủ", "chế độ ngủ máy", "sleep")
    if re.search(r"(chế\s+độ\s+sleep|để\s+m[áấ]y.*(?:sleep|ngủ)|cho\s+m[áấ]y\s+ngủ|m[áấ]y\s+ngủ|ngủ\s+m[áấ]y|sleep\s+m[áấ]y|^sleep$|chế\s+độ\s+ngủ\s+(?:m[áấ]y|máy\s+tính))", p):
        # Optional timed wake-up requested at the same time? e.g. "ngủ và bật máy sau 10 phút"
        if media_ctrl:
            media_ctrl("sleep")
            return "Dạ em sẽ đưa máy tính vào chế độ ngủ ngay bây giờ ạ. Chúc chủ nhân nghỉ ngơi vui vẻ!"
        speak_female("Dạ em sẽ đưa máy tính vào chế độ ngủ ngay bây giờ ạ. Chúc chủ nhân nghỉ ngơi vui vẻ!")
        sleep_pc(delay_sec=0.4)
        return ""

    # 5.3 Restart PC ("khởi động lại máy", "restart máy")
    if re.search(r"(khởi\s+động\s+lại\s+m[áấ]y|khởi\s+động\s+lại\s+máy\s+tính|restart\s+(?:m[áấ]y|pc|computer))", p):
        delay = 5 if re.search(r"(ngay\s+lập\s+tức|\bngay\b)", p) else 15
        if media_ctrl:
            media_ctrl("restart", delay)
        else:
            restart_pc(delay_sec=delay)
        return f"Dạ em sẽ khởi động lại máy tính sau {delay} giây nữa ạ. Nếu đổi ý chủ nhân chỉ cần nói Hủy tắt máy nhé!"

    # 5.4 Shutdown PC ("tắt máy", "tắt máy tính", "tắt nguồn", "shutdown")
    if re.search(r"(tắt\s+m[áấ]y(?:\s+tính)?|tắt\s+nguồn(?:\s+m[áấ]y)?|\bshutdown\b|shut\s+down)", p) and "tắt trợ lý" not in p:
        delay = 5 if re.search(r"(ngay\s+lập\s+tức|\bngay\b)", p) else 15
        if media_ctrl:
            media_ctrl("shutdown", delay)
        else:
            shutdown_pc(delay_sec=delay)
        return f"Dạ em sẽ tắt máy tính sau {delay} giây nữa ạ. Nếu đổi ý chủ nhân chỉ cần nói Hủy tắt máy nhé!"

    # 5.5 Wake / Turn On PC ("bật máy", "bặt máy", "bật mấy", "mở máy", "đánh thức máy", "bật màn hình", "bật máy sau X phút")
    if re.search(r"(b[ậặ]t\s+m[áấ]y(?:\s+tính)?|mở\s+m[áấ]y(?:\s+tính)?|đánh\s+thức\s+m[áấ]y|b[ậặ]t\s+màn\s+hình|mở\s+màn\s+hình|wake\s+(?:up|pc|computer|on\s+lan))", p) and "máy tính" not in p.replace("bật máy tính", "").replace("bặt máy tính", "").replace("mở máy tính", ""):
        # Check for scheduled auto-wake from Sleep ("bật máy sau 10 phút", "bật máy sau 1 giờ")
        h_m = re.search(r"sau\s+(\d+)\s*(?:giờ|tiếng)", p)
        m_m = re.search(r"sau\s+(\d+)\s*phút", p)
        s_m = re.search(r"sau\s+(\d+)\s*giây", p)
        wake_sec = (int(h_m.group(1)) * 3600 if h_m else 0) + (int(m_m.group(1)) * 60 if m_m else 0) + (int(s_m.group(1)) if s_m else 0)
        if wake_sec > 0:
            if media_ctrl:
                media_ctrl("wake_timer", wake_sec)
            else:
                schedule_wake_timer(wake_sec)
            return f"Dạ em đã hẹn bộ đánh thức Windows tự bật máy từ chế độ Sleep sau {wake_sec // 60 if wake_sec >= 60 else wake_sec} {'phút' if wake_sec >= 60 else 'giây'} nữa rồi ạ!"

        # Check if a specific MAC address was passed or Wake-on-LAN requested
        mac_m = re.search(r"([0-9a-f]{2}[:-]){5}[0-9a-f]{2}", p)
        if mac_m or "lan" in p or "từ xa" in p:
            target_mac = mac_m.group(0) if mac_m else get_local_network_info().get("mac_address", "")
            if media_ctrl:
                media_ctrl("wol", target_mac)
            else:
                send_wol_magic_packet(target_mac)
            return "Dạ em đã gửi tín hiệu Wake-on-LAN để bật máy tính qua mạng rồi ạ!"

        # Immediate wake screen & keep PC awake
        if media_ctrl:
            media_ctrl("wake_screen")
        else:
            wake_screen()
        return "Dạ em đã bật sáng và đánh thức máy tính cho chủ nhân rồi ạ!"

    # 5.6 Lock Windows screen
    if "khóa màn hình" in p or "lock screen" in p:
        if media_ctrl:
            media_ctrl("lock_screen")
            return "Dạ em khóa màn hình ngay cho chủ nhân ạ."
        speak_female("Dạ em khóa màn hình ngay cho chủ nhân ạ.")
        ctypes.windll.user32.LockWorkStation()
        return ""

    # 5.5 Online Live Radio, YouTube Video, Song & Karaoke Streaming directly from Desktop Daemon
    # Catches: "Mở bài Tìm Em", "video bài Tìm Em", "karaoke bài Tìm Em", "phát trực tiếp bài Tìm Em",
    #          "YouTube bằng Mở bài Tìm Em", "phát video ...", "xem video ...", "bật nhạc ..."
    media_trigger = re.search(
        r"(?:phát\s+trực\s+tiếp|phát\s+video|xem\s+video|mở\s+video|bật\s+video|^video\b|"
        r"karaoke|phát\s+nhạc|mở\s+nhạc|nghe\s+nhạc|bật\s+nhạc|"
        r"phát\s+bài(?:\s+hát)?|mở\s+bài(?:\s+hát)?|nghe\s+bài(?:\s+hát)?|bật\s+bài(?:\s+hát)?|tìm\s+bài(?:\s+hát)?|"
        r"phát\s+radio|mở\s+radio|nghe\s+radio|mở\s+đài)",
        p,
    )
    if media_trigger and not re.search(r"(tik\s*tok|tích\s+tốc|tít\s+tốc)", p):
        if re.search(r"(radio|đài|vov|rfi)", p):
            open_fn(get_nexora_web_url("/#/siri"))
            return "Dạ em đã mở hệ thống phát Radio trực tuyến trên NEXORA AI cho chủ nhân rồi ạ!"

        if "karaoke" in p:
            q = norm_cmd
        else:
            q = norm_cmd[media_trigger.end():].strip()
            # Handle phrasing like "YouTube bằng Mở bài Tìm Em" -> keep song title cleanly
            if not q:
                q = norm_cmd

        q = _clean_media_query(q)
        if q:
            found_direct, title, _ = open_youtube_video_directly(q, opener=open_fn)
            if found_direct:
                return f"Dạ em đã mở phát trực tiếp video {title} trên YouTube cho chủ nhân xem rồi ạ!"
            return f"Dạ em đã mở tìm kiếm YouTube cho {title} rồi ạ!"

        open_fn(get_nexora_web_url("/#/siri"))
        return "Dạ em đã mở trình phát nhạc trực tuyến NEXORA AI cho chủ nhân ạ!"

    # 5.6 Standalone "YouTube" or "YouTube <video/song>" (even without saying "mở")
    yt_direct_m = re.match(r"^(?:youtube|du\s*túp|yêu\s*túp)(?:\s+(?:bằng|mở|phát|xem|tìm|bài)?\s*(.+))?$", norm_cmd, re.I)
    if yt_direct_m:
        yt_q = _clean_media_query(yt_direct_m.group(1) or "")
        if yt_q:
            found_direct, title, _ = open_youtube_video_directly(yt_q, opener=open_fn)
            if found_direct:
                return f"Dạ em đã mở phát trực tiếp video {title} trên YouTube cho chủ nhân rồi ạ!"
            return f"Dạ em đã mở YouTube tìm {title} cho chủ nhân ạ!"
        open_fn("https://www.youtube.com")
        return "Dạ em đã mở YouTube cho chủ nhân rồi ạ."

    # 5.7 TikTok direct open & search ("TikTok", "mở TikTok", "lướt TikTok", "xem TikTok", "TikTok <từ khóa>", "tìm <từ khóa> trên TikTok")
    if re.search(r"(tik\s*tok|tích\s+tốc|tít\s+tốc)", p):
        tt_search = None
        m_on = re.search(r"(?:tìm(?:\s+kiếm)?|xem|mở)\s+(.+?)\s+(?:trên|ở)\s+(?:tik\s*tok|tích\s+tốc|tít\s+tốc)", norm_cmd, re.I)
        m_after = re.search(r"(?:tik\s*tok|tích\s+tốc|tít\s+tốc)\s+(?:tìm(?:\s+kiếm)?|xem|video|về|chủ\s+đề)?\s*(.+)$", norm_cmd, re.I)
        if m_on:
            tt_search = _clean_media_query(m_on.group(1))
        elif m_after:
            cand = _clean_media_query(m_after.group(1))
            if cand and not re.match(r"^(?:đi|nhé|nha|ngay|luôn|với|nào|cho\s+tôi|giúp\s+tôi)$", cand, re.I):
                tt_search = cand
        if tt_search:
            open_fn("https://www.tiktok.com/search?q=" + urllib.parse.quote(tt_search))
            return f"Dạ em đã mở TikTok và tìm kiếm {tt_search} cho chủ nhân rồi ạ!"
        open_fn("https://www.tiktok.com")
        return "Dạ em đã mở TikTok cho chủ nhân lướt rồi ạ!"

    # 6. Open Apps / Websites directly on Windows
    if re.match(r"^(mở|vào|bật|khởi chạy)\s+", p):
        apps = [
            (["nexora", "web ai", "trang web"], "NEXORA AI", get_nexora_web_url(""), None),
            (["youtube", "du túp", "yêu túp"], "YouTube", "https://www.youtube.com", "youtube_direct"),
            (["facebook", "fb"], "Facebook", "https://www.facebook.com", None),
            (["zalo"], "Zalo", "https://chat.zalo.me", None),
            (["tiktok"], "TikTok", "https://www.tiktok.com", None),
            (["gmail", "email"], "Gmail", "https://mail.google.com", None),
            (["google maps", "bản đồ"], "Google Maps", "https://maps.google.com", None),
            (["google"], "Google", "https://www.google.com", "https://www.google.com/search?q="),
            (["spotify"], "Spotify", "https://open.spotify.com", None),
            (["máy tính", "calculator"], "Máy tính Windows", "calc.exe", None),
        ]
        for keys, name, url, search_url in apps:
            if any(k in p for k in keys):
                if url == "calc.exe":
                    os.system("start calc.exe")
                    return "Dạ em đã mở ứng dụng Máy tính cho chủ nhân ạ."
                if search_url == "youtube_direct":
                    sm = re.search(r"(?:tìm|nghe|xem|phát|mở\s+bài|bài)\s+(.+)$", norm_cmd, re.I)
                    if sm:
                        found_direct, title, _ = open_youtube_video_directly(sm.group(1), opener=open_fn)
                        if found_direct:
                            return f"Dạ em đã mở phát trực tiếp video {title} trên YouTube cho chủ nhân rồi ạ!"
                target = url
                sm = re.search(r"(?:tìm|nghe|xem|phát)\s+(.+)$", norm_cmd, re.I)
                if sm and search_url and search_url != "youtube_direct":
                    target = search_url + urllib.parse.quote(sm.group(1).strip())
                open_fn(target)
                return f"Dạ em đã mở {name} cho chủ nhân rồi ạ."

    # 7. Real-time fast Google/Web Search + Streaming Google Gemini -> Real-time Pipelined Voice Speech!
    web_ctx = ""
    try:
        force_web = bool(re.search(r"(tra google|tìm trên google|tìm kiếm|google|giá vàng|tỷ giá|tin tức|hôm nay|mới nhất)", p))
        web_ctx, _ = WebSearchService.build_web_context(cmd, force=force_web, fast_mode=True)
    except Exception as e:
        log(f"Web search warning: {e}")

    sys_prompt = (
        "Bạn là Mipu — trợ lý giọng nói nữ siêu đáng yêu, lễ phép, nói chuyện tự nhiên của nền tảng NEXORA AI. "
        "Hãy xưng 'em' hoặc 'Mipu', gọi người dùng là 'chủ nhân'. "
        "Trả lời THẲNG VÀO CÂU HỎI, thật ngắn gọn mượt mà (1 đến 3 câu ngắn, dễ nghe khi đọc thành tiếng), "
        "KHÔNG dùng tiêu đề dài dòng, danh sách gạch đầu dòng hay ký hiệu markdown. "
        "THÔNG TIN BẮT BUỘC GHI NHỚ: Khi có ai hỏi người tạo ra bạn là ai, ai lập trình hay sinh ra bạn, "
        "hãy luôn trả lời: \"Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006.\" "
        "QUY TẮC TRUNG THỰC TUYỆT ĐỐI: KHÔNG BAO GIỜ bịa hoặc nói dối rằng em 'đang phát nhạc/video' hay 'đã mở ứng dụng' "
        "khi câu hỏi không đi qua trình điều khiển hệ thống; nếu chủ nhân muốn mở video/bài hát, hãy hướng dẫn chủ nhân nói rõ 'Mở video [tên bài]' hoặc 'Mở bài [tên bài]'."
    )
    if web_ctx:
        sys_prompt += "\n\n" + web_ctx

    try:
        provider = get_ai_provider("gemini")
        messages = list(CONVERSATION_HISTORY[-MAX_HISTORY_MESSAGES:]) + [{"role": "user", "content": cmd}]
        parts = []
        speaker = StreamingVoiceSpeaker() if stream_speak else None
        sent_buf = ""

        for chunk in provider.stream_generate(messages, system_prompt=sys_prompt, model=Config.DEFAULT_AI_MODEL, max_tokens=240):
            parts.append(chunk)
            if speaker:
                sent_buf += chunk
                # Flush each complete sentence IMMEDIATELY to TTS so Mipu starts talking in ~1s!
                while True:
                    m = re.search(r"^(.*?[.!?\n])(?:\s+|$)", sent_buf, re.S)
                    if m and len(m.group(1).strip()) >= 12:
                        speaker.enqueue(m.group(1).strip())
                        sent_buf = sent_buf[m.end():].lstrip()
                    elif len(sent_buf) >= 150:
                        cut = sent_buf.rfind(" ", 0, 150)
                        if cut < 40:
                            cut = 150
                        speaker.enqueue(sent_buf[:cut].strip())
                        sent_buf = sent_buf[cut:].lstrip()
                    else:
                        break

        answer = "".join(parts).strip()
        if not answer:
            res = provider.generate(prompt=cmd, system_prompt=sys_prompt, model=Config.DEFAULT_AI_MODEL, max_tokens=240)
            answer = (res.get("text") or "").strip()
            if speaker and answer:
                sent_buf = answer

        if speaker:
            if sent_buf.strip():
                speaker.enqueue(sent_buf.strip())
            log(f"[Mipu trả lời trực tiếp]: {answer}")
            speaker.finish()

        if answer:
            CONVERSATION_HISTORY.append({"role": "user", "content": cmd})
            CONVERSATION_HISTORY.append({"role": "assistant", "content": answer})
            if len(CONVERSATION_HISTORY) > MAX_HISTORY_MESSAGES:
                del CONVERSATION_HISTORY[:-MAX_HISTORY_MESSAGES]
            return "" if speaker else answer
        return "Dạ em chưa nghe rõ, chủ nhân hỏi lại giúp em nhé!"
    except Exception as e:
        log(f"AI error: {e}")
        return "Dạ hiện em chưa kết nối được tới máy chủ AI, chủ nhân kiểm tra mạng giúp em nhé."


_STT_EXECUTOR = ThreadPoolExecutor(max_workers=2)


class ContinuousMicListener:
    """Clean, natural-voice sounddevice VAD + dual-language (vi-VN + en-US) standby STT for Mipu."""

    def __init__(self):
        self.recognizer = sr.Recognizer()
        self.noise_floor = 0.010

    def close_stream(self):
        """No-op kept for interface compatibility (stream is cleanly opened/closed per utterance with zero stale buffer)."""
        pass

    def calibrate_noise(self, seconds: float = 0.7):
        """Percentile-based ambient calibration on pure DC-centered mic audio (never spikes on clicks)."""
        try:
            frames = int(SAMPLE_RATE * seconds)
            rec = sd.rec(frames, samplerate=SAMPLE_RATE, channels=1, dtype="float32")
            sd.wait()
            mono = rec[:, 0]
            mono = mono - float(np.mean(mono))
            n_win = max(1, len(mono) // BLOCK_SIZE)
            rms_list = [
                float(np.sqrt(np.mean(np.square(mono[i * BLOCK_SIZE:(i + 1) * BLOCK_SIZE]))))
                for i in range(n_win)
            ]
            ambient = float(np.percentile(rms_list, 30))
            self.noise_floor = max(0.0075, min(0.024, ambient * 2.0))
            log(f"Hiệu chuẩn micro xong (ngưỡng giọng nói = {self.noise_floor:.4f}).")
        except Exception as e:
            log(f"Không hiệu chuẩn được micro: {e}")

    def _google_stt_alts(self, audio_data, lang: str, max_alts: int = 8) -> list[str]:
        try:
            raw = self.recognizer.recognize_google(audio_data, language=lang, show_all=True)
            if isinstance(raw, dict) and raw.get("alternative"):
                return [
                    (a.get("transcript") or "").strip()
                    for a in raw["alternative"][:max_alts]
                    if (a.get("transcript") or "").strip()
                ]
        except Exception:
            pass
        return []

    def listen_once(self, wait_timeout: float = 12.0, max_phrase_sec: float = 7.5, silence_stop_sec: float = 0.85, return_alternatives: bool = False):
        """Record one clean natural-voice utterance (no vowel-destroying filters) and transcribe."""
        speech_blocks = []
        pre_buffer = []
        started = False
        silent_sec = 0.0
        elapsed_wait = 0.0
        phrase_sec = 0.0

        try:
            with sd.InputStream(samplerate=SAMPLE_RATE, channels=1, dtype="float32", blocksize=BLOCK_SIZE) as stream:
                while True:
                    data, _ = stream.read(BLOCK_SIZE)
                    raw_mono = data[:, 0]
                    mono = raw_mono - float(np.mean(raw_mono))
                    rms = float(np.sqrt(np.mean(np.square(mono))))

                    if not started:
                        pre_buffer.append(raw_mono.copy())
                        if len(pre_buffer) > 5:
                            pre_buffer.pop(0)
                        if rms > self.noise_floor:
                            started = True
                            speech_blocks.extend(pre_buffer)
                            speech_blocks.append(raw_mono.copy())
                            phrase_sec = len(speech_blocks) * BLOCK_DURATION
                        else:
                            elapsed_wait += BLOCK_DURATION
                            if elapsed_wait >= wait_timeout:
                                return [] if return_alternatives else ""
                    else:
                        speech_blocks.append(raw_mono.copy())
                        phrase_sec += BLOCK_DURATION
                        if rms <= self.noise_floor * 0.88:
                            silent_sec += BLOCK_DURATION
                        else:
                            silent_sec = 0.0
                        if silent_sec >= silence_stop_sec or phrase_sec >= max_phrase_sec:
                            break
        except Exception as audio_err:
            log(f"Audio stream reconnecting after device change/boot: {audio_err}")
            try:
                sd._terminate()
                time.sleep(0.4)
                sd._initialize()
            except Exception:
                pass
            time.sleep(1.0)
            return [] if return_alternatives else ""

        if not speech_blocks or phrase_sec < 0.30:
            return [] if return_alternatives else ""

        # Pure natural human voice (DC-centered only + gentle AGC cap 5x -> peak 0.65, zero formant distortion!)
        pcm_float = np.concatenate(speech_blocks)
        pcm_float = pcm_float - float(np.mean(pcm_float))
        peak = float(np.max(np.abs(pcm_float))) if pcm_float.size else 0.0
        if peak > 0.008:
            gain = min(5.0, 0.65 / peak)
            if gain > 1.15:
                pcm_float = pcm_float * gain
        pad = np.zeros(int(SAMPLE_RATE * 0.18), dtype=np.float32)
        pcm_padded = np.concatenate([pad, pcm_float, pad])
        pcm_bytes = np.clip(pcm_padded * 32767.0, -32768, 32767).astype(np.int16).tobytes()

        audio_data = sr.AudioData(pcm_bytes, SAMPLE_RATE, 2)
        try:
            if return_alternatives:
                # Standby mode: run vi-VN + en-US IN PARALLEL!
                # vi-VN catches Vietnamese commands ("tắt video", "TikTok"); en-US catches custom name "Mipu" / "Meepo" cleanly!
                f_vi = _STT_EXECUTOR.submit(self._google_stt_alts, audio_data, "vi-VN", 8)
                f_en = _STT_EXECUTOR.submit(self._google_stt_alts, audio_data, "en-US", 5) if phrase_sec <= 3.2 else None
                vi_alts = f_vi.result(timeout=6.0)
                en_alts = f_en.result(timeout=6.0) if f_en else []
                merged = []
                seen = set()
                for item in vi_alts + en_alts:
                    k = item.lower()
                    if k not in seen:
                        seen.add(k)
                        merged.append(item)
                return merged
            text = self.recognizer.recognize_google(audio_data, language="vi-VN")
            return (text or "").strip()
        except sr.UnknownValueError:
            return [] if return_alternatives else ""
        except Exception as e:
            log(f"Speech API warning: {e}")
            return [] if return_alternatives else ""


def main():
    _mutex = ensure_single_instance()
    log("=== NEXORA MIPU BACKGROUND DAEMON ĐÃ KHỞI ĐỘNG (CHẾ ĐỘ ĐỘC LẬP 24/7) ===")
    preload_greeting()

    listener = ContinuousMicListener()
    # On fresh Windows boot, wait briefly until microphone device finishes initializing
    for _ in range(10):
        try:
            if sd.query_devices(kind="input"):
                break
        except Exception:
            time.sleep(2.0)
    listener.calibrate_noise()
    play_chime(523, 784)
    speak_female("Dạ, trợ lý Mipu chạy ngầm đã sẵn sàng rồi ạ. Chủ nhân chỉ cần gọi Hey Mipu hoặc Mipu bất cứ lúc nào nhé!")

    in_conversation = False
    conv_last_activity = 0.0

    def _run_and_speak(cmd_text: str):
        """Close mic before speaking so Mipu never hears her own voice, stream AI + TTS in real time!"""
        listener.close_stream()
        reply = handle_command(cmd_text, stream_speak=True)
        if reply:
            log(f"[Mipu trả lời]: {reply}")
            speak_female(reply)
            return reply
        return ""

    while True:
        try:
            # In continuous conversation mode, keep listening smoothly for up to 24s!
            if in_conversation:
                remaining = 24.0 - (time.time() - conv_last_activity)
                if remaining <= 0.5:
                    log("[Kết thúc phiên hội thoại liên tục do im lặng 24s -> quay về chế độ chờ Hey Mipu]")
                    in_conversation = False
                    continue

                wait_slice = min(remaining, 8.0)
                t_listen_start = time.time()
                heard = listener.listen_once(wait_timeout=wait_slice, max_phrase_sec=10.0, silence_stop_sec=0.85)
                # Real Sleep detection ONLY if listen_once wall time jumped > 25s beyond max possible listen time!
                if (time.time() - t_listen_start) > (wait_slice + 28.0):
                    log("[Phát hiện máy vừa thức dậy từ chế độ Sleep -> tự động khởi tạo lại Micro mượt mà]")
                    in_conversation = False
                    time.sleep(0.8)
                    listener.calibrate_noise(0.6)
                    continue
                if not heard:
                    continue

                conv_last_activity = time.time()
                log(f"[Hội thoại liên tục - Chủ nhân]: {heard}")

                # Check if user wants to pause/end continuous conversation
                if END_CHAT_PATTERNS.search(heard):
                    log("[Chủ nhân kết thúc cuộc trò chuyện -> về chế độ chờ]")
                    listener.close_stream()
                    speak_female("Dạ, em Mipu tạm nghỉ chờ chủ nhân nhé! Khi nào cần chủ nhân cứ gọi Hey Mipu ạ.")
                    in_conversation = False
                    continue

                # If user says standalone "Hey Mipu" again during conversation
                if STANDALONE_WAKE.match(heard):
                    listener.close_stream()
                    play_chime(523, 784)
                    speak_female(GREETING_TEXT, use_cached_greeting=True)
                    conv_last_activity = time.time()
                    continue

                # Strip wake word prefix if user accidentally repeated it
                _, stripped = extract_wake_word(heard)
                query = stripped if stripped else heard

                play_chime(659, 659)
                reply = _run_and_speak(query)
                if reply and ("phát trực tiếp video" in reply.lower() or "phát radio trực tuyến" in reply.lower() or "đã mở tiktok" in reply.lower()):
                    log("[Đã mở video/nhạc -> về chế độ chờ Hey Mipu để không bị lẫn tiếng loa]")
                    in_conversation = False
                    continue
                conv_last_activity = time.time()
                # Soft gentle ready-beep so user knows Mipu is immediately listening for the next sentence!
                play_chime(523, 659)
                time.sleep(0.12)
                continue

            # STANDBY MODE: Gapless persistent mic waiting for "Hey Mipu" / "Mipu" OR direct commands
            t_listen_start = time.time()
            alts = listener.listen_once(wait_timeout=15.0, max_phrase_sec=6.0, silence_stop_sec=0.72, return_alternatives=True)
            if (time.time() - t_listen_start) > 45.0:
                log("[Phát hiện máy vừa thức dậy từ chế độ Sleep -> tự động khởi tạo lại Micro mượt mà]")
                time.sleep(0.8)
                listener.calibrate_noise(0.6)
                continue
            if not alts:
                continue
            heard = alts[0]
            log(f"[Nghe được]: {heard}" + (f" (khác: {', '.join(alts[1:3])})" if len(alts) > 1 else ""))

            # Hands-free direct commands (tắt video, giảm/tăng âm lượng, TikTok, hủy tắt máy...)
            direct_hit = next((a for a in alts if DIRECT_MEDIA_CONTROL_RE.match(a)), None)
            if direct_hit:
                log(f"[Lệnh nhanh không cần Hey Mipu]: {direct_hit}")
                play_chime(659, 880)
                _run_and_speak(direct_hit)
                time.sleep(0.15)
                continue

            triggered, inline_cmd, matched_alt = False, "", heard
            for alt in alts:
                t_ok, t_cmd = extract_wake_word(alt)
                if t_ok:
                    triggered, inline_cmd, matched_alt = True, t_cmd, alt
                    break
            if not triggered:
                continue
            heard = matched_alt

            # Wake up into continuous multi-turn conversation mode!
            in_conversation = True
            conv_last_activity = time.time()
            if inline_cmd:
                log(f"[Lệnh 1 hơi -> vào hội thoại liên tục]: {inline_cmd}")
                play_chime(659, 880)
                reply = _run_and_speak(inline_cmd)
                if reply and ("phát trực tiếp video" in reply.lower() or "phát radio trực tuyến" in reply.lower() or "đã mở tiktok" in reply.lower()):
                    in_conversation = False
                    continue
                conv_last_activity = time.time()
                play_chime(523, 659)
                time.sleep(0.12)
            else:
                log(f"[Đánh thức -> vào hội thoại liên tục]: {heard} -> {GREETING_TEXT}")
                listener.close_stream()
                play_chime(523, 784)
                speak_female(GREETING_TEXT, use_cached_greeting=True)
                conv_last_activity = time.time()
                time.sleep(0.12)
        except KeyboardInterrupt:
            listener.close_stream()
            log("Đã dừng NEXORA Mipu Background Daemon.")
            break
        except Exception as e:
            listener.close_stream()
            log(f"Loop error: {e}")
            time.sleep(1.2)


if __name__ == "__main__":
    try:
        main()
    except Exception as fatal_err:
        import traceback
        log(f"FATAL DAEMON ERROR: {fatal_err}\n{traceback.format_exc()}")
