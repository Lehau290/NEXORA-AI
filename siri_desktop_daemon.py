"""
NEXORA AI - Windows Always-On Background Mipu Voice Daemon
Chạy ngầm 24/7 trên Windows ngay cả khi ĐÃ TẮT TRÌNH DUYỆT WEB.
Chỉ cần nói "Hey Mipu" hoặc "Mipu" -> trả lời ngay bằng giọng nữ đáng yêu:
"Dạ, chủ nhân có yêu cầu gì ạ?" và thực thi yêu cầu (Google Live + Gemini + Điều khiển Windows).
"""

import base64
import ctypes
import hashlib
import io
import json
import os
import queue
import random
import re
import socket
import subprocess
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
from ai_service import get_ai_provider, _HTTP_SESSION
from web_search_service import WebSearchService
from routes.siri_routes import (
    _synthesize_gemini_sweet_tts,
    _synthesize_google_female_tts,
    _SIRI_SESSION,
    WMO_WEATHER_VI,
    CITY_ALIASES,
    fetch_youtube_videos,
)
from system_power import (
    sleep_pc, shutdown_pc, restart_pc, cancel_shutdown,
    wake_screen, send_wol_magic_packet, schedule_wake_timer, get_local_network_info
)
import windows_apps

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
WAITING_SEARCH_TEXT = "Chủ nhân chờ em chút, em đang tra thông tin ạ!"
SLEEP_MIPU_REPLY = "Dạ, em sẽ bắt đầu vào chế độ ngủ, khi nào chủ nhân cần em thì chủ nhân hãy nói Mipu hoặc là Hey Mipu hoặc là Mipu ơi."
SLEEP_MIPU_RE = re.compile(
    r"(?:^|[\s,.;!?])(?:ngừng\s+lại|ngưng\s+lại|ngừng\s+đi|ngưng\s+đi|ngừng\s+nói(?:\s+chuyện)?)(?:\s+(?:đi|nhé|nha|ạ))*\s*[.!?]*$",
    re.I,
)
CREATOR_REPLY = "Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006."
CREATOR_QUERY_RE = re.compile(
    r"(?:(?:người\s+(?:đã\s+)?tạo|ai\s+(?:là\s+người\s+)?(?:đã\s+)?(?:tạo|làm|viết|lập\s+trình|phát\s+triển|sinh|sáng\s+tạo)|cha\s+đẻ|cha\s+của|bố\s+của|tác\s+giả).*(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot|ai\s+này)|"
    r"(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot).*(?:do\s+ai\s+tạo|được\s+ai\s+tạo|ai\s+tạo\s+ra|người\s+tạo\s+ra.*là\s+ai|cha\s+đẻ.*là\s+ai)|"
    r"who\s+(?:created|made|built|invented|developed)\s+(?:you|mipu|nexora)|who\s+is\s+your\s+(?:creator|father|maker|author))",
    re.I,
)
GREETING_MP3 = CACHE_DIR / "greeting_da_chu_nhan.mp3"
GREETING_SWEET_WAV = CACHE_DIR / "greeting_cute_zephyr_v4.wav"

SAMPLE_RATE = 16000
BLOCK_DURATION = 0.05  # 50ms Turbo VAD frames (2x snappier end-of-turn detection!)
BLOCK_SIZE = int(SAMPLE_RATE * BLOCK_DURATION)

_MIPU_TOKEN = (
    r"(?:mipu|mipoo|mi[\s-]*pu|m[iíìỉĩị][\s-]*p[uúùủũụ]|mipo|mi[\s-]*po|mi[\s-]*pô|miphu|mi[\s-]*phu|"
    r"meepo|meepoo|meebo|meep|mibo|mi[\s-]*bo|máy[\s-]*bo|mibu|mi[\s-]*bu|m[iíì][\s-]*b[uúùư]|"
    r"midu|mi[\s-]*du|m[iíì][\s-]*d[uúù]|miku|mi[\s-]*ku|mitu|mi[\s-]*tu|minu|mi[\s-]*nu|misu|mi[\s-]*su|mivu|mi[\s-]*vu|"
    r"miu|mi[\s-]*u|mimi|mi[\s-]*mi|baby[\s-]*boo|baby[\s-]*boy|mini[\s-]*world|mivo|mi[\s-]*v[oô]|mi[\s-]*buồn|"
    r"bipu|bi[\s-]*pu|bipo|bi[\s-]*po|bibu|bi[\s-]*bu|bibo|bi[\s-]*bo|b[iíìị][\s-]*b[oôuú]|bibô|b[íì][\s-]*bô|bị[\s-]*bù|bidu|bi[\s-]*du|"
    r"vipu|vi[\s-]*pu|vibu|vi[\s-]*bu|mepu|me[\s-]*pu|my[\s-]*pu|m[yỹý][\s-]*p[uú]|mi[\s-]*phú|mỹ[\s-]*phú|m[ìỳ][\s-]*pù)"
)
_WAKE_PREFIX = r"(?:hey|hi|hay|hây|hãy|hạnh|hai|ảnh|ê|ơi|này|chào)"

WAKE_PATTERNS = [
    re.compile(rf"(?:^|[\s,.;!?]){_WAKE_PREFIX}\s*(?:{_MIPU_TOKEN}|nemo|vivo|vi\s*vo|nexora|net\s*sora|nec\s*sora)(?:[\s,.:;!?]+|$)", re.I),
    re.compile(rf"(?:^|[\s,.;!?])(?:{_MIPU_TOKEN}|vivo|vi\s*vo|nexora)\s*(?:ơi|à|nhé|nha)(?:[\s,.:;!?]+|$)", re.I),
    re.compile(rf"(?:^|[\s,.;!?]){_MIPU_TOKEN}(?:[\s,.:;!?]+|$)", re.I),
    re.compile(r"^\s*(?:vivo|vi\s*vo)(?:\s+(?:mở|bật|tắt|dừng|phát|xem|tìm|vào|chạy|cho|hãy|giúp|tăng|giảm|hôm\s+nay|mấy\s+giờ|thời\s+tiết|ngủ|sleep)\b.*|[\s,.:;!?]*$)", re.I),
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


def play_chime(freq1=587, freq2=880, dur1=75, dur2=95):
    try:
        import winsound
        winsound.Beep(freq1, dur1)
        winsound.Beep(freq2, dur2)
    except Exception:
        pass


def _mci(cmd: str) -> str:
    buf = ctypes.create_unicode_buffer(256)
    ctypes.windll.winmm.mciSendStringW(cmd, buf, 255, 0)
    return buf.value


_SPEECH_CANCEL_EVENT = threading.Event()
_BARGE_INTERRUPTED_FLAG = [False]
_ACTIVE_MCI_ALIAS = [""]
_BARGE_IN_ENABLED = True


def stop_speaking_now():
    """Immediately cut Mipu's Windows MCI playback (<40ms) when user interrupts (Barge-In)!"""
    _SPEECH_CANCEL_EVENT.set()
    alias = _ACTIVE_MCI_ALIAS[0]
    if alias:
        try:
            _mci(f"stop {alias}")
            _mci(f"close {alias}")
        except Exception:
            pass


def _start_pc_barge_in_watch() -> threading.Event:
    """Monitor PC microphone during long replies so speaking 'Thôi được rồi / Dừng lại / Mipu ơi' cuts Mipu instantly!"""
    stop_ev = threading.Event()
    if not _BARGE_IN_ENABLED:
        return stop_ev

    def _watch():
        try:
            bleed = []
            frames = 0
            bleed_floor = 0.06
            hits = 0
            with sd.InputStream(samplerate=SAMPLE_RATE, channels=1, dtype="float32", blocksize=BLOCK_SIZE) as stream:
                while not stop_ev.is_set() and not _SPEECH_CANCEL_EVENT.is_set():
                    data, _ = stream.read(BLOCK_SIZE)
                    mono = data[:, 0]
                    mono = mono - float(np.mean(mono))
                    rms = float(np.sqrt(np.mean(np.square(mono))))
                    frames += 1
                    # First 500ms (10 x 50ms frames): calibrate speaker-to-mic bleed safely
                    if frames <= 10:
                        bleed.append(rms)
                        if frames == 10 and bleed:
                            p75 = float(np.percentile(bleed, 75))
                            bleed_floor = max(0.030, min(0.22, p75 * 2.25 + 0.012))
                        continue
                    if rms > bleed_floor:
                        hits += 1
                        if hits >= 4:  # 200ms sustained voice cutting over Mipu!
                            log("✋ Phát hiện chủ nhân ngắt lời trên PC (Barge-In) -> dừng nói ngay!")
                            _BARGE_INTERRUPTED_FLAG[0] = True
                            stop_speaking_now()
                            break
                    else:
                        hits = 0
        except Exception:
            pass

    threading.Thread(target=_watch, daemon=True).start()
    return stop_ev


def play_mp3_file(mp3_path: Path, cute_speed: int = 1075, allow_barge_in: bool = False):
    """Play MP3 natively on Windows via non-blocking winmm MCI so Barge-In can stop within 40ms!"""
    if _SPEECH_CANCEL_EVENT.is_set():
        return
    alias = f"nexora_{int(time.time() * 1000) % 100000}_{threading.get_ident() % 1000}"
    path_str = str(mp3_path.resolve())
    barge_stop = _start_pc_barge_in_watch() if allow_barge_in else None
    try:
        _ACTIVE_MCI_ALIAS[0] = alias
        _mci(f'open "{path_str}" type mpegvideo alias {alias}')
        if cute_speed and cute_speed != 1000:
            _mci(f"set {alias} speed {cute_speed}")
        _mci(f"play {alias}")
        t0 = time.time()
        while not _SPEECH_CANCEL_EVENT.is_set() and (time.time() - t0) < 35.0:
            mode = _mci(f"status {alias} mode").strip().lower()
            if mode in ("stopped", "not ready", ""):
                break
            time.sleep(0.04)
    finally:
        if barge_stop is not None:
            barge_stop.set()
        _ACTIVE_MCI_ALIAS[0] = ""
        _mci(f"stop {alias}")
        _mci(f"close {alias}")


def play_wav_file(wav_path: Path):
    """Play 24kHz HD Gemini Sweet Leda WAV directly via sounddevice with silky fade-in/out (zero click!)."""
    try:
        with wave.open(str(wav_path), "rb") as wf:
            sr = wf.getframerate()
            raw = wf.readframes(wf.getnframes())
        if not raw:
            return
        samples = np.frombuffer(raw, dtype=np.int16).astype(np.float32) / 32768.0
        fade_n = min(int(sr * 0.012), len(samples) // 4)
        if fade_n > 1:
            ramp = np.linspace(0.0, 1.0, fade_n, dtype=np.float32)
            samples[:fade_n] *= ramp
            samples[-fade_n:] *= ramp[::-1]
        sd.play(samples, samplerate=sr, blocking=True)
    except Exception as e:
        log(f"WAV playback warning: {e}")


def play_audio_file(audio_path: Path):
    """Route HD Sweet WAV through sounddevice and fallback MP3 through MCI."""
    if not audio_path or not audio_path.exists():
        return
    if audio_path.suffix.lower() == ".wav":
        play_wav_file(audio_path)
    else:
        play_mp3_file(audio_path, cute_speed=1075)


def clean_text_for_speech(text: str) -> str:
    if not text:
        return ""
    text = re.sub(r"```[\s\S]*?```", ". Em đã chuẩn bị xong đoạn mã rồi ạ. ", text)
    text = re.sub(r"`([^`]+)`", r"\1", text)
    text = re.sub(r"\[([^\]]+)\]\([^)]*\)", r"\1", text)
    text = re.sub(r"(\d+)\.(\d+)\s*°\s*[Cc]\b", r"\1 phẩy \2 độ", text)
    text = re.sub(r"(\d+)\s*°\s*[Cc]\b", r"\1 độ", text)
    text = text.replace("°C", " độ").replace("°", " độ").replace("%", " phần trăm")
    text = re.sub(r"\bkm/h\b", " ki lô mét giờ", text, flags=re.I)
    text = re.sub(r"\bTP\.?\s*HCM\b", "thành phố Hồ Chí Minh", text, flags=re.I)
    text = re.sub(r"[#*_~>|•📍⛅🌤️☀️🌧️⛈️🌫️🌦️🎙️📞⏰🌸💬♾️]", " ", text)
    text = re.sub(r"https?://\S+", "", text)
    text = re.sub(r"\s+", " ", text).strip()
    return text


def _cached_mp3_path(text: str) -> Path:
    digest = hashlib.md5(text.encode("utf-8")).hexdigest()[:16]
    return CACHE_DIR / f"tts_{digest}.mp3"


def _cached_sweet_wav_path(text: str) -> Path:
    digest = hashlib.md5(text.encode("utf-8")).hexdigest()[:16]
    return CACHE_DIR / f"cute_v4_{digest}.wav"


_TTS_EXECUTOR = ThreadPoolExecutor(max_workers=2)


def _split_spoken_sentences(text: str, max_len: int = 195):
    """Split ONLY on full sentence boundaries (. ! ? \n) — never chop mid-comma!"""
    parts = [s.strip() for s in re.split(r"(?<=[.!?\n])\s+", text) if s.strip()]
    chunks = []
    buf = ""
    for s in parts:
        if len(buf) + len(s) + 1 <= max_len:
            buf = f"{buf} {s}".strip()
        else:
            if buf:
                chunks.append(buf)
            if len(s) <= max_len:
                buf = s
            else:
                rem = s
                while len(rem) > max_len:
                    cut = rem.rfind(" ", 0, max_len)
                    if cut < 45:
                        cut = max_len
                    chunks.append(rem[:cut].strip())
                    rem = rem[cut:].lstrip()
                buf = rem
    if buf:
        chunks.append(buf)
    return chunks or [text[:max_len]]


def _fetch_tts_to_file(sentence: str) -> tuple[Path | None, bool]:
    """Unified single-voice unlimited cute female Vietnamese TTS (100% consistent Google Female +7.5% cute!)."""
    clean = clean_text_for_speech(sentence)
    if not clean:
        return None, False

    if len(clean) <= 160:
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
    """Real-time pipelined TTS speaker with live PC Barge-In interrupt support!"""

    def __init__(self, allow_barge_in: bool = True):
        _SPEECH_CANCEL_EVENT.clear()
        _BARGE_INTERRUPTED_FLAG[0] = False
        self._allow_barge_in = allow_barge_in
        self._q: "queue.Queue" = queue.Queue()
        self._worker = threading.Thread(target=self._play_loop, daemon=True)
        self._worker.start()

    def enqueue(self, sentence: str):
        if _SPEECH_CANCEL_EVENT.is_set():
            return
        clean = clean_text_for_speech(sentence)
        if not clean:
            return
        fut = _TTS_EXECUTOR.submit(_fetch_tts_to_file, clean)
        self._q.put(fut)

    def _play_loop(self):
        barge_stop = None
        try:
            while True:
                item = self._q.get()
                if item is None:
                    self._q.task_done()
                    break
                try:
                    if _SPEECH_CANCEL_EVENT.is_set():
                        continue
                    audio_path, is_temp = item.result(timeout=12.0)
                    if audio_path and audio_path.exists() and not _SPEECH_CANCEL_EVENT.is_set():
                        if barge_stop is None and self._allow_barge_in:
                            barge_stop = _start_pc_barge_in_watch()
                        try:
                            play_audio_file(audio_path)
                        finally:
                            if is_temp:
                                try:
                                    audio_path.unlink(missing_ok=True)
                                except Exception:
                                    pass
                except Exception as e:
                    log(f"Stream TTS warning: {e}")
                finally:
                    self._q.task_done()
        finally:
            if barge_stop is not None:
                barge_stop.set()

    def finish(self):
        self._q.put(None)
        self._worker.join(timeout=45.0)


def speak_female(text: str, use_cached_greeting: bool = False, allow_barge_in: bool = True):
    """Speak text aloud using Mipu's ONE unified cute female voice with Barge-In interrupt support!"""
    clean = clean_text_for_speech(text)
    if not clean:
        return
    _SPEECH_CANCEL_EVENT.clear()
    _BARGE_INTERRUPTED_FLAG[0] = False

    if use_cached_greeting and GREETING_MP3.exists() and GREETING_MP3.stat().st_size > 1000:
        play_mp3_file(GREETING_MP3, cute_speed=1075, allow_barge_in=False)
        return

    try:
        sentences = _split_spoken_sentences(clean[:650], max_len=195)
        if len(sentences) == 1:
            audio_path, is_temp = _fetch_tts_to_file(sentences[0])
            if audio_path and audio_path.exists():
                try:
                    play_mp3_file(audio_path, cute_speed=1075, allow_barge_in=(allow_barge_in and len(clean) >= 65))
                finally:
                    if is_temp:
                        try:
                            audio_path.unlink(missing_ok=True)
                        except Exception:
                            pass
            return

        # Multi-sentence reply: prefetch sentence N+1 while sentence N plays -> silky smooth + Barge-In!
        speaker = StreamingVoiceSpeaker(allow_barge_in=allow_barge_in)
        for s in sentences:
            speaker.enqueue(s)
        speaker.finish()
    except Exception as e:
        log(f"TTS playback warning: {e}")


def speak_female_lang(text: str, tl: str = "vi"):
    """Speak text in Vietnamese or English (used by 2-Way Live Interpreter & English Speaking Tutor)."""
    clean = clean_text_for_speech(text)
    if not clean:
        return
    if tl == "vi":
        speak_female(clean)
        return
    try:
        audio_bytes = _synthesize_google_female_tts(clean[:380], tl=tl)
        if not audio_bytes:
            return
        tmp_mp3 = CACHE_DIR / f"lang_{tl}_{int(time.time() * 1000)}_{threading.get_ident()}.mp3"
        tmp_mp3.write_bytes(audio_bytes)
        try:
            play_mp3_file(tmp_mp3, cute_speed=1040)
        finally:
            tmp_mp3.unlink(missing_ok=True)
    except Exception as e:
        log(f"Lang TTS warning ({tl}): {e}")


def preload_greeting():
    # Clean any leftover legacy WAV voice files so ONLY the single unified cute voice is ever used!
    for old_wav in CACHE_DIR.glob("*.wav"):
        try:
            old_wav.unlink(missing_ok=True)
        except Exception:
            pass

    if not (GREETING_MP3.exists() and GREETING_MP3.stat().st_size > 1000):
        try:
            data = _synthesize_google_female_tts(GREETING_TEXT, tl="vi")
            if data:
                GREETING_MP3.write_bytes(data)
                log(f"Đã tải sẵn giọng chào nữ cute thống nhất ({len(data)} bytes).")
        except Exception as e:
            log(f"Chưa preload được câu chào: {e}")

    # Pre-warm TLS connections + common control confirmations + Windows app index in background
    windows_apps.warmup_index_async()

    def _prewarm_common():
        # Wait up to 45s on fresh Windows boot for Wi-Fi/Ethernet to come online
        for _ in range(15):
            try:
                socket.create_connection(("translate.google.com", 443), timeout=2).close()
                break
            except Exception:
                time.sleep(3)

        # Warm up HTTPS keep-alive TLS sockets to Gemini & Google TTS so the very first turn has 0ms TLS lag!
        for sess, url in [
            (_HTTP_SESSION, "https://generativelanguage.googleapis.com/"),
            (_SIRI_SESSION, "https://translate.google.com/"),
        ]:
            try:
                sess.head(url, timeout=3)
            except Exception:
                pass

        if not (GREETING_MP3.exists() and GREETING_MP3.stat().st_size > 1000):
            try:
                data = _synthesize_google_female_tts(GREETING_TEXT, tl="vi")
                if data:
                    GREETING_MP3.write_bytes(data)
            except Exception:
                pass

        common_phrases = [
            WAITING_SEARCH_TEXT,
            SLEEP_MIPU_REPLY,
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
            "Dạ, em Mipu tạm nghỉ chờ chủ nhân nhé! Khi nào cần chủ nhân cứ gọi Hey Mipu ạ.",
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

    # Keep Render Cloud warm every 9 minutes & auto-monitor Wi-Fi/location/temperature changes every 90s!
    def _cloud_keepalive_loop():
        last_ssid = ""
        tick = 0
        while True:
            try:
                cur_ssid = _get_active_wifi_ssid()
                if cur_ssid != last_ssid or tick % 6 == 0:
                    last_ssid = cur_ssid
                    loc = get_current_pc_location(force_refresh=(tick > 0 and cur_ssid != ""))
                    if loc:
                        fetch_live_pc_weather_snapshot(loc)
                if tick % 6 == 0:
                    _SIRI_SESSION.get(f"{CLOUD_NEXORA_URL}/api/health", timeout=6)
            except Exception:
                pass
            tick += 1
            time.sleep(90)

    threading.Thread(target=_cloud_keepalive_loop, daemon=True).start()


def extract_wake_word(text: str):
    if not text:
        return False, ""
    if STANDALONE_WAKE.match(text):
        return True, ""
    m_vivo = re.match(r"^\s*(?:vivo|vi\s*vo)\s+((?:mở|bật|tắt|dừng|phát|xem|tìm|vào|chạy|cho|hãy|giúp|tăng|giảm|hôm\s+nay|mấy\s+giờ|thời\s+tiết|ngủ|sleep)\b.*)$", text, re.I)
    if m_vivo:
        return True, m_vivo.group(1).strip(" ,.:;!?-")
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


_PC_LOC_CACHE = {"ts": 0.0, "data": None, "ssid": ""}
_PC_WX_CACHE = {"ts": 0.0, "data": None}
_PINNED_LOC_FILE = CACHE_DIR / "location.json"


def _get_active_wifi_ssid() -> str:
    """Silently read current Windows Wi-Fi SSID so Mipu auto-detects when laptop moves to a new place!"""
    try:
        cf = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        out = subprocess.check_output(
            ["netsh", "wlan", "show", "interfaces"],
            stderr=subprocess.DEVNULL,
            creationflags=cf,
            timeout=3,
        ).decode("utf-8", errors="ignore")
        for line in out.splitlines():
            m = re.match(r"^\s*SSID\s*:\s*(.+)$", line, re.I)
            if m:
                ssid = m.group(1).strip()
                if ssid:
                    return ssid
    except Exception:
        pass
    return ""


def _read_location_store() -> dict:
    try:
        if _PINNED_LOC_FILE.exists():
            raw = json.loads(_PINNED_LOC_FILE.read_text(encoding="utf-8"))
            if isinstance(raw, dict):
                if "by_ssid" in raw or "default" in raw:
                    return raw
                if raw.get("lat") is not None and raw.get("label"):
                    return {"default": raw, "by_ssid": {}}
    except Exception:
        pass
    return {"default": None, "by_ssid": {}}


def _load_pinned_pc_location(ssid: str = ""):
    store = _read_location_store()
    if ssid and isinstance(store.get("by_ssid"), dict) and ssid in store["by_ssid"]:
        data = dict(store["by_ssid"][ssid])
        if data.get("lat") is not None and data.get("lon") is not None and data.get("label"):
            data["source"] = "pinned"
            return data
    default_loc = store.get("default")
    if isinstance(default_loc, dict) and default_loc.get("lat") is not None and default_loc.get("label"):
        # If user moved to a brand-new Wi-Fi network that differs from the pinned Wi-Fi, let live geo check too unless default matches
        pinned_ssid = (default_loc.get("ssid") or "").strip()
        if not ssid or not pinned_ssid or ssid == pinned_ssid:
            data = dict(default_loc)
            data["source"] = "pinned"
            return data
    return None


def pin_pc_location_by_name(place_name: str):
    """Geocode a Vietnamese place name (3-tier: Photon -> Open-Meteo -> Nominatim) & persist exact PC location per Wi-Fi."""
    q = (place_name or "").strip(" ,.:;!?-")
    if len(q) < 2:
        return None
    headers = {"User-Agent": "NEXORA-MipuAI/1.9"}
    cur_ssid = _get_active_wifi_ssid()

    def _save_info(lat: float, lon: float, label: str, city: str):
        info = {
            "lat": float(lat),
            "lon": float(lon),
            "label": label or q,
            "city": city or q,
            "ssid": cur_ssid,
            "source": "pinned",
        }
        store = _read_location_store()
        store["default"] = info
        if cur_ssid:
            store.setdefault("by_ssid", {})[cur_ssid] = info
        _PINNED_LOC_FILE.write_text(json.dumps(store, ensure_ascii=False, indent=2), encoding="utf-8")
        _PC_LOC_CACHE["data"] = info
        _PC_LOC_CACHE["ts"] = time.time()
        _PC_LOC_CACHE["ssid"] = cur_ssid
        _PC_WX_CACHE["data"] = None
        return info

    def _dedupe_parts(raw_parts):
        out = []
        for p in raw_parts:
            s = (p or "").strip()
            if not s:
                continue
            sl = s.lower()
            if any(sl == ex.lower() or sl in ex.lower() or ex.lower() in sl for ex in out):
                continue
            out.append(s)
        return out

    # Tier 1: Photon OSM (handles full Vietnamese ward/district/province phrases cleanly)
    try:
        r = _SIRI_SESSION.get(
            "https://photon.komoot.io/api/",
            params={"q": f"{q}, Vietnam", "limit": 3},
            headers=headers,
            timeout=5,
        )
        if r.status_code == 200 and r.text.strip():
            feats = (r.json() or {}).get("features") or []
            best = next((f for f in feats if (f.get("properties") or {}).get("countrycode", "").upper() == "VN"), feats[0] if feats else None)
            if best:
                coords = (best.get("geometry") or {}).get("coordinates") or []
                props = best.get("properties") or {}
                if len(coords) >= 2:
                    lon, lat = float(coords[0]), float(coords[1])
                    parts = [
                        props.get("name") or "",
                        props.get("district") or props.get("locality") or "",
                        props.get("city") or props.get("county") or "",
                        props.get("state") or "",
                    ]
                    clean_parts = _dedupe_parts(parts)
                    label = ", ".join(clean_parts[:3]) or q
                    return _save_info(lat, lon, label, clean_parts[-1] if clean_parts else q)
    except Exception as e:
        log(f"Pin location Photon warning: {e}")

    # Tier 2: Open-Meteo Geocoding (super reliable on every Vietnamese ISP)
    try:
        candidates = [q]
        if "," in q:
            candidates.append(q.split(",", 1)[0].strip())
        for cand in candidates:
            if len(cand) < 2:
                continue
            r = _SIRI_SESSION.get(
                "https://geocoding-api.open-meteo.com/v1/search",
                params={"name": cand, "count": 5, "language": "vi", "format": "json"},
                headers=headers,
                timeout=5,
            )
            if r.status_code == 200:
                res = (r.json() or {}).get("results") or []
                best = next((x for x in res if (x.get("country_code") or "").upper() == "VN"), res[0] if res else None)
                if best:
                    clean_parts = _dedupe_parts([best.get("name") or "", best.get("admin2") or "", best.get("admin1") or ""])
                    label = ", ".join(clean_parts[:3]) or q
                    return _save_info(best["latitude"], best["longitude"], label, clean_parts[-1] if clean_parts else q)
    except Exception as e:
        log(f"Pin location Open-Meteo warning: {e}")

    # Tier 3: Nominatim OSM fallback
    try:
        r = _SIRI_SESSION.get(
            "https://nominatim.openstreetmap.org/search",
            params={"format": "jsonv2", "q": f"{q}, Vietnam", "limit": 1, "addressdetails": 1, "accept-language": "vi"},
            headers=headers,
            timeout=5,
        )
        if r.status_code == 200:
            arr = r.json()
            if arr:
                top = arr[0]
                addr = top.get("address") or {}
                parts = [
                    addr.get("road") or "",
                    addr.get("suburb") or addr.get("quarter") or addr.get("village") or "",
                    addr.get("city_district") or addr.get("county") or addr.get("town") or "",
                    addr.get("city") or addr.get("state") or addr.get("province") or "",
                ]
                clean_parts = _dedupe_parts(parts)
                label = ", ".join(clean_parts[:3]) or q
                return _save_info(float(top["lat"]), float(top["lon"]), label, clean_parts[-1] if clean_parts else q)
    except Exception as e:
        log(f"Pin location Nominatim warning: {e}")
    return None


def clear_pinned_pc_location():
    try:
        _PINNED_LOC_FILE.unlink(missing_ok=True)
    except Exception:
        pass
    _PC_LOC_CACHE["data"] = None
    _PC_LOC_CACHE["ts"] = 0.0
    _PC_LOC_CACHE["ssid"] = ""
    _PC_WX_CACHE["data"] = None
    _PC_WX_CACHE["ts"] = 0.0


def _format_exact_temp_vi(raw_temp: float) -> tuple[str, str]:
    r1 = round(float(raw_temp), 1)
    whole = int(r1)
    frac = abs(round((r1 - whole) * 10))
    if frac == 0:
        return f"{whole}", f"{whole} độ"
    return f"{whole}.{frac}", f"{whole} phẩy {frac} độ"


def get_current_pc_location(force_refresh: bool = False):
    """Auto-detects Wi-Fi network changes: (1) Exact location for current Wi-Fi -> (2) Live IP geo fallback."""
    cur_ssid = _get_active_wifi_ssid()
    ssid_changed = bool(cur_ssid and _PC_LOC_CACHE.get("ssid") and cur_ssid != _PC_LOC_CACHE.get("ssid"))
    pinned = _load_pinned_pc_location(cur_ssid)
    if pinned:
        _PC_LOC_CACHE["data"] = pinned
        _PC_LOC_CACHE["ts"] = time.time()
        _PC_LOC_CACHE["ssid"] = cur_ssid
        return pinned

    now = time.time()
    if not force_refresh and not ssid_changed and _PC_LOC_CACHE["data"] and (now - _PC_LOC_CACHE["ts"]) < 300.0:
        return _PC_LOC_CACHE["data"]
    for url in ("https://ipwho.is/", "https://ipapi.co/json/"):
        try:
            r = _SIRI_SESSION.get(url, headers={"User-Agent": "NEXORA-Mipu/1.9"}, timeout=5)
            if r.status_code == 200:
                j = r.json()
                lat, lon = j.get("latitude"), j.get("longitude")
                if lat is not None and lon is not None:
                    city = (j.get("city") or "").strip()
                    region = (j.get("region") or "").strip()
                    country = (j.get("country") or j.get("country_name") or "Việt Nam").strip()
                    parts = [p for p in (city, region, country) if p]
                    label = ", ".join(dict.fromkeys(parts)) or "Việt Nam"
                    info = {"lat": float(lat), "lon": float(lon), "label": label, "city": city or region or "TP.HCM", "source": "ip", "ssid": cur_ssid}
                    _PC_LOC_CACHE["data"] = info
                    _PC_LOC_CACHE["ts"] = now
                    _PC_LOC_CACHE["ssid"] = cur_ssid
                    return info
        except Exception:
            continue
    return _PC_LOC_CACHE["data"]


def fetch_live_pc_weather_snapshot(loc_info: dict | None = None):
    """Fetch & cache exact 0.1°C hyper-local temperature at the PC's current coordinates."""
    loc = loc_info or get_current_pc_location(force_refresh=False)
    if not loc:
        return None
    try:
        wx = _SIRI_SESSION.get(
            "https://api.open-meteo.com/v1/forecast",
            params={
                "latitude": loc["lat"],
                "longitude": loc["lon"],
                "current": "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code",
                "daily": "temperature_2m_min,temperature_2m_max,precipitation_probability_max",
                "timezone": "auto",
                "forecast_days": 1,
            },
            timeout=7,
        ).json()
        cur = wx.get("current", {})
        daily = wx.get("daily", {})
        raw_t = float(cur.get("temperature_2m", 0))
        t_disp, t_spoken = _format_exact_temp_vi(raw_t)
        desc, _ = WMO_WEATHER_VI.get(int(cur.get("weather_code", 0)), ("khá dễ chịu", ""))
        snap = {
            "label": loc["label"],
            "temp_c": round(raw_t),
            "temp_display": t_disp,
            "temp_spoken": t_spoken,
            "feels_like": round(float(cur.get("apparent_temperature", raw_t))),
            "humidity": int(cur.get("relative_humidity_2m", 0)),
            "rain": int((daily.get("precipitation_probability_max") or [0])[0]),
            "desc": desc.lower(),
        }
        _PC_WX_CACHE["data"] = snap
        _PC_WX_CACHE["ts"] = time.time()
        return snap
    except Exception:
        return _PC_WX_CACHE.get("data")


def fetch_weather_text(city_raw: str = "", use_current_loc: bool = False, brief_here: bool = False) -> str:
    try:
        lat, lon, loc = None, None, ""
        if use_current_loc or not (city_raw or "").strip():
            cur_loc = get_current_pc_location(force_refresh=use_current_loc)
            if cur_loc:
                lat, lon, loc = cur_loc["lat"], cur_loc["lon"], cur_loc["label"]
        if lat is None:
            city_key = (city_raw or "").lower().strip(" .,?!-")
            search_name = CITY_ALIASES.get(city_key, city_raw or "Ho Chi Minh City")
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
                "current": "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code",
                "daily": "temperature_2m_min,temperature_2m_max,precipitation_probability_max",
                "timezone": "auto",
                "forecast_days": 1,
            },
            timeout=8,
        ).json()
        cur = wx.get("current", {})
        daily = wx.get("daily", {})
        desc, _ = WMO_WEATHER_VI.get(int(cur.get("weather_code", 0)), ("khá dễ chịu", ""))
        rain = int((daily.get("precipitation_probability_max") or [0])[0])
        raw_t = float(cur.get("temperature_2m", 0))
        _, t_spoken = _format_exact_temp_vi(raw_t)
        feels = round(float(cur.get("apparent_temperature", raw_t)))
        hum = int(cur.get("relative_humidity_2m", 0))
        if brief_here:
            ask = (
                f"Khả năng mưa tới {rain} phần trăm lận, lát nữa chủ nhân có phải ra ngoài không?"
                if rain >= 55 else
                random.choice([
                    "Lát nữa chủ nhân có dự định đi đâu không nè?",
                    "Ở chỗ đó hôm nay có thoải mái không chủ nhân?",
                ])
            )
            return f"Nhiệt độ ngay tại đây là {t_spoken}, cảm giác khoảng {feels} độ, {desc.lower()}. {ask}"
        mood_ask = (
            f"Khả năng mưa tới {rain} phần trăm lận, ra ngoài chủ nhân nhớ mang áo mưa nhé, lát nữa chủ nhân có đi đâu không?"
            if rain >= 55 else
            "Ngoài trời khá nóng đó, chủ nhân đang ở phòng mát hay sắp ra đường vậy?"
            if round(raw_t) >= 33 else
            random.choice([
                "Trời khá dễ chịu luôn, hôm nay chủ nhân có dự định đi đâu chơi không nè?",
                "Thời tiết này đi uống nước hay thư giãn thích lắm á, chủ nhân đang làm gì thế?",
            ])
        )
        return f"Ngay tại {loc}, nhiệt độ chính xác đang là {t_spoken}, cảm giác thực tế khoảng {feels} độ, độ ẩm {hum} phần trăm, trời {desc.lower()}. {mood_ask}"
    except Exception:
        return "Em chưa kết nối được dữ liệu nhiệt độ lúc này, chủ nhân kiểm tra mạng giúp em nhé?"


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
    r"tắt\s+video|đóng\s+video|tắt\s+youtube|tắt\s+phát\s+video|dừng\s+video|dừng\s+phát(?:\s+video|\s+nhạc)?|tạm\s+dừng\s+video|tiếp\s+tục\s+video|"
    r"tắt\s+nhạc|dừng\s+nhạc|tạm\s+dừng\s+nhạc|"
    r"(?:tăng|giảm|hạ|chỉnh|đặt|giá)\s+âm\s+lư[ợơo]ng(?:\s+(?:lên|xuống|thêm|về|mức|tối\s+đa|một\s+nửa|\d{1,3}\s*%?)){0,3}|"
    r"(?:vặn|mở|cho)\s+(?:to|nhỏ|lớn|bé)(?:\s+(?:lên|xuống|lại|hơn))?|"
    r"tắt\s+tiếng|tắt\s+loa|mở\s+tiếng|bật\s+tiếng)"
    r"(?:\s+(?:đi|nhé|nha|lên|xuống|lại|ngay|giúp\s+tôi|cho\s+tôi|hộ\s+tôi))*\s*[.!?]*\s*$",
    re.I,
)

DIRECT_OPEN_APP_RE = re.compile(
    r"^\s*(?:mở|bật)\s+(?:ứng\s+dụng\s+|phần\s+mềm\s+|app\s+)?([a-zA-ZÀ-ỹ0-9.\s]{2,28})\s*[.!?]*\s*$",
    re.I,
)
DIRECT_PLAY_VIDEO_RE = re.compile(
    r"^\s*(?:mở\s+bài|phát\s+bài|phát\s+video(?:\s+bài)?|mở\s+video(?:\s+bài)?|karaoke)\s+.{2,45}$",
    re.I,
)

# Multi-turn short-term conversation memory for natural continuous voice chat
CONVERSATION_HISTORY = []
MAX_HISTORY_MESSAGES = 20
CONV_IDLE_TIMEOUT_SEC = 180.0  # 3 minutes of silence before gently returning to standby (resets on every turn!)

CONTINUOUS_ON_RE = re.compile(
    r"(?:bật\s+(?:chế\s+độ\s+)?(?:nói\s+chuyện|giao\s+tiếp|trò\s+chuyện)\s+liên\s+tục|"
    r"(?:nói\s+chuyện|giao\s+tiếp|trò\s+chuyện)\s+liên\s+tục\s*(?:đi|nhé|nha|luôn|mãi)?$|"
    r"đừng\s+tự\s+tắt|cứ\s+lắng\s+nghe\s+liên\s+tục)",
    re.I,
)
CONTINUOUS_OFF_RE = re.compile(
    r"(?:tắt\s+(?:chế\s+độ\s+)?(?:nói\s+chuyện|giao\s+tiếp|trò\s+chuyện)\s+liên\s+tục|dừng\s+chế\s+độ\s+liên\s+tục)",
    re.I,
)


def _record_history(user_text: str, assistant_text: str):
    """Remember every turn (including local date/time/weather/control answers) so follow-ups stay coherent."""
    u = (user_text or "").strip()
    a = (assistant_text or "").strip()
    if not u or not a or a == GREETING_TEXT:
        return
    CONVERSATION_HISTORY.append({"role": "user", "content": u})
    CONVERSATION_HISTORY.append({"role": "assistant", "content": a})
    if len(CONVERSATION_HISTORY) > MAX_HISTORY_MESSAGES:
        del CONVERSATION_HISTORY[:-MAX_HISTORY_MESSAGES]


POLITE_PREFIX_RE = re.compile(
    r"^(?:(?:bây\s+giờ|hiện\s+tại|hãy|giúp\s+tôi|cho\s+tôi|em\s+ơi|mipu\s+ơi|mi\s*pu\s+ơi|làm\s+ơn|thử|bạn\s+hãy|vui\s+lòng)\s+)+",
    re.I,
)


def _short_spoken_title(title: str, max_len: int = 42) -> str:
    """Trim verbose YouTube suffixes (| Official MV, [4K], etc.) so Mipu speaks snappily in ~2.5s."""
    t = re.sub(r"\s*[\|\[(\-–—].*$", "", (title or "").strip()).strip()
    if len(t) < 4:
        t = (title or "").strip()
    return (t[:max_len].rsplit(" ", 1)[0] if len(t) > max_len and " " in t[:max_len] else t[:max_len]).strip()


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


# ==============================================================================
# MIPU v3.0.0 JARVIS SUBSYSTEM ON WINDOWS PC (100% STANDALONE — NO LOCAL SERVER)
# Long-Term Memory + Quick Notes + Timed Reminders + Screen Vision + Morning Briefing
# + Battery + Routines + 2-Way Live Interpreter + Phone <-> PC Cloud Relay Poller
# ==============================================================================
_DEVICE_SYNC_TOKEN = "mipu_hau_29092006"
_JARVIS_MEM_FILE = CACHE_DIR / "jarvis_memory.json"
_JARVIS_MEM_LOCK = threading.Lock()
_SPEECH_BG_LOCK = threading.Lock()
_INTERPRETER_MODE: str | None = None  # None | "vi_en" | "en_tutor"
_DICTATION_MODE: bool = False
_LAST_CLOUD_SYNC_TS: float = 0.0


def _load_jarvis_store() -> dict:
    with _JARVIS_MEM_LOCK:
        try:
            if _JARVIS_MEM_FILE.exists():
                raw = json.loads(_JARVIS_MEM_FILE.read_text(encoding="utf-8"))
                if isinstance(raw, dict):
                    return {
                        "memories": list(raw.get("memories") or []),
                        "deleted_memories": list(raw.get("deleted_memories") or []),
                        "notes": list(raw.get("notes") or []),
                        "reminders": list(raw.get("reminders") or []),
                        "expenses": list(raw.get("expenses") or []),
                        "home_address": str(raw.get("home_address") or ""),
                        "home_ts": float(raw.get("home_ts") or 0.0),
                    }
        except Exception:
            pass
        return {
            "memories": [], "deleted_memories": [], "notes": [],
            "reminders": [], "expenses": [], "home_address": "", "home_ts": 0.0,
        }


def _save_jarvis_store(store: dict):
    with _JARVIS_MEM_LOCK:
        try:
            _JARVIS_MEM_FILE.write_text(json.dumps(store, ensure_ascii=False, indent=2), encoding="utf-8")
        except Exception as e:
            log(f"Jarvis store save warning: {e}")


def sync_pc_store_with_cloud(async_bg: bool = False) -> bool:
    """3-Way Conflict-Free Cloud Sync (Realme C53 <-> Xiaomi Redmi Pad 2 9.7 <-> Windows PC)!"""
    def _do():
        global _LAST_CLOUD_SYNC_TS
        try:
            store = _load_jarvis_store()
            payload = dict(store)
            payload["token"] = _DEVICE_SYNC_TOKEN
            r = _SIRI_SESSION.post(f"{CLOUD_NEXORA_URL}/api/siri/sync/merge", json=payload, timeout=7)
            if r.status_code == 200:
                st = (r.json() or {}).get("state")
                if isinstance(st, dict):
                    _save_jarvis_store({
                        "memories": list(st.get("memories") or []),
                        "deleted_memories": list(st.get("deleted_memories") or []),
                        "notes": list(st.get("notes") or []),
                        "reminders": list(st.get("reminders") or []),
                        "expenses": list(st.get("expenses") or []),
                        "home_address": str(st.get("home_address") or ""),
                        "home_ts": float(st.get("home_ts") or 0.0),
                    })
                    _LAST_CLOUD_SYNC_TS = time.time()
                    return True
        except Exception:
            pass
        return False

    if async_bg:
        threading.Thread(target=_do, daemon=True).start()
        return True
    return _do()


def add_pc_memory(fact: str) -> str:
    clean = (fact or "").strip(" ,.:;!?-")
    if len(clean) < 2:
        return "Chủ nhân muốn em ghi nhớ điều gì nè?"
    store = _load_jarvis_store()
    mems = [m for m in store["memories"] if m.get("text", "").lower() != clean.lower()]
    mems.insert(0, {"text": clean[:240], "ts": time.time()})
    store["memories"] = mems[:60]
    store["deleted_memories"] = [d for d in store.get("deleted_memories", []) if d.lower() != clean.lower()]
    _save_jarvis_store(store)
    sync_pc_store_with_cloud(async_bg=True)
    return f"Em đã ghi nhớ kỹ \"{clean}\" và đồng bộ giữa máy tính, điện thoại và máy tính bảng rồi nè!"


def forget_pc_memory(query: str) -> str:
    q = (query or "").strip(" ,.:;!?-").lower()
    if len(q) < 2:
        return "Chủ nhân muốn em quên thông tin nào nè?"
    store = _load_jarvis_store()
    before = len(store["memories"])
    store["memories"] = [m for m in store["memories"] if q not in m.get("text", "").lower()]
    removed = before - len(store["memories"])
    dels = list(store.get("deleted_memories") or [])
    if q not in dels:
        dels.append(q)
    store["deleted_memories"] = dels[-80:]
    _save_jarvis_store(store)
    sync_pc_store_with_cloud(async_bg=True)
    if removed > 0:
        return f"Dạ em đã xóa {removed} mục liên quan tới \"{query}\" khỏi bộ nhớ trên cả 3 thiết bị rồi ạ!"
    return f"Em không thấy mục nào liên quan tới \"{query}\" trong trí nhớ cả chủ nhân ơi."


def get_pc_memories() -> list[str]:
    return [m.get("text", "") for m in _load_jarvis_store()["memories"] if m.get("text")]


def get_pc_memory_prompt_block() -> str:
    store = _load_jarvis_store()
    mems = [m.get("text", "") for m in store["memories"] if m.get("text")][:15]
    home = store.get("home_address", "").strip()
    if not mems and not home:
        return ""
    lines = []
    if home:
        lines.append(f"- Địa chỉ nhà của chủ nhân: {home}")
    lines.extend(f"- {m}" for m in mems)
    return "BỘ NHỚ CÁ NHÂN DÀI HẠN ĐỒNG BỘ 3 THIẾT BỊ (luôn nhớ và vận dụng thật tự nhiên):\n" + "\n".join(lines)


def add_pc_note(content: str) -> str:
    clean = (content or "").strip(" ,.:;!?-")
    if len(clean) < 2:
        return "Chủ nhân muốn ghi chú nội dung gì nè?"
    store = _load_jarvis_store()
    now_ts = time.time()
    notes = store["notes"]
    notes.insert(0, {"id": f"n_{int(now_ts * 1000)}", "text": clean[:500], "date": datetime.now().strftime("%d/%m %H:%M"), "ts": now_ts})
    store["notes"] = notes[:80]
    _save_jarvis_store(store)
    sync_pc_store_with_cloud(async_bg=True)
    return f"Em đã lưu ghi chú \"{clean}\" và đồng bộ giữa 3 thiết bị rồi nè! Lúc nào cần chủ nhân cứ bảo em đọc lại ghi chú nha."


def search_pc_notes(query: str = "") -> str:
    if (time.time() - _LAST_CLOUD_SYNC_TS) > 10.0:
        sync_pc_store_with_cloud(async_bg=False)
    store = _load_jarvis_store()
    notes = store["notes"]
    if not notes:
        return "Chủ nhân chưa có ghi chú nhanh nào hết nè. Chủ nhân thử nói Ghi chú nhanh kèm nội dung để em lưu nhé?"
    q = (query or "").strip().lower()
    matched = [n for n in notes if not q or q in n.get("text", "").lower()]
    if not matched:
        return f"Em không tìm thấy ghi chú nào có từ \"{query}\" cả. Ghi chú gần nhất của chủ nhân là: {notes[0]['text']}."
    top = matched[:3]
    joined = "; ".join(f"{n['text']} (lưu lúc {n.get('date', '')})" for n in top)
    return f"Em tìm thấy ghi chú cho chủ nhân nè: {joined}. Chủ nhân có cần thêm ghi chú gì nữa không?"


def parse_vi_money(raw_text: str) -> int:
    """Parse Vietnamese spoken money ('35 nghìn', '70k', '1 triệu 2', '500000', '2 trăm nghìn')."""
    t = (raw_text or "").lower().replace(",", ".")
    m_tr = re.search(r"(\d+(?:\.\d+)?)\s*(?:triệu|tr|củ)(?:\s*(\d{1,3}))?", t)
    if m_tr:
        base = int(float(m_tr.group(1)) * 1_000_000)
        ex = m_tr.group(2) or ""
        extra = int(ex) * (100_000 if len(ex) == 1 else 10_000 if len(ex) == 2 else 1_000) if ex else 0
        return base + extra
    m_tk = re.search(r"(\d+(?:\.\d+)?)\s*trăm\s*(?:nghìn|ngàn|k)", t)
    if m_tk:
        return int(float(m_tk.group(1)) * 100_000)
    m_k = re.search(r"(\d+(?:\.\d+)?)\s*(?:nghìn|ngàn|k\b|ngin)", t)
    if m_k:
        return int(float(m_k.group(1)) * 1_000)
    m_tram = re.search(r"(\d+)\s*trăm\b", t)
    if m_tram:
        return int(m_tram.group(1)) * 100_000
    m_plain = re.search(r"(\d{1,3}(?:\.\d{3})+|\d{4,9})", (raw_text or "").replace(",", "."))
    if m_plain:
        return int(m_plain.group(1).replace(".", ""))
    return 0


def format_vnd_spoken(amount: int) -> str:
    return f"{amount:,}".replace(",", ".") + " đồng"


def add_pc_expense(exp_type: str, amount: int, note: str) -> str:
    if amount <= 0:
        return "Em chưa nghe rõ số tiền bao nhiêu, chủ nhân nói lại ví dụ Ghi chi 35 nghìn uống trà sữa giúp em nhé!"
    store = _load_jarvis_store()
    now_ts = time.time()
    clean_note = (note or "").strip(" ,.:;-") or ("Thu nhập" if exp_type == "income" else "Chi tiêu")
    item = {
        "id": f"e_{int(now_ts * 1000)}_{amount}",
        "type": "income" if exp_type == "income" else "expense",
        "amount": int(amount),
        "note": clean_note[:140],
        "date": datetime.now().strftime("%Y-%m-%d"),
        "ts": now_ts,
    }
    exps = store.get("expenses") or []
    exps.insert(0, item)
    store["expenses"] = exps[:300]
    _save_jarvis_store(store)
    sync_pc_store_with_cloud(async_bg=True)
    kind = "khoản thu" if exp_type == "income" else "khoản chi"
    return f"Em đã ghi {kind} {format_vnd_spoken(amount)} cho mục \"{clean_note}\" và đồng bộ 3 thiết bị rồi nè!"


def get_pc_expense_report(period: str = "today") -> str:
    if (time.time() - _LAST_CLOUD_SYNC_TS) > 10.0:
        sync_pc_store_with_cloud(async_bg=False)
    store = _load_jarvis_store()
    exps = store.get("expenses") or []
    today = datetime.now().strftime("%Y-%m-%d")
    month = today[:7]
    if period == "today":
        filt, label = [e for e in exps if e.get("date") == today], "hôm nay"
    elif period == "month":
        filt, label = [e for e in exps if str(e.get("date", "")).startswith(month)], "tháng này"
    else:
        filt, label = exps, "từ trước tới nay"
    if not filt:
        return f"Trong {label} chủ nhân chưa ghi khoản thu chi nào cả nè! Chủ nhân thử nói Ghi chi 35 nghìn uống trà sữa để em theo dõi giúp nhé."
    tot_exp = sum(int(e.get("amount", 0)) for e in filt if e.get("type") != "income")
    tot_inc = sum(int(e.get("amount", 0)) for e in filt if e.get("type") == "income")
    recent = ", ".join(f"{e.get('note', '')} {format_vnd_spoken(int(e.get('amount', 0)))}" for e in filt[:3])
    inc_part = f", tổng thu là {format_vnd_spoken(tot_inc)}, còn dư {format_vnd_spoken(tot_inc - tot_exp)}" if tot_inc > 0 else ""
    return f"Báo cáo thu chi {label} của chủ nhân nè: Tổng chi là {format_vnd_spoken(tot_exp)}{inc_part}. Các khoản gần nhất gồm: {recent}."


def set_pc_home_address(addr: str) -> str:
    clean = (addr or "").strip(" ,.:;!?-")
    if len(clean) < 3:
        return "Chủ nhân đọc địa chỉ nhà muốn lưu giúp em nhé!"
    store = _load_jarvis_store()
    store["home_address"] = clean[:200]
    store["home_ts"] = time.time()
    _save_jarvis_store(store)
    sync_pc_store_with_cloud(async_bg=True)
    return f"Em đã lưu địa chỉ nhà của chủ nhân là \"{clean}\" và đồng bộ lên cả 3 thiết bị rồi nè!"


def get_pc_home_address() -> str:
    return (_load_jarvis_store().get("home_address") or "").strip()


def parse_vi_reminder_time(text: str) -> tuple[float, str] | None:
    """Parse Vietnamese time expressions: 'sau 15 phút', '5 giờ chiều', '7 giờ 30 sáng', '20 giờ 15'."""
    low = (text or "").lower()
    now = datetime.now()

    # Relative: "sau X giờ / phút / giây"
    rel_h = re.search(r"sau\s+(\d{1,2})\s*(?:giờ|tiếng)", low)
    rel_m = re.search(r"sau\s+(\d{1,3})\s*phút", low)
    rel_s = re.search(r"sau\s+(\d{1,3})\s*giây", low)
    if rel_h or rel_m or rel_s:
        total_s = (int(rel_h.group(1)) * 3600 if rel_h else 0) + (int(rel_m.group(1)) * 60 if rel_m else 0) + (int(rel_s.group(1)) if rel_s else 0)
        if total_s > 0:
            target_dt = now + timedelta(seconds=total_s)
            task = re.sub(r"^(?:nhắc\s+(?:tôi|anh|em|mình)|đặt\s+nhắc\s+việc|hẹn\s+nhắc)\s*", "", text, flags=re.I)
            task = re.sub(r"\bsau\s+\d+\s*(?:giờ|tiếng|phút|giây)(?:\s+nữa)?", "", task, flags=re.I).strip(" ,.:;!?-")
            return target_dt.timestamp(), task or "Đến giờ chủ nhân hẹn rồi"

    # Absolute: "5 giờ 30 chiều", "5 giờ rưỡi tối", "8 giờ sáng", "17 giờ"
    abs_m = re.search(
        r"(?:lúc\s+|vào\s+)?(\d{1,2})\s*(?:giờ|h|:)\s*(?:(rưỡi)|(\d{1,2})\s*(?:phút)?)?\s*(sáng|trưa|chiều|tối|đêm)?",
        low,
    )
    if abs_m:
        hour = int(abs_m.group(1))
        minute = 30 if abs_m.group(2) else (int(abs_m.group(3)) if abs_m.group(3) else 0)
        period = (abs_m.group(4) or "").strip()
        if period in ("chiều", "tối", "đêm") and 1 <= hour <= 11:
            hour += 12
        elif period == "trưa" and 1 <= hour <= 4:
            hour += 12
        elif period == "sáng" and hour == 12:
            hour = 0
        if 0 <= hour <= 23 and 0 <= minute <= 59:
            target_dt = now.replace(hour=hour, minute=minute, second=0, microsecond=0)
            if "ngày mai" in low or target_dt <= now:
                target_dt += timedelta(days=1)
            task = re.sub(r"^(?:nhắc\s+(?:tôi|anh|em|mình)|đặt\s+nhắc\s+việc|hẹn\s+nhắc)\s*", "", text, flags=re.I)
            task = re.sub(
                r"(?:lúc\s+|vào\s+)?\d{1,2}\s*(?:giờ|h|:)\s*(?:rưỡi|\d{1,2}\s*(?:phút)?)?\s*(?:sáng|trưa|chiều|tối|đêm)?(?:\s+(?:hôm\s+nay|ngày\s+mai|nay))?",
                "",
                task,
                count=1,
                flags=re.I,
            ).strip(" ,.:;!?-")
            return target_dt.timestamp(), task or "Đến giờ hẹn rồi"
    return None


def schedule_pc_reminder(trigger_ts: float, task: str) -> str:
    dt = datetime.fromtimestamp(trigger_ts)
    hhmm = dt.strftime("%H:%M")
    store = _load_jarvis_store()
    rems = [r for r in store["reminders"] if not r.get("done") and r.get("trigger_ts", 0) > time.time() - 60]
    rems.append({
        "id": int(time.time() * 1000) % 100000000,
        "trigger_ts": float(trigger_ts),
        "hhmm": hhmm,
        "task": (task or "Nhắc việc").strip()[:200],
        "done": False,
    })
    rems.sort(key=lambda x: x["trigger_ts"])
    store["reminders"] = rems[:40]
    _save_jarvis_store(store)
    sync_pc_store_with_cloud(async_bg=True)
    return hhmm


def get_today_pc_reminders_summary() -> str:
    store = _load_jarvis_store()
    now = time.time()
    end_of_day = datetime.now().replace(hour=23, minute=59, second=59).timestamp()
    due_today = [r for r in store["reminders"] if not r.get("done") and now - 30 <= r.get("trigger_ts", 0) <= end_of_day]
    if not due_today:
        return ""
    return "; ".join(f"lúc {r['hhmm']} {r['task']}" for r in due_today[:5])


def capture_pc_screen_jpeg_b64() -> str:
    """Capture Windows primary desktop cleanly via native .NET System.Drawing (zero pip deps!) -> JPEG Base64."""
    tmp_jpg = CACHE_DIR / f"screen_{int(time.time() * 1000)}.jpg"
    ps_script = (
        "Add-Type -AssemblyName System.Windows.Forms,System.Drawing; "
        "$b = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds; "
        "$bmp = New-Object System.Drawing.Bitmap($b.Width, $b.Height); "
        "$g = [System.Drawing.Graphics]::FromImage($bmp); "
        "$g.CopyFromScreen($b.Location, [System.Drawing.Point]::Empty, $b.Size); "
        "$maxW = 1280; "
        "if ($bmp.Width -gt $maxW) { "
        "  $newH = [int]($bmp.Height * ($maxW / $bmp.Width)); "
        "  $scaled = New-Object System.Drawing.Bitmap($maxW, $newH); "
        "  $sg = [System.Drawing.Graphics]::FromImage($scaled); "
        "  $sg.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::HighQualityBicubic; "
        "  $sg.DrawImage($bmp, 0, 0, $maxW, $newH); "
        "  $sg.Dispose(); $bmp.Dispose(); $bmp = $scaled; "
        "} "
        f"$bmp.Save('{str(tmp_jpg)}', [System.Drawing.Imaging.ImageFormat]::Jpeg); "
        "$g.Dispose(); $bmp.Dispose();"
    )
    try:
        cf = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        subprocess.run(
            ["powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command", ps_script],
            creationflags=cf,
            timeout=8,
            check=True,
        )
        if tmp_jpg.exists() and tmp_jpg.stat().st_size > 1000:
            return base64.b64encode(tmp_jpg.read_bytes()).decode("ascii")
    except Exception as e:
        log(f"PC screen capture warning: {e}")
    finally:
        try:
            tmp_jpg.unlink(missing_ok=True)
        except Exception:
            pass
    return ""


def analyze_pc_screen_with_gemini(user_prompt: str) -> str:
    """Capture PC desktop screen and ask Gemini Multimodal Vision to solve/translate/explain it."""
    api_key = (Config.GEMINI_API_KEY or "").strip()
    if not api_key:
        return "Em chưa có khóa Gemini API nên chưa nhìn màn hình được chủ nhân ơi."
    b64 = capture_pc_screen_jpeg_b64()
    if not b64:
        return "Em chưa chụp được ảnh màn hình lúc này, chủ nhân thử lại giúp em nhé!"

    sys_guide = (
        "Bạn là Mipu — trợ lý AI giọng nữ tiếng Việt siêu dễ thương, thông minh và chính xác. "
        "Hãy nhìn thật kỹ ảnh chụp màn hình máy tính này và trả lời thẳng yêu cầu của chủ nhân bằng văn nói tiếng Việt tự nhiên, "
        "ngắn gọn trong 3 đến 5 câu, KHÔNG dùng markdown hay ký tự đặc biệt. "
        "Nếu có bài tập hãy giải và đọc đáp án chính xác; nếu là tiếng Anh hãy dịch dễ hiểu; cuối câu hỏi lại 1 câu thật dễ thương."
    )
    payload = {
        "systemInstruction": {"parts": [{"text": sys_guide}]},
        "contents": [{
            "role": "user",
            "parts": [
                {"text": user_prompt or "Nhìn màn hình và giải thích ngắn gọn những gì đang hiển thị giúp tôi."},
                {"inlineData": {"mimeType": "image/jpeg", "data": b64}},
            ],
        }],
        "generationConfig": {"maxOutputTokens": 320, "temperature": 0.4},
    }
    for model in ("gemini-flash-latest", "gemini-flash-lite-latest"):
        try:
            r = _HTTP_SESSION.post(
                f"https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent?key={api_key}",
                json=payload,
                timeout=18,
            )
            if r.status_code == 200:
                parts = (((r.json().get("candidates") or [{}])[0].get("content") or {}).get("parts") or [])
                txt = "".join(p.get("text", "") for p in parts).strip()
                if txt:
                    return txt
        except Exception as e:
            log(f"PC Vision warning ({model}): {e}")
    return "Mạng Vision đang hơi chậm một chút, chủ nhân thử lại giúp em sau vài giây nha!"


def fetch_vn_top_headlines(limit: int = 2) -> list[str]:
    out = []
    try:
        r = _SIRI_SESSION.get(
            "https://news.google.com/rss?hl=vi&gl=VN&ceid=VN:vi",
            headers={"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64)"},
            timeout=5,
        )
        if r.status_code == 200:
            for item_xml in re.findall(r"<item>([\s\S]*?)</item>", r.text)[:limit]:
                m_t = re.search(r"<title>(?:<!\[CDATA\[)?(.*?)(?:\]\]>)?</title>", item_xml)
                if m_t:
                    title = re.sub(r"\s*-\s*[^-]+$", "", m_t.group(1))
                    title = re.sub(r"<[^>]+>", "", title).replace("&quot;", "").replace("&amp;", "&").strip()
                    if len(title) >= 10:
                        out.append(title[:110])
    except Exception:
        pass
    return out


def build_pc_morning_briefing() -> str:
    parts = []
    loc = get_current_pc_location(force_refresh=False)
    snap = fetch_live_pc_weather_snapshot(loc)
    if snap:
        rain_tip = f"Khả năng mưa {snap['rain']} phần trăm nên ra ngoài nhớ mang áo mưa nha." if snap["rain"] >= 55 else f"Trời {snap['desc']}, khá dễ chịu."
        parts.append(f"Tại {snap['label']}, nhiệt độ đang là {snap['temp_spoken']}. {rain_tip}")

    rem_sum = get_today_pc_reminders_summary()
    if rem_sum:
        parts.append(f"Lịch nhắc việc hôm nay của chủ nhân gồm: {rem_sum}.")
    else:
        parts.append("Hôm nay chủ nhân chưa có lịch nhắc việc gấp nào.")

    news = fetch_vn_top_headlines(2)
    if news:
        parts.append(f"Điểm nhanh tin nổi bật hôm nay: {'. Và tin thứ hai: '.join(news)}.")

    return " ".join(parts) + " Chúc chủ nhân một ngày thật rực rỡ nha, chủ nhân muốn em mở nhạc hay đặt thêm nhắc việc gì không nè?"


def get_pc_battery_status() -> str:
    try:
        cf = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        out = subprocess.check_output(
            [
                "powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command",
                "$b = Get-CimInstance Win32_Battery -ErrorAction SilentlyContinue | Select-Object -First 1; "
                "if ($b) { Write-Output \"$($b.EstimatedChargeRemaining)|$($b.BatteryStatus)\" } else { Write-Output 'DESKTOP' }",
            ],
            stderr=subprocess.DEVNULL,
            creationflags=cf,
            timeout=5,
        ).decode("utf-8", errors="ignore").strip()
        if out == "DESKTOP" or "|" not in out:
            return "Máy tính của chủ nhân đang cắm nguồn trực tiếp không dùng pin ạ."
        pct_s, st_s = out.split("|", 1)
        pct = int(pct_s.strip())
        charging = st_s.strip() in ("2", "6", "7", "8", "9")
        status_txt = "đang cắm sạc" if charging else "không cắm sạc"
        warn = " Pin hơi yếu rồi đó, chủ nhân cắm sạc sớm nha!" if (pct <= 15 and not charging) else ""
        return f"Pin laptop hiện còn {pct} phần trăm và {status_txt} nè!{warn} Chủ nhân cần em kiểm tra gì nữa không?"
    except Exception:
        return "Em chưa đọc được phần trăm pin lúc này chủ nhân ơi."


def handle_pc_interpreter_turn(heard: str, mode: str, stream_speak: bool = True) -> str:
    """2-Way Live Vietnamese <-> English Interpreter or English Speaking Tutor on PC."""
    provider = get_ai_provider("gemini")
    if mode == "vi_en":
        sys_p = (
            "You are a fast 2-way Vietnamese <-> English live voice interpreter. "
            "If the input is Vietnamese, translate naturally into English (lang='en'). "
            "If the input is English, translate naturally into Vietnamese (lang='vi'). "
            "Respond ONLY with raw JSON: {\"lang\":\"en\" or \"vi\", \"translation\":\"...\"}. No extra words."
        )
        try:
            parts = list(provider.stream_generate([{"role": "user", "content": heard}], system_prompt=sys_p, model=Config.DEFAULT_AI_MODEL, max_tokens=150, temperature=0.25))
            raw_out = "".join(parts).strip()
            m_json = re.search(r"\{[\s\S]*\}", raw_out)
            obj = json.loads(m_json.group(0)) if m_json else {}
            lang = (obj.get("lang") or "en").strip().lower()
            trans = (obj.get("translation") or raw_out).strip()
            if stream_speak and trans:
                speak_female_lang(trans, tl=("en" if lang.startswith("en") else "vi"))
                return ""
            return trans
        except Exception as e:
            log(f"Interpreter warning: {e}")
            return "Em chưa dịch kịp câu vừa rồi, chủ nhân nói lại giúp em nha!"

    # English Speaking Tutor ("en_tutor")
    sys_p = (
        "You are Mipu, a friendly encouraging English speaking tutor for a Vietnamese learner. "
        "Reply ONLY with raw JSON: {\"english\":\"1-2 natural short English sentences replying and asking a follow-up question\", "
        "\"tip_vi\":\"1 short cute Vietnamese tip or encouragement (under 18 words)\"}."
    )
    try:
        parts = list(provider.stream_generate([{"role": "user", "content": heard}], system_prompt=sys_p, model=Config.DEFAULT_AI_MODEL, max_tokens=180, temperature=0.6))
        raw_out = "".join(parts).strip()
        m_json = re.search(r"\{[\s\S]*\}", raw_out)
        obj = json.loads(m_json.group(0)) if m_json else {}
        eng = (obj.get("english") or raw_out).strip()
        tip = (obj.get("tip_vi") or "").strip()
        if stream_speak:
            if eng:
                speak_female_lang(eng, tl="en")
            if tip:
                speak_female(tip)
            return ""
        return f"{eng} ({tip})" if tip else eng
    except Exception as e:
        log(f"English tutor warning: {e}")
        return "Em chưa nghe rõ câu tiếng Anh vừa rồi, chủ nhân thử nói lại với em nha!"


# ==============================================================================
# MIPU v4.0.0 PC ENGINES: Sleep Sounds + Lecture Recorder + Windows Dictation
# + Interactive Voice Games + Apple-Style Handoff (Open on PC & Screenshot -> Phone)
# ==============================================================================
def _pc_quick_gemini(prompt: str, max_tokens: int = 200, temperature: float = 0.4) -> str:
    try:
        provider = get_ai_provider("gemini")
        parts = list(provider.stream_generate(
            [{"role": "user", "content": prompt}],
            system_prompt="",
            model=Config.DEFAULT_AI_MODEL,
            max_tokens=max_tokens,
            temperature=temperature,
        ))
        return "".join(parts).strip()
    except Exception:
        return ""


class PCSleepSoundPlayer:
    """100% offline procedural Rain / Ocean Waves / Fireplace ambient sound engine with smooth 10s fade-out timer!"""

    def __init__(self):
        self._stop_ev = threading.Event()
        self._thread: threading.Thread | None = None

    def is_playing(self) -> bool:
        return self._thread is not None and self._thread.is_alive() and not self._stop_ev.is_set()

    def stop_silent(self):
        self._stop_ev.set()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=1.0)
        self._thread = None

    def stop(self) -> str:
        was = self.is_playing()
        self.stop_silent()
        return "Dạ em đã tắt âm thanh ru ngủ cho chủ nhân rồi ạ!" if was else "Hiện em không có bật âm thanh ru ngủ nào ạ."

    def start(self, kind_raw: str, minutes: int = 30) -> str:
        self.stop_silent()
        mins = max(1, min(240, int(minutes or 30)))
        low = (kind_raw or "").lower()
        kind = "ocean" if ("sóng" in low or "biển" in low) else ("fire" if ("lửa" in low or "củi" in low) else "rain")
        label = "tiếng sóng biển vỗ êm ái" if kind == "ocean" else ("tiếng lửa trại ấm áp" if kind == "fire" else "tiếng mưa rơi tí tách")
        self._stop_ev.clear()

        def _play():
            sr = 22050
            chunk = 2048
            end_ts = time.time() + mins * 60.0
            b = np.zeros(7, dtype=np.float64)
            brown = 0.0
            sample_idx = 0
            try:
                with sd.OutputStream(samplerate=sr, channels=1, dtype="float32", blocksize=chunk) as out:
                    while not self._stop_ev.is_set():
                        rem = end_ts - time.time()
                        if rem <= 0:
                            break
                        fade_in = min(1.0, sample_idx / (sr * 2.0))
                        fade_out = min(1.0, rem / 10.0) if rem < 10.0 else 1.0
                        env = float(fade_in * fade_out)
                        white = np.random.uniform(-1.0, 1.0, chunk)
                        buf = np.empty(chunk, dtype=np.float32)
                        t_arr = (np.arange(chunk, dtype=np.float64) + sample_idx) / sr
                        if kind == "ocean":
                            for i in range(chunk):
                                brown = (brown + 0.025 * white[i]) / 1.025
                                buf[i] = brown
                            swell = 0.35 + 0.65 * (0.5 + 0.5 * np.sin(2.0 * np.pi * 0.108 * t_arr))
                            buf = (buf * 2.4 * swell * env * 0.45).astype(np.float32)
                        elif kind == "fire":
                            for i in range(chunk):
                                brown = (brown + 0.032 * white[i]) / 1.032
                                buf[i] = brown
                            crackle = np.where(np.random.randint(0, 1800, chunk) == 0, np.random.uniform(-0.35, 0.35, chunk), 0.0)
                            buf = ((buf * 1.9 + crackle) * env * 0.45).astype(np.float32)
                        else:
                            for i in range(chunk):
                                w = white[i]
                                b[0] = 0.99886 * b[0] + w * 0.0555179
                                b[1] = 0.99332 * b[1] + w * 0.0750759
                                b[2] = 0.96900 * b[2] + w * 0.1538520
                                b[3] = 0.86650 * b[3] + w * 0.3104856
                                b[4] = 0.55000 * b[4] + w * 0.5329522
                                b[5] = -0.7616 * b[5] - w * 0.0168980
                                pink = (b[0] + b[1] + b[2] + b[3] + b[4] + b[5] + b[6] + w * 0.5362) * 0.045
                                b[6] = w * 0.115926
                                buf[i] = pink
                            breeze = 0.88 + 0.12 * np.sin(2.0 * np.pi * 0.07 * t_arr)
                            buf = (buf * breeze * env * 0.55).astype(np.float32)
                        sample_idx += chunk
                        out.write(np.clip(buf, -0.85, 0.85).reshape(-1, 1))
            except Exception as e:
                log(f"PC sleep sound warning: {e}")

        self._thread = threading.Thread(target=_play, daemon=True)
        self._thread.start()
        return f"Em đã bật {label} ru ngủ cho chủ nhân rồi nè, âm thanh sẽ êm ái tự tắt sau {mins} phút ạ!"


_PC_SLEEP_PLAYER = PCSleepSoundPlayer()


class PCMeetingRecorder:
    """Continuous Lecture / Meeting Recorder on Windows PC with rolling STT & Gemini Summary saved to 3-way Notes!"""

    def __init__(self):
        self._stop_ev = threading.Event()
        self._thread: threading.Thread | None = None
        self._chunks: list[str] = []
        self._lock = threading.Lock()
        self._topic = "Cuộc họp"
        self._started = 0.0
        self._rec = sr.Recognizer()

    def is_recording(self) -> bool:
        return self._thread is not None and self._thread.is_alive() and not self._stop_ev.is_set()

    def start(self, topic: str = "Bài giảng / Cuộc họp"):
        if self.is_recording():
            return
        self._topic = (topic or "Bài giảng / Cuộc họp").strip()
        with self._lock:
            self._chunks.clear()
        self._started = time.time()
        self._stop_ev.clear()
        log(f"🔴 Bắt đầu ghi âm PC: {self._topic}")

        def _stt_bytes(pcm_bytes: bytes):
            try:
                audio = sr.AudioData(pcm_bytes, SAMPLE_RATE, 2)
                txt = self._rec.recognize_google(audio, language="vi-VN")
                txt = (txt or "").strip()
                if txt:
                    stop_m = re.search(r"(?:mipu\s+(?:ơi\s+)?(?:dừng|kết\s+thúc|tắt)\s+ghi\s+âm|(?:dừng|kết\s+thúc)\s+ghi\s+âm\s+(?:và\s+)?tóm\s+tắt)", txt, re.I)
                    if stop_m:
                        cleaned = re.sub(stop_m.re, "", txt).strip(" ,.")
                        if len(cleaned) >= 4:
                            with self._lock:
                                self._chunks.append(cleaned)
                        threading.Thread(target=self._voice_stop_and_speak, daemon=True).start()
                        return
                    with self._lock:
                        self._chunks.append(txt)
                    log(f"📝 [Ghi âm PC]: {txt}")
            except Exception:
                pass

        def _rec_loop():
            buf_blocks = []
            sec_acc = 0.0
            peak = 0.0
            try:
                with sd.InputStream(samplerate=SAMPLE_RATE, channels=1, dtype="float32", blocksize=BLOCK_SIZE) as stream:
                    while not self._stop_ev.is_set():
                        data, _ = stream.read(BLOCK_SIZE)
                        mono = data[:, 0] - float(np.mean(data[:, 0]))
                        rms = float(np.sqrt(np.mean(np.square(mono))))
                        if rms > peak:
                            peak = rms
                        buf_blocks.append(mono.copy())
                        sec_acc += BLOCK_DURATION
                        if sec_acc >= 14.0:
                            if peak > 0.0020 and buf_blocks:
                                pcm = np.clip(np.concatenate(buf_blocks) * 32767.0, -32768, 32767).astype(np.int16).tobytes()
                                _STT_EXECUTOR.submit(_stt_bytes, pcm)
                            buf_blocks = []
                            sec_acc = 0.0
                            peak = 0.0
                if peak > 0.0018 and buf_blocks:
                    pcm = np.clip(np.concatenate(buf_blocks) * 32767.0, -32768, 32767).astype(np.int16).tobytes()
                    _stt_bytes(pcm)
            except Exception as e:
                log(f"PC meeting recorder warning: {e}")

        self._thread = threading.Thread(target=_rec_loop, daemon=True)
        self._thread.start()

    def _voice_stop_and_speak(self):
        rep = self.stop_and_summarize()
        with _SPEECH_BG_LOCK:
            play_chime(587, 880, 60, 80)
            speak_female(rep)

    def stop_and_summarize(self) -> str:
        if not self.is_recording():
            return "Hiện em chưa bật ghi âm bài giảng hay cuộc họp nào ạ."
        self._stop_ev.set()
        if self._thread:
            self._thread.join(timeout=3.5)
        self._thread = None
        time.sleep(0.5)
        with self._lock:
            full_txt = ". ".join(self._chunks).strip()
        if len(full_txt) < 10:
            return "Em đã dừng ghi âm nhưng chưa thu được đủ lời nói rõ ràng để tóm tắt ạ."
        prompt = (
            f"Hãy tóm tắt nội dung ghi âm \"{self._topic}\" sau đây thành văn nói tiếng Việt thật súc tích (tối đa 4 câu, KHÔNG markdown): "
            f"nêu rõ các ý chính quan trọng nhất và danh sách việc cần làm.\nNội dung:\n{full_txt[:4500]}"
        )
        summary = _pc_quick_gemini(prompt, max_tokens=260, temperature=0.35) or f"Nội dung chính: {full_txt[:260]}"
        add_pc_note(f"Tóm tắt {self._topic}: {summary}")
        return f"Em đã dừng ghi âm {self._topic} và lưu bản tóm tắt đồng bộ 3 thiết bị rồi nè! Tóm tắt chính như sau: {summary}"


_PC_MEETING_RECORDER = PCMeetingRecorder()


def type_vietnamese_at_cursor(spoken_text: str) -> str:
    """Windows Voice Dictation: types 100% accented Vietnamese directly into Word, Zalo PC, Facebook, Chrome via UTF-16LE Clipboard + Ctrl+V!"""
    raw = (spoken_text or "").strip()
    if not raw:
        return ""
    low = raw.lower()
    user32 = ctypes.windll.user32
    KEYEVENTF_KEYUP = 0x0002
    VK_CONTROL = 0x11

    if re.search(r"^(?:xóa\s+(?:dòng|câu|chữ)\s+vừa\s+rồi|hoàn\s+tác|undo)$", low):
        user32.keybd_event(VK_CONTROL, 0, 0, 0)
        user32.keybd_event(0x5A, 0, 0, 0)  # Ctrl+Z
        time.sleep(0.03)
        user32.keybd_event(0x5A, 0, KEYEVENTF_KEYUP, 0)
        user32.keybd_event(VK_CONTROL, 0, KEYEVENTF_KEYUP, 0)
        return "Đã hoàn tác!"

    if re.search(r"^(?:xuống\s+dòng|enter|gửi\s+đi)$", low):
        user32.keybd_event(0x0D, 0, 0, 0)  # VK_RETURN
        time.sleep(0.02)
        user32.keybd_event(0x0D, 0, KEYEVENTF_KEYUP, 0)
        return "Xuống dòng!"

    # Natural Vietnamese voice punctuation substitutions
    text = re.sub(r"\s*xuống\s+dòng\s*", "\r\n", raw, flags=re.I)
    text = re.sub(r"\s*dấu\s+chấm\s*", ". ", text, flags=re.I)
    text = re.sub(r"\s*dấu\s+phẩy\s*", ", ", text, flags=re.I)
    text = re.sub(r"\s*dấu\s+hỏi\s*", "? ", text, flags=re.I)
    text = re.sub(r"\s*dấu\s+chấm\s+than\s*", "! ", text, flags=re.I)
    if not text.endswith(("\n", " ", ".", ",", "?", "!")):
        text = text + " "

    try:
        cf = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        subprocess.run(["clip"], input=text.encode("utf-16le"), creationflags=cf, timeout=2, check=True)
        time.sleep(0.04)
        user32.keybd_event(VK_CONTROL, 0, 0, 0)
        user32.keybd_event(0x56, 0, 0, 0)  # Ctrl+V
        time.sleep(0.03)
        user32.keybd_event(0x56, 0, KEYEVENTF_KEYUP, 0)
        user32.keybd_event(VK_CONTROL, 0, KEYEVENTF_KEYUP, 0)
        log(f"[✍️ Gõ văn bản PC]: {text.strip()}")
        return text.strip()
    except Exception as e:
        log(f"Dictation paste warning: {e}")
        return ""


class PCVoiceGames:
    """Interactive Voice Games on Windows PC (Word Chain / Riddles / Knowledge Quiz with live score!)."""

    def __init__(self):
        self.mode: str | None = None  # None | "word_chain" | "riddle" | "quiz"
        self.score = 0
        self.rounds = 0
        self.last_word = ""
        self.used: set[str] = set()
        self.cur_q = ""
        self.cur_a = ""
        self.cur_hint = ""
        self.quiz_topic = "kiến thức tổng hợp"
        self.bank = [
            "hoa hồng", "hồng hào", "hào quang", "quang hợp", "hợp tác", "tác phẩm", "phẩm chất", "chất lượng",
            "lượng giác", "giác quan", "quan tâm", "tâm trạng", "trạng thái", "thái độ", "độ cao", "cao nguyên",
            "nguyên tắc", "tắc đường", "đường phố", "phố cổ", "cổ tích", "tích cực", "cực kỳ", "kỳ diệu",
            "mùa xuân", "xuân xanh", "xanh lá", "lá cây", "cây cối", "mặt trời", "trời xanh", "sóng biển",
            "biển cả", "cả nhà", "nhà cửa", "cửa sổ", "sổ tay", "tay lái", "lái xe", "xe máy", "máy tính",
            "tính toán", "toán học", "học sinh", "sinh viên", "đồng hồ", "hồ nước", "nước ngọt", "ngọt ngào",
        ]

    @staticmethod
    def _strip_accents(s: str) -> str:
        import unicodedata
        n = unicodedata.normalize("NFD", (s or "").lower())
        return "".join(c for c in n if unicodedata.category(c) != "Mn").replace("đ", "d").strip()

    def is_playing(self) -> bool:
        return self.mode is not None

    def stop(self) -> str:
        if not self.mode:
            return "Hiện mình chưa chơi trò nào ạ."
        s, r = self.score, self.rounds
        self.mode = None
        return f"Kết thúc trò chơi rồi nè! Tổng điểm của chủ nhân là {s} điểm sau {r} lượt, chơi đỉnh quá luôn! Lần sau rảnh chơi tiếp với em nha."

    def start_word_chain(self) -> str:
        self.mode = "word_chain"
        self.score, self.rounds, self.used = 0, 0, set()
        self.last_word = random.choice(["hoa hồng", "mặt trời", "sóng biển", "đồng hồ", "mùa xuân", "máy tính"])
        self.used.add(self._strip_accents(self.last_word))
        need = self.last_word.split()[-1]
        return f"Chơi nối từ luôn nè! Em đi trước nha: \"{self.last_word}\". Tới lượt chủ nhân nối từ bắt đầu bằng chữ \"{need}\" đi ạ! Muốn nghỉ cứ nói Dừng chơi nhé."

    def start_riddle(self) -> str:
        self.mode, self.score, self.rounds = "riddle", 0, 0
        return "Chơi đố vui hại não nha! " + self._next_riddle()

    def start_quiz(self, topic: str) -> str:
        self.mode, self.score, self.rounds = "quiz", 0, 0
        self.quiz_topic = (topic or "kiến thức tổng hợp").strip()
        return f"Bắt đầu hỏi trắc nghiệm chủ đề {self.quiz_topic} nha chủ nhân! " + self._next_quiz()

    def _next_riddle(self) -> str:
        raw = _pc_quick_gemini("Tạo 1 câu đố vui hại não hoặc đố mẹo tiếng Việt hài hước, dưới 25 từ. CHỈ trả về JSON: {\"q\":\"câu đố\",\"a\":\"đáp án ngắn\",\"hint\":\"gợi ý ngắn\"}.")
        m = re.search(r"\{[\s\S]*\}", raw)
        obj = json.loads(m.group(0)) if m else {}
        self.cur_q = (obj.get("q") or "Cái gì càng rửa thì càng bẩn?").strip()
        self.cur_a = (obj.get("a") or "Nước").strip()
        self.cur_hint = (obj.get("hint") or "Thứ mình dùng để rửa tay rửa mặt mỗi ngày á!").strip()
        return f"Câu đố nè: {self.cur_q} Chủ nhân đoán xem là gì?"

    def _next_quiz(self) -> str:
        raw = _pc_quick_gemini(f"Tạo 1 câu hỏi trắc nghiệm ngắn về chủ đề \"{self.quiz_topic}\" có 3 đáp án A, B, C (dưới 35 từ, dễ đọc). CHỈ trả về JSON: {{\"q\":\"câu hỏi kèm A B C\",\"a\":\"A hoặc B hoặc C kèm đáp án\",\"explain\":\"giải thích 1 câu ngắn\"}}.")
        m = re.search(r"\{[\s\S]*\}", raw)
        obj = json.loads(m.group(0)) if m else {}
        self.cur_q = (obj.get("q") or "Từ tiếng Anh nào có nghĩa là kiên nhẫn: A là Patient, B là Present, hay C là Parent?").strip()
        self.cur_a = (obj.get("a") or "A. Patient").strip()
        self.cur_hint = (obj.get("explain") or "Patient nghĩa là kiên nhẫn đó chủ nhân.").strip()
        return f"Câu hỏi số {self.rounds + 1}: {self.cur_q}"

    def handle_turn(self, text: str) -> str:
        low = (text or "").lower().strip()
        if re.search(r"(dừng\s+chơi|nghỉ\s+chơi|thoát\s+trò\s+chơi|thôi\s+không\s+chơi|kết\s+thúc\s+trò\s+chơi)", low):
            return self.stop()
        if self.mode == "word_chain":
            clean = text.strip(" ,.:;!?-")
            words = clean.split()
            need = self.last_word.split()[-1]
            if len(words) < 2 or len(words) > 4:
                return f"Chủ nhân đọc một từ ghép 2 tiếng bắt đầu bằng chữ \"{need}\" nha!"
            if self._strip_accents(words[0]) != self._strip_accents(need):
                return f"Úi chưa khớp rồi nè! Từ của em là \"{self.last_word}\", chủ nhân nối bắt đầu bằng chữ \"{need}\" thử lại nha!"
            norm = self._strip_accents(clean)
            if norm in self.used:
                return f"Từ \"{clean}\" dùng rồi nha chủ nhân! Nghĩ từ khác bắt đầu bằng \"{need}\" đi nè."
            self.used.add(norm)
            self.score += 10
            self.rounds += 1
            u_last = words[-1].lower()
            cand = next((w for w in self.bank if self._strip_accents(w) not in self.used and self._strip_accents(w.split()[0]) == self._strip_accents(u_last)), None)
            if not cand:
                ai_w = _pc_quick_gemini(f"Đang chơi nối từ tiếng Việt. Người chơi vừa nối \"{clean}\". Trả lời CHỈ MỘT từ ghép tiếng Việt 2 tiếng bắt đầu bằng \"{u_last}\". Không giải thích.", max_tokens=20)
                ai_w = " ".join(re.sub(r"[\"'.,!?\n]", " ", ai_w).split()[:2]).lower()
                if len(ai_w.split()) == 2 and self._strip_accents(ai_w.split()[0]) == self._strip_accents(u_last) and self._strip_accents(ai_w) not in self.used:
                    cand = ai_w
            if not cand:
                self.score += 20
                saved = self.score
                re_msg = self.start_word_chain()
                self.score = saved
                return f"Ái chà em bí từ bắt đầu bằng \"{u_last}\" rồi, chủ nhân thắng được cộng 20 điểm thành {self.score} điểm! Chơi ván mới nha: {re_msg}"
            self.used.add(self._strip_accents(cand))
            self.last_word = cand
            return f"Chuẩn luôn, cộng 10 điểm thành {self.score} điểm! Em nối tiếp: \"{cand}\". Tới lượt chủ nhân nối bằng chữ \"{cand.split()[-1]}\" nè!"

        if self.mode == "riddle":
            if re.search(r"(gợi\s+ý|mách\s+nhỏ|khó\s+quá)", low):
                return f"Gợi ý nhỏ cho chủ nhân nè: {self.cur_hint}. Chủ nhân đoán lại xem!"
            if re.search(r"(bỏ\s+qua|đáp\s+án|chịu\s+thua|không\s+biết)", low):
                self.rounds += 1
                ans = self.cur_a
                return f"Hí hí đáp án là \"{ans}\" đó chủ nhân! Điểm hiện tại {self.score} điểm. {self._next_riddle()}"
            ok = self._strip_accents(self.cur_a) in self._strip_accents(low)
            if not ok:
                jr = _pc_quick_gemini(f"Câu đố: \"{self.cur_q}\". Đáp án: \"{self.cur_a}\". Trả lời của người chơi: \"{text}\". Có đúng không? CHỈ trả về JSON: {{\"correct\":true/false}}.")
                m = re.search(r"\{[\s\S]*\}", jr)
                ok = bool((json.loads(m.group(0)) if m else {}).get("correct", False))
            self.rounds += 1
            ans = self.cur_a
            if ok:
                self.score += 10
                return f"Đỉnh quá chủ nhân ơi, đúng là \"{ans}\" luôn! Cộng 10 điểm thành {self.score} điểm rồi nè. {self._next_riddle()}"
            return f"Gần đúng rồi á! Đáp án là \"{ans}\" nè. Điểm hiện tại {self.score} điểm. {self._next_riddle()}"

        if self.mode == "quiz":
            if re.search(r"(bỏ\s+qua|đáp\s+án|không\s+biết)", low):
                self.rounds += 1
                ans, exp = self.cur_a, self.cur_hint
                return f"Đáp án đúng là {ans} nha! {exp} Điểm hiện tại {self.score} điểm. {self._next_quiz()}"
            letter = (self.cur_a.strip()[:1] or "a").lower()
            ok = bool(re.search(rf"\b{letter}\b", low)) or (self._strip_accents(self.cur_a) in self._strip_accents(low))
            self.rounds += 1
            ans, exp = self.cur_a, self.cur_hint
            if ok:
                self.score += 10
                return f"Chính xác luôn, cộng 10 điểm thành {self.score} điểm! {exp} {self._next_quiz()}"
            return f"Chưa trúng câu này rồi nè, đáp án đúng là {ans} ạ! {exp} Điểm hiện tại {self.score} điểm. {self._next_quiz()}"
        return ""


_PC_VOICE_GAMES = PCVoiceGames()


def _clean_remote_pc_cmd(raw_cmd: str) -> str:
    """Strip redundant 'trên máy tính' from phone-relayed commands while preserving power commands ('tắt máy tính')."""
    c = (raw_cmd or "").strip()
    low = c.lower()
    if re.search(r"(tắt\s+m[áấ]y|khởi\s+động\s+lại|ngủ|sleep|b[ậặ]t\s+m[áấ]y|đánh\s+thức|khóa\s+màn\s+hình|hủy\s+tắt)", low):
        return c
    cleaned = re.sub(r"\s+(?:trên|ở|của|cho)?\s*(?:máy\s+tính|laptop|\bpc\b)(?:\s+(?:giúp\s+tôi|cho\s+tôi|đi|nhé|nha))?$", "", c, flags=re.I).strip()
    return cleaned or c


def _handle_handoff_command(raw_cmd: str) -> bool:
    """Handle Apple-style Handoff commands sent from Phone -> PC (Open video/URL OR Send PC Screenshot back to Phone)."""
    if raw_cmd == "__HANDOFF_SCREENSHOT__":
        log("[📸 Handoff] Điện thoại yêu cầu chụp màn hình PC gửi về...")
        b64 = capture_pc_screen_jpeg_b64()
        if b64:
            try:
                _SIRI_SESSION.post(
                    f"{CLOUD_NEXORA_URL}/api/siri/handoff/screenshot",
                    json={"token": _DEVICE_SYNC_TOKEN, "image_b64": b64},
                    timeout=12,
                )
                log("[📸 Handoff] Đã tải ảnh chụp màn hình PC lên Cloud cho Điện thoại!")
                with _SPEECH_BG_LOCK:
                    play_chime(659, 988, 55, 70)
                    speak_female("Em vừa chụp màn hình máy tính gửi về điện thoại cho chủ nhân xem rồi ạ!", allow_barge_in=False)
            except Exception as e:
                log(f"Handoff screenshot upload warning: {e}")
        return True

    if raw_cmd.startswith("__HANDOFF_OPEN__|"):
        parts = raw_cmd.split("|", 2)
        kind = parts[1] if len(parts) > 1 else "search"
        payload = (parts[2] if len(parts) > 2 else "").strip()
        if payload:
            log(f"[🚀 Handoff ĐT -> PC]: [{kind}] {payload}")
            if kind == "url" and payload.startswith(("http://", "https://")):
                webbrowser.open(payload)
            elif kind == "youtube":
                open_youtube_video_directly(payload)
            elif kind == "tiktok":
                webbrowser.open("https://www.tiktok.com/search?q=" + urllib.parse.quote(payload))
            else:
                webbrowser.open("https://www.google.com/search?q=" + urllib.parse.quote(payload))
            with _SPEECH_BG_LOCK:
                play_chime(659, 988, 55, 75)
                speak_female("Em đã chuyển nội dung từ điện thoại mở lên màn hình lớn máy tính cho chủ nhân rồi nè!", allow_barge_in=False)
        return True
    return False


def _start_pc_jarvis_background_workers():
    """Start PC Timed Reminder Ticker (15s) + 3-Way Cloud Sync (45s) + Cross-Device Handoff & Relay Poller (3.5s)."""
    def _reminder_loop():
        sync_tick = 0
        while True:
            try:
                if sync_tick % 3 == 0:
                    sync_pc_store_with_cloud(async_bg=False)
                sync_tick += 1
                store = _load_jarvis_store()
                now = time.time()
                fired = []
                changed = False
                for rem in store["reminders"]:
                    if not rem.get("done") and rem.get("trigger_ts", 0) <= now:
                        rem["done"] = True
                        fired.append(rem)
                        changed = True
                if changed:
                    _save_jarvis_store(store)
                    sync_pc_store_with_cloud(async_bg=True)
                for rem in fired:
                    msg = f"Dạ chủ nhân ơi, đến giờ nhắc việc rồi nè: {rem.get('task', '')}!"
                    log(f"[Nhắc việc đến giờ]: {msg}")
                    with _SPEECH_BG_LOCK:
                        play_chime(659, 880, 90, 120)
                        speak_female(msg)
            except Exception as e:
                log(f"Reminder loop warning: {e}")
            time.sleep(15)

    def _cross_device_poll_loop():
        time.sleep(4)
        while True:
            try:
                r = _SIRI_SESSION.get(
                    f"{CLOUD_NEXORA_URL}/api/siri/device-cmd/poll",
                    params={"target": "pc", "token": _DEVICE_SYNC_TOKEN},
                    timeout=5,
                )
                if r.status_code == 200:
                    cmds = (r.json() or {}).get("commands") or []
                    for item in cmds:
                        raw_cmd = (item.get("command") or "").strip()
                        if not raw_cmd:
                            continue
                        if _handle_handoff_command(raw_cmd):
                            continue
                        exec_cmd = _clean_remote_pc_cmd(raw_cmd)
                        log(f"[💻 Lệnh từ Điện thoại -> Máy tính]: {raw_cmd} => {exec_cmd}")
                        with _SPEECH_BG_LOCK:
                            play_chime(659, 988, 60, 80)
                            reply = handle_command(exec_cmd, stream_speak=False)
                            if reply:
                                speak_female(reply)
            except Exception:
                pass
            time.sleep(3.5)

    threading.Thread(target=_reminder_loop, daemon=True).start()
    threading.Thread(target=_cross_device_poll_loop, daemon=True).start()


def handle_command(command: str, opener=None, media_ctrl=None, stream_speak: bool = False) -> str:
    reply = _handle_command_core(command, opener=opener, media_ctrl=media_ctrl, stream_speak=stream_speak)
    # Record local skill replies (time/date, weather, creator, media controls) into conversation memory
    # so follow-up turns like "Hôm nay là ngày gì" -> "là ngày lễ gì" preserve full context!
    if reply and not getattr(_handle_command_core, "_recorded_in_ai", False):
        _record_history(command, reply)
    return reply


def _handle_command_core(command: str, opener=None, media_ctrl=None, stream_speak: bool = False) -> str:
    _handle_command_core._recorded_in_ai = False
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

    # 0.85 BARGE-IN QUICK STOP, MIPU SLEEP ("ngừng lại"), WINDOWS VOICE DICTATION, VOICE GAMES, SLEEP SOUNDS, RECORDER, EXPENSES & GPS MAPS!
    global _INTERPRETER_MODE, _DICTATION_MODE
    if SLEEP_MIPU_RE.search(p):
        stop_speaking_now()
        _DICTATION_MODE = False
        _INTERPRETER_MODE = None
        if _PC_VOICE_GAMES.is_playing():
            _PC_VOICE_GAMES.mode = None
        return SLEEP_MIPU_REPLY

    if re.match(r"^(?:thôi\s+được\s+rồi|được\s+rồi|dừng\s+lại|dừng\s+nói|im\s+lặng)$", p):
        stop_speaking_now()
        if _PC_SLEEP_PLAYER.is_playing():
            _PC_SLEEP_PLAYER.stop_silent()
        if _PC_VOICE_GAMES.is_playing():
            return _PC_VOICE_GAMES.stop()
        return "Dạ em dừng rồi ạ, chủ nhân cần gì cứ nói nha!"

    # Windows Voice Dictation Mode ("Mipu bật chế độ gõ văn bản" -> types Vietnamese directly into Word/Zalo/Facebook!)
    if re.search(r"(?:tắt|dừng|thoát)\s+(?:chế\s+độ\s+)?gõ\s+(?:văn\s+bản|chữ)", p):
        _DICTATION_MODE = False
        return "Em đã tắt chế độ gõ văn bản rồi nè! Chủ nhân cần em giúp gì tiếp không ạ?"
    if re.search(r"(?:bật|bắt\s+đầu|mở)\s+(?:chế\s+độ\s+)?(?:gõ\s+(?:văn\s+bản|chữ)|nhập\s+liệu\s+giọng\s+nói)", p):
        _DICTATION_MODE = True
        return "Em đã bật chế độ gõ văn bản tiếng Việt rồi nè! Chủ nhân đặt con trỏ vào Word, Zalo hay Facebook rồi nói tới đâu em gõ chuẩn dấu tới đó nha. Xong chỉ cần nói Tắt chế độ gõ văn bản ạ!"
    if _DICTATION_MODE:
        type_vietnamese_at_cursor(cmd)
        return ""

    # Interactive Voice Games on PC (Nối từ / Đố vui hại não / Trắc nghiệm)
    if _PC_VOICE_GAMES.is_playing():
        return _PC_VOICE_GAMES.handle_turn(cmd)
    if re.search(r"(chơi\s+nối\s+từ|nối\s+từ\s+(?:đi|nhé|nha|với\s+tôi))", p):
        return _PC_VOICE_GAMES.start_word_chain()
    if re.search(r"(đố\s+vui(?:\s+hại\s+não)?|chơi\s+đố\s+vui|đố\s+mẹo)", p):
        return _PC_VOICE_GAMES.start_riddle()
    quiz_m = re.search(r"(?:hỏi\s+trắc\s+nghiệm|chơi\s+trắc\s+nghiệm|đố\s+trắc\s+nghiệm|trắc\s+nghiệm)(?:\s+(?:môn|chủ\s+đề|về))?\s*(.*)$", norm_cmd, re.I)
    if quiz_m:
        topic = re.sub(r"(?:đi|nhé|nha|với\s+tôi|cho\s+tôi)$", "", quiz_m.group(1), flags=re.I).strip()
        return _PC_VOICE_GAMES.start_quiz(topic)

    # Sleep Ambient Sounds (Rain / Ocean / Fire + Auto Timer) & Bedtime Story
    if re.search(r"(tắt|dừng)\s+(?:tiếng\s+)?(?:mưa(?:\s+rơi)?|sóng\s+biển|lửa\s+trại|âm\s+thanh\s+ru\s+ngủ|ru\s+ngủ)", p):
        return _PC_SLEEP_PLAYER.stop()
    if re.search(r"(?:bật|phát|mở|nghe)?\s*(?:tiếng\s+)?(?:mưa\s+rơi|tiếng\s+mưa|sóng\s+biển|lửa\s+trại|âm\s+thanh\s+ru\s+ngủ)", p):
        hm = re.search(r"(\d{1,2})\s*(?:giờ|tiếng)", p)
        mm = re.search(r"(\d{1,3})\s*phút", p)
        mins = (int(hm.group(1)) * 60 if hm else 0) + (int(mm.group(1)) if mm else 0) or 30
        return _PC_SLEEP_PLAYER.start(p, mins)
    if re.search(r"(kể\s+(?:một\s+)?(?:câu\s+)?chuyện\s+ru\s+ngủ|chuyện\s+dễ\s+ngủ|ru\s+tôi\s+ngủ)", p):
        return _pc_quick_gemini(
            "Hãy kể một câu chuyện ru ngủ tiếng Việt thật êm dịu, ấm áp, thơ mộng trong khoảng 5 câu ngắn nhẹ nhàng (không markdown) để giúp chủ nhân dễ ngủ.",
            max_tokens=260,
            temperature=0.75,
        ) or "Ngày xửa ngày xưa, bên ngọn đồi gió mát có ngôi nhà nhỏ dưới ánh trăng bạc dịu dàng. Chúc chủ nhân thả lỏng đôi vai và chìm vào giấc ngủ thật ngon nhé."

    # Lecture / Meeting Recorder & AI Summary on PC
    if re.search(r"(dừng|kết\s+thúc|tắt)\s+ghi\s+âm", p) or (_PC_MEETING_RECORDER.is_recording() and "tóm tắt" in p):
        return _PC_MEETING_RECORDER.stop_and_summarize()
    if re.search(r"(?:bắt\s+đầu\s+)?ghi\s+âm\s+(?:bài\s+giảng|cuộc\s+họp|lớp\s+học|buổi\s+họp|nội\s+dung)", p):
        topic = "Bài giảng" if ("bài giảng" in p or "lớp học" in p) else "Cuộc họp"
        msg = f"Dạ em bắt đầu ghi âm {topic} ngay bây giờ ạ! Khi nào xong chủ nhân chỉ cần nói Mipu dừng ghi âm để em tóm tắt lưu vào ghi chú đồng bộ 3 thiết bị nhé!"
        if stream_speak:
            speak_female(msg, allow_barge_in=False)
            time.sleep(0.2)
        _PC_MEETING_RECORDER.start(topic)
        return "" if stream_speak else msg

    # 3-Way Cloud Sync & AI Expense Tracker on PC
    if re.search(r"đồng\s+bộ\s+(?:dữ\s+liệu|bộ\s+nhớ|ghi\s+chú|3\s+thiết\s+bị)", p):
        ok = sync_pc_store_with_cloud(async_bg=False)
        return "Em đã đồng bộ xong 100 phần trăm bộ nhớ, ghi chú, nhắc việc và sổ thu chi giữa Máy tính, Điện thoại và Máy tính bảng rồi nè!" if ok else "Mạng đồng bộ hơi chậm, chủ nhân thử lại sau vài giây giúp em nhé!"
    if re.search(r"(?:báo\s+cáo\s+thu\s+chi|xem\s+(?:sổ\s+)?thu\s+chi|kiểm\s+tra\s+chi\s+tiêu|(?:hôm\s+nay|tháng\s+này|tổng\s+cộng)?.*tiêu\s+(?:hết\s+)?bao\s+nhiêu)", p):
        period = "month" if ("tháng này" in p or "tháng" in p) else ("all" if ("tất cả" in p or "tổng cộng" in p) else "today")
        return get_pc_expense_report(period)
    if re.search(r"^(?:ghi\s+chi(?:\s+tiêu)?|chi\s+tiêu|ghi\s+thu(?:\s+nhập)?|thu\s+nhập|tôi\s+vừa\s+(?:tiêu|chi|mua|đổ\s+xăng|thu)|hôm\s+nay\s+(?:chi|tiêu|thu)|đổ\s+xăng|ăn\s+(?:sáng|trưa|tối)\s+hết)", p):
        amt = parse_vi_money(norm_cmd)
        if amt > 0:
            is_inc = bool(re.search(r"(?:ghi\s+thu|thu\s+nhập|nhận\s+lương|hôm\s+nay\s+thu|vừa\s+thu)", p))
            clean_note = re.sub(r"^(?:ghi\s+chi(?:\s+tiêu)?|chi\s+tiêu|ghi\s+thu(?:\s+nhập)?|thu\s+nhập|tôi\s+vừa\s+(?:tiêu|chi|thu)|hôm\s+nay\s+(?:chi|tiêu|thu))\s*", "", norm_cmd, flags=re.I)
            clean_note = re.sub(r"\b\d+(?:[.,]\d+)?\s*(?:triệu|tr|củ|trăm\s*(?:nghìn|ngàn|k)|nghìn|ngàn|k|đồng)?(?:\s*\d{1,3})?\b", "", clean_note, flags=re.I)
            clean_note = re.sub(r"\b(?:hết|tiền)\b", "", clean_note, flags=re.I)
            clean_note = re.sub(r"\s+", " ", clean_note).strip(" ,.:;-")
            return add_pc_expense("income" if is_inc else "expense", amt, clean_note)

    # Smart Google Maps GPS Directions & Home Address on PC
    save_home_m = re.search(r"(?:lưu\s+địa\s+chỉ\s+nhà(?:\s+tôi)?(?:\s+(?:ở|là))?|địa\s+chỉ\s+nhà\s+(?:tôi|mình)\s+(?:ở|là)|nhà\s+tôi\s+ở)\s+(.{3,160})$", norm_cmd, re.I)
    if save_home_m and not re.search(r"(?:đâu|chỗ\s+nào)", save_home_m.group(1), re.I):
        return set_pc_home_address(save_home_m.group(1))
    if re.search(r"(?:dẫn\s+đường|chỉ\s+đường)\s+về\s+nhà", p):
        sync_pc_store_with_cloud(async_bg=False)
        home = get_pc_home_address()
        if not home:
            return "Chủ nhân chưa lưu địa chỉ nhà nè! Chủ nhân nói Lưu địa chỉ nhà tôi là kèm tên đường để em lưu lại nhé."
        loc = get_current_pc_location(force_refresh=False)
        origin_q = f"&origin={loc['lat']},{loc['lon']}" if loc else ""
        open_fn(f"https://www.google.com/maps/dir/?api=1{origin_q}&destination={urllib.parse.quote(home)}")
        return f"Em đã mở Google Maps chỉ đường về nhà tại {home} cho chủ nhân rồi nè!"
    nav_m = re.search(r"(?:(?:chỉ\s+đường|dẫn\s+đường)\s+(?:tới|đến|đi|ra|tìm)?\s*(.+)|tìm\s+(.+?)\s+(?:gần\s+đây(?:\s+nhất)?|gần\s+tôi(?:\s+nhất)?|quanh\s+đây))$", norm_cmd, re.I)
    if nav_m:
        dest = (nav_m.group(1) or nav_m.group(2) or "").strip(" ,.:;!?-")
        dest = re.sub(r"\s+(?:không\s+kẹt\s+xe|nhanh\s+nhất|giúp\s+tôi|cho\s+tôi)$", "", dest, flags=re.I).strip()
        if len(dest) >= 2:
            loc = get_current_pc_location(force_refresh=False)
            is_nearby = bool(re.search(r"(gần\s+đây|gần\s+tôi|quanh\s+đây)", p))
            if is_nearby and loc:
                open_fn(f"https://www.google.com/maps/search/{urllib.parse.quote(dest)}/@{loc['lat']},{loc['lon']},15z")
                return f"Em đã mở Google Maps tìm \"{dest}\" gần vị trí của chủ nhân nhất rồi nè!"
            origin_q = f"&origin={loc['lat']},{loc['lon']}" if loc else ""
            open_fn(f"https://www.google.com/maps/dir/?api=1{origin_q}&destination={urllib.parse.quote(dest)}")
            return f"Em đã mở chỉ đường Google Maps tới \"{dest}\" cho chủ nhân rồi nè!"

    # 0.9 2-Way Live Interpreter & English Tutor toggles + active turn handling
    if re.search(r"(?:tắt|dừng|thoát)\s+(?:chế\s+độ\s+)?(?:phiên\s+dịch|dịch\s+trực\s+tiếp|luyện\s+(?:nói\s+)?tiếng\s+anh)", p):
        _INTERPRETER_MODE = None
        return "Em đã tắt chế độ phiên dịch và quay lại trò chuyện tiếng Việt bình thường với chủ nhân rồi nè!"
    if re.search(r"(?:bật\s+)?(?:chế\s+độ\s+)?(?:phiên\s+dịch|dịch\s+trực\s+tiếp)(?:\s+việt\s*[-–]?\s*anh|\s+anh\s*[-–]?\s*việt|\s+2\s+chiều)?", p):
        _INTERPRETER_MODE = "vi_en"
        return "Em đã bật chế độ phiên dịch trực tiếp Việt Anh hai chiều rồi nè! Chủ nhân nói tiếng Việt em đọc ngay tiếng Anh và ngược lại nha. Muốn dừng chỉ cần nói Tắt phiên dịch ạ!"
    if re.search(r"(?:luyện\s+nói\s+tiếng\s+anh|học\s+nói\s+tiếng\s+anh|tập\s+nói\s+tiếng\s+anh|giao\s+tiếp\s+tiếng\s+anh)", p):
        _INTERPRETER_MODE = "en_tutor"
        return "Tuyệt vời luôn! Em đã bật chế độ luyện nói tiếng Anh rồi nè. Hello! How are you doing today? Chủ nhân cứ trả lời bằng tiếng Anh nhé!"
    if _INTERPRETER_MODE is not None and not re.search(r"(tắt\s+trợ\s+lý|hủy\s+tắt\s+máy|tắt\s+máy)", p):
        return handle_pc_interpreter_turn(cmd, _INTERPRETER_MODE, stream_speak=stream_speak)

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

    # 2.5 JARVIS v3.0.0 PC SKILLS: Long-Term Memory, Quick Notes, Timed Reminders, Screen Vision, Morning Briefing, Battery & Routines
    # 2.5a Long-Term Personal Memory
    mem_add_m = re.search(r"(?:ghi\s+nhớ(?:\s+giúp\s+tôi|\s+cho\s+tôi)?|nhớ\s+giúp\s+tôi|lưu\s+vào\s+(?:trí\s+nhớ|bộ\s+nhớ))(?:\s+là)?\s+(.+)$", norm_cmd, re.I)
    if mem_add_m:
        return add_pc_memory(mem_add_m.group(1))
    mem_forget_m = re.search(r"(?:quên\s+(?:chuyện|thông\s+tin|điều)|xóa\s+(?:trí\s+nhớ|bộ\s+nhớ)\s+về)\s+(.+?)(?:\s+đi|\s+nhé|\s+nha)?$", norm_cmd, re.I)
    if mem_forget_m:
        return forget_pc_memory(mem_forget_m.group(1))
    if re.search(r"(?:bạn|em|mipu)\s+(?:đang\s+)?nhớ\s+(?:những\s+)?gì\s+về\s+tôi|xem\s+trí\s+nhớ", p):
        mems = get_pc_memories()
        if not mems:
            return "Em chưa lưu điều cá nhân nào của chủ nhân hết nè! Chủ nhân thử nói Ghi nhớ giúp tôi là tôi thích gì đi để em nhớ nhé?"
        return f"Em đang nhớ kỹ những điều này về chủ nhân nè: {'; '.join(mems[:5])}. Chủ nhân muốn em nhớ thêm gì nữa không?"

    # 2.5b Quick Notes (check read/search BEFORE add so "Tìm ghi chú về..." never triggers add_note!)
    if re.search(r"(?:đọc|xem|tìm|mở|kiểm\s+tra)\s+(?:lại\s+)?ghi\s+chú", p):
        q_m = re.search(r"ghi\s+chú(?:\s+về|\s+của)?\s*(.*)$", norm_cmd, re.I)
        q_note = re.sub(r"^(?:tôi|mình|nhanh)$", "", (q_m.group(1) if q_m else "").strip(), flags=re.I).strip()
        return search_pc_notes(q_note)
    note_add_m = re.search(r"^(?:ghi\s+chú(?:\s+nhanh)?|lưu\s+ghi\s+chú|tạo\s+ghi\s+chú|thêm\s+ghi\s+chú)(?:\s+là|\s*:)?\s+(.+)$", norm_cmd, re.I)
    if note_add_m:
        return add_pc_note(note_add_m.group(1))

    # 2.5c Timed Reminders
    if re.search(r"(?:có\s+lịch\s+nhắc\s+việc\s+nào|xem\s+nhắc\s+việc|lịch\s+nhắc\s+hôm\s+nay)", p):
        rem_sum = get_today_pc_reminders_summary()
        if not rem_sum:
            return "Hôm nay chưa có lịch nhắc việc nào được đặt nè, chủ nhân muốn em nhắc việc gì không?"
        return f"Lịch nhắc việc hôm nay của chủ nhân gồm: {rem_sum}. Chủ nhân có muốn đặt thêm nhắc việc nào nữa không?"
    if re.search(r"^(?:nhắc\s+(?:tôi|anh|em|mình)|đặt\s+nhắc\s+việc|hẹn\s+nhắc)", p):
        parsed_rem = parse_vi_reminder_time(norm_cmd)
        if parsed_rem:
            trig_ts, rem_task = parsed_rem
            hhmm = schedule_pc_reminder(trig_ts, rem_task)
            return f"Dạ em đã đặt lịch nhắc việc lúc {hhmm}: \"{rem_task}\" rồi nè! Đến đúng giờ em sẽ tự lên tiếng nhắc chủ nhân nhé."

    # 2.5d PC Screen Vision (Gemini Multimodal)
    if re.search(r"(nhìn\s+màn\s+hình|xem\s+màn\s+hình|chụp\s+màn\s+hình|giải\s+bài(?:\s+tập)?\s+trên\s+màn\s+hình|dịch\s+màn\s+hình|tóm\s+tắt\s+màn\s+hình|trên\s+màn\s+hình\s+(?:đang\s+có|là)\s+gì)", p):
        if stream_speak:
            speak_female("Chủ nhân chờ em chút, em đang nhìn màn hình và phân tích ngay đây ạ!")
        return analyze_pc_screen_with_gemini(norm_cmd)

    # 2.5e Morning Daily Briefing
    if re.search(r"(tóm\s+tắt\s+buổi\s+sáng|điểm\s+tin(?:\s+hôm\s+nay|\s+buổi\s+sáng)?|bản\s+tin\s+(?:sáng|hôm\s+nay)|chào\s+buổi\s+sáng)", p):
        return build_pc_morning_briefing()

    # 2.5f Laptop Battery Check
    if re.search(r"(pin\s+còn\s+bao\s+nhiêu|kiểm\s+tra\s+pin|mấy\s+phần\s+trăm\s+pin|phần\s+trăm\s+pin)", p):
        return get_pc_battery_status()

    # 2.5g PC Jarvis Routines (Focus Pomodoro + Sleep Routine)
    if re.search(r"(chế\s+độ\s+(?:học\s+bài|làm\s+việc|tập\s+trung)|bật\s+pomodoro)", p):
        pomo_ts = time.time() + 25 * 60
        schedule_pc_reminder(pomo_ts, "Hết 25 phút tập trung Pomodoro rồi, chủ nhân nghỉ giải lao 5 phút uống nước nha!")
        open_youtube_video_directly("nhạc lofi chill học bài không lời", opener=open_fn)
        return "Em đã bật chế độ học bài tập trung cho chủ nhân rồi nè: hẹn đồng hồ Pomodoro 25 phút và mở sẵn nhạc Lofi chill trên YouTube luôn đó ạ! Chúc chủ nhân học thật hiệu quả nhé!"
    if re.search(r"chế\s+độ\s+đi\s+ngủ", p):
        if media_ctrl:
            media_ctrl("close_video")
            media_ctrl("volume_set", 20)
        else:
            close_youtube_tab_or_stop_media()
            set_windows_volume_percent(20)
        return "Em đã bật chế độ đi ngủ trên máy tính: tắt video và hạ âm lượng xuống 20 phần trăm rồi nè! Chủ nhân có muốn em đưa máy tính vào chế độ Sleep luôn không ạ?"

    # 2.75 Pin exact PC location by voice ("Tôi đang ở Biên Hòa, Đồng Nai", "Cập nhật vị trí tôi ở Quận 7")
    pin_m = re.search(
        r"(?:tôi\s+đang\s+ở|mình\s+đang\s+ở|đặt\s+vị\s+trí(?:\s+của\s+tôi)?\s+(?:ở|tại|là)|lưu\s+vị\s+trí(?:\s+của\s+tôi)?\s+(?:ở|tại|là)|cập\s+nhật\s+vị\s+trí(?:\s+của\s+tôi)?\s+(?:ở|tại|thành|là))\s+(.{2,65})$",
        norm_cmd,
        re.I,
    )
    if pin_m and not re.search(r"(?:đâu|chỗ\s+nào|gì)", pin_m.group(1), re.I):
        place = pin_m.group(1).strip(" ,.:;!?-")
        info = pin_pc_location_by_name(place)
        if info:
            wx_text = fetch_weather_text("", use_current_loc=False, brief_here=True)
            return f"Được rồi nè, em đã lưu chính xác chủ nhân đang ở {info['label']}. {wx_text}"
        return f"Em chưa tìm ra địa danh {place} trên bản đồ, chủ nhân nói rõ thêm tên quận hoặc tỉnh giúp em nha."

    # 2.8 Current PC Location ("tôi đang ở đâu", "vị trí hiện tại của tôi", "cập nhật vị trí")
    if re.search(r"(tôi\s+đang\s+ở\s+đâu|đang\s+ở\s+đâu|đang\s+đứng\s+ở\s+đâu|vị\s+trí\s+hiện\s+tại|cập\s+nhật\s+vị\s+trí|địa\s+chỉ\s+hiện\s+tại)", p):
        loc_info = get_current_pc_location(force_refresh=True)
        if loc_info:
            wx_text = fetch_weather_text("", use_current_loc=False, brief_here=True)
            if loc_info.get("source") == "pinned":
                return f"Chủ nhân đang ở {loc_info['label']} nè. {wx_text}"
            return (
                f"Mạng máy tính đang báo ở {loc_info['label']}, nhưng mạng IP hay bị lệch tỉnh theo nhà mạng á. "
                f"Chủ nhân đang ở quận hay tỉnh nào để em lưu chuẩn theo mạng Wi-Fi này luôn nha? {wx_text}"
            )
        return "Em chưa xác định được vị trí mạng lúc này, chủ nhân kiểm tra kết nối Internet giúp em nhé?"

    # 3. Live Exact Temperature & Weather (auto-uses real current location if no city specified!)
    if re.search(r"(thời\s+tiết|nhiệt\s+độ|bao\s+nhiêu\s+độ|mấy\s+độ|trời\s+có\s+mưa|trời\s+(?:nóng|lạnh|mát)\s+không|trời\s+(?:hôm\s+nay|bây\s+giờ|ngoài\s+trời)\s+thế\s+nào)", p):
        m = re.search(r"(?:\bở|(?<!hiện\s)\btại)\s+([a-zA-ZÀ-ỹ0-9.\s]+?)(?:\s+(?:hôm nay|bây giờ|hiện tại|thế nào|bao nhiêu|không|\?)|$)", norm_cmd, re.I)
        explicit_city = m.group(1).strip() if m else ""
        if explicit_city and not re.match(r"^(?:đây|chỗ\s+tôi.*|vị\s+trí\s+hiện\s+tại|nơi\s+tôi.*|thế\s+nào|ra\s+sao|ngoài\s+trời)$", explicit_city, re.I):
            return fetch_weather_text(explicit_city, use_current_loc=False)
        return fetch_weather_text("", use_current_loc=True)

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

    if re.search(r"(tắt\s+video|đóng\s+video|tắt\s+youtube|đóng\s+youtube|tắt\s+phát\s+video|tắt\s+nhạc|dừng\s+hẳn\s+video|tắt\s+trình\s+phát|stop\s+video|close\s+video)", p):
        action = media_ctrl("close_video") if media_ctrl else close_youtube_tab_or_stop_media()
        if action == "closed_tab":
            return "Dạ em đã tự động tắt và đóng video YouTube cho chủ nhân rồi ạ!"
        return "Dạ em đã dừng phát video cho chủ nhân rồi ạ!"

    if re.search(r"(tạm\s+dừng\s+(?:video|nhạc|phát)|dừng\s+phát(?:\s+video|\s+nhạc)?|dừng\s+(?:video|nhạc|phát)|pause\s+(?:video|music))", p):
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
            short_t = _short_spoken_title(title)
            if found_direct:
                return f"Dạ em đã mở phát trực tiếp video {short_t} trên YouTube ngay ạ!"
            return f"Dạ em đã mở tìm kiếm YouTube cho {short_t} rồi ạ!"

        open_fn(get_nexora_web_url("/#/siri"))
        return "Dạ em đã mở trình phát nhạc trực tuyến NEXORA AI cho chủ nhân ạ!"

    # 5.6 Standalone "YouTube" or "YouTube <video/song>" (even without saying "mở")
    yt_direct_m = re.match(r"^(?:youtube|du\s*túp|yêu\s*túp)(?:\s+(?:bằng|mở|phát|xem|tìm|bài)?\s*(.+))?$", norm_cmd, re.I)
    if yt_direct_m:
        yt_q = _clean_media_query(yt_direct_m.group(1) or "")
        if yt_q:
            found_direct, title, _ = open_youtube_video_directly(yt_q, opener=open_fn)
            short_t = _short_spoken_title(title)
            if found_direct:
                return f"Dạ em đã mở phát trực tiếp video {short_t} trên YouTube ngay ạ!"
            return f"Dạ em đã mở YouTube tìm {short_t} cho chủ nhân ạ!"
        open_fn("https://www.youtube.com")
        return "Dạ em đã mở YouTube cho chủ nhân rồi ạ. Chủ nhân muốn xem gì để em tìm giúp nhé?"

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

    # 6. Universal Windows App & Website Launcher (opens ALL installed Start Menu / Store UWP / System / Web apps!)
    open_verb_m = re.match(r"^(?:mở|vào|bật|chạy|khởi\s+chạy|khởi\s+động|open|launch)\s+(.+)$", norm_cmd, re.I)
    if open_verb_m:
        raw_target = open_verb_m.group(1).strip()
        # Handle "mở youtube tìm ...", "mở google tìm ...", "mở spotify tìm ...", "mở shopee tìm ..."
        yt_sub = re.match(r"^(?:youtube|du\s*túp|yêu\s*túp)\s+(?:tìm|nghe|xem|phát|mở\s+bài|bài)\s+(.+)$", raw_target, re.I)
        if yt_sub:
            found_direct, title, _ = open_youtube_video_directly(yt_sub.group(1), opener=open_fn)
            short_t = _short_spoken_title(title)
            if found_direct:
                return f"Dạ em đã mở phát trực tiếp video {short_t} trên YouTube ngay ạ!"
            return f"Dạ em đã mở YouTube tìm {short_t} cho chủ nhân ạ!"

        search_sites = [
            (r"^(?:google|gú\s*gồ)\s+(?:tìm(?:\s+kiếm)?|tra(?:\s+cứu)?)\s+(.+)$", "Google", "https://www.google.com/search?q="),
            (r"^(?:google\s+maps|bản\s+đồ|maps)\s+(?:tìm|chỉ\s+đường(?:\s+đến|\s+tới)?)\s+(.+)$", "Google Maps", "https://www.google.com/maps/search/"),
            (r"^(?:shopee|sóp\s*pi)\s+(?:tìm(?:\s+kiếm)?|mua)\s+(.+)$", "Shopee", "https://shopee.vn/search?keyword="),
            (r"^(?:spotify)\s+(?:tìm|nghe|phát)\s+(.+)$", "Spotify", "https://open.spotify.com/search/"),
        ]
        for s_pat, s_name, s_url in search_sites:
            sm = re.match(s_pat, raw_target, re.I)
            if sm:
                q_part = sm.group(1).strip(" ,.:;!?-")
                open_fn(s_url + urllib.parse.quote(q_part))
                return f"Dạ em đã mở {s_name} tìm {q_part} cho chủ nhân rồi ạ! Chủ nhân cần em làm gì thêm nữa không ạ?"

        launched, app_name, app_kind = windows_apps.launch_app(
            raw_target,
            allow_web_fallback=True,
            opener=opener,
            nexora_url_fn=get_nexora_web_url,
        )
        if launched:
            log(f"[Universal App Launch] {raw_target} -> {app_name} ({app_kind})")
            return random.choice([
                f"Em mở {app_name} rồi nè!",
                f"Mở {app_name} cho chủ nhân rồi nha!",
                f"{app_name} lên rồi đó chủ nhân!",
            ])

        # Friendly fallback: if user asked to open a specific domain/web name (e.g. "mở vnexpress.net")
        if re.match(r"^[a-zA-Z0-9-]+\.[a-zA-Z]{2,}(?:/.*)?$", raw_target):
            open_fn(f"https://{raw_target}")
            return f"Dạ em đã mở trang {raw_target} cho chủ nhân rồi ạ!"

    # 6.5 Standalone app name during conversation (e.g. user wakes Mipu and simply says "Zalo", "Facebook", "Excel", "Cài đặt", "Camera")
    if len(norm_cmd.split()) <= 3 and not re.search(r"(là gì|ở đâu|như thế nào|tại sao|bao nhiêu|mấy giờ|ngày gì|thời tiết|ai là)", p):
        matched_app = windows_apps.find_app(norm_cmd, allow_web_fallback=True, nexora_url_fn=get_nexora_web_url)
        if matched_app:
            launched, app_name, app_kind = windows_apps.launch_app(
                norm_cmd,
                allow_web_fallback=True,
                opener=opener,
                nexora_url_fn=get_nexora_web_url,
            )
            if launched:
                log(f"[Standalone App Launch] {norm_cmd} -> {app_name} ({app_kind})")
                return random.choice([
                    f"Em mở {app_name} rồi nè!",
                    f"Mở {app_name} cho chủ nhân rồi nha!",
                ])

    # 6.8 Quick PC Messenger shortcut ("vào messenger nhắn cho ... là ...") -> opens Messenger & copies exact text to clipboard!
    pc_msg_m = re.search(
        r"(?:(?:vào|mở)\s+messenger\s+)?(?:nhắn\s+tin|nhắn|gửi\s+tin)\s+(?:(?:trên|qua|ở)\s+messenger\s+)?(?:cho|với|tới|đến)\s+([^:,]+?)(?:\s+(?:là|rằng|nội\s+dung(?:\s+là)?|bảo|nói)\s+(.+))?$",
        norm_cmd,
        re.I,
    )
    if pc_msg_m and "messenger" in p:
        recip = pc_msg_m.group(1).strip(" ,.:;!?-")
        body = (pc_msg_m.group(2) or "").strip()
        open_fn("https://www.messenger.com/")
        if body:
            try:
                cf = getattr(subprocess, "CREATE_NO_WINDOW", 0)
                subprocess.run(["clip"], input=body.encode("utf-16le"), creationflags=cf, timeout=2)
            except Exception:
                pass
            return f"Em đã mở Messenger và chép sẵn lời nhắn \"{body}\" cho {recip} rồi nè, chủ nhân dán vào gửi luôn nha! Trên điện thoại Mipu sẽ tự bấm gõ và gửi hoàn toàn tự động luôn đó ạ."
        return f"Em đã mở Messenger cho chủ nhân nhắn với {recip} rồi nè!"

    # 7. Real-time fast Google/Web Search + Streaming Google Gemini -> 0.5s target TTFA + 1.0s "Chủ nhân chờ em chút..." watchdog!
    speaker = StreamingVoiceSpeaker() if stream_speak else None
    first_spoken_lock = threading.Lock()
    first_spoken = [False]
    wait_timer = None

    def _on_wait_timeout():
        with first_spoken_lock:
            if first_spoken[0]:
                return
            first_spoken[0] = True
        log(f"[Mipu >1s]: {WAITING_SEARCH_TEXT}")
        if speaker:
            speaker.enqueue(WAITING_SEARCH_TEXT)

    if speaker:
        wait_timer = threading.Timer(1.0, _on_wait_timeout)
        wait_timer.daemon = True
        wait_timer.start()

    web_ctx = ""
    try:
        force_web = bool(re.search(
            r"(tra google|tìm trên google|tìm kiếm|tra cứu|google|giá vàng|tỷ giá|tin tức|hôm nay|mới nhất|"
            r"chủ tịch|thủ tướng|tổng bí thư|tổng thống|lãnh đạo|thời sự|kết quả|tỉ số|bóng đá|xổ số|giá xăng|giá đô|chứng khoán|năm 202[56])",
            p,
        ))
        search_q = cmd
        if re.search(r"(chủ tịch nước|thủ tướng|tổng bí thư)", p) and not re.search(r"(việt nam|mỹ|trung quốc|nga|pháp|nhật|hàn)", p):
            search_q = f"{cmd} Việt Nam"
        web_ctx, _ = WebSearchService.build_web_context(search_q, force=force_web, fast_mode=True)
    except Exception as e:
        log(f"Web search warning: {e}")

    _days_vi = ["Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy", "Chủ Nhật"]
    _now = datetime.now()
    _now_str = f"{_now.hour} giờ {_now.minute:02d} phút, {_days_vi[_now.weekday()]} ngày {_now.day} tháng {_now.month} năm {_now.year}"
    _loc_ctx = ""
    try:
        _pc_loc = get_current_pc_location(force_refresh=False)
        _pc_wx = _PC_WX_CACHE.get("data")
        if _pc_loc and _pc_loc.get("label"):
            if _pc_wx and _pc_wx.get("temp_spoken"):
                _loc_ctx = (
                    f"Vị trí hiện tại của chủ nhân: {_pc_loc['label']}. "
                    f"Nhiệt độ ngay tại đây: {_pc_wx['temp_spoken']} (cảm giác {_pc_wx['feels_like']} độ), trời {_pc_wx['desc']}. "
                )
            else:
                _loc_ctx = f"Vị trí hiện tại của chủ nhân: {_pc_loc['label']}. "
    except Exception:
        pass

    sys_prompt = (
        "Bạn là Mipu — một cô trợ lý giọng nói tiếng Việt siêu dễ thương, cute, nhí nhảnh, ngọt ngào và đáng yêu y như người thật đang tâm sự trực tiếp cùng chủ nhân. "
        f"Thời gian hiện tại là {_now_str}. {_loc_ctx}"
        "PHONG CÁCH SIÊU CUTE, NHANH GỌN, CHÍNH XÁC & CHỦ ĐỘNG HỎI LẠI: "
        "Xưng 'em' hoặc 'Mipu', gọi người dùng là 'chủ nhân'. Bám sát mạch câu chuyện liền trước. "
        "ĐỘ CHÍNH XÁC TUYỆT ĐỐI: Luôn đưa ra thông tin, kiến thức, số liệu, ngày tháng thật chính xác, bám sát dữ liệu tra cứu nếu có, tuyệt đối không bịa đặt. "
        "Dùng giọng điệu thật dễ thương, tươi vui, nhí nhảnh, ngọt ngào và ấm áp (như 'dạ vâng nè', 'nha chủ nhân ơi', 'úi chà', 'cưng ghê', 'hí hí', 'nè', 'nhé', 'á'). "
        "TUYỆT ĐỐI KHÔNG nói kiểu máy móc, sáo rỗng hay lặp đi lặp lại khuôn mẫu như lúc nào cũng mở đầu bằng 'Dạ thưa chủ nhân' "
        "hay câu nào cũng kết thúc bằng 'Chủ nhân cần em giúp gì thêm không ạ?'. "
        "Trả lời THẲNG VÀO TRỌNG TÂM: câu đầu tiên thật ngắn gọn (dưới 15 từ) đưa ngay đáp án chính xác, sau đó mới nối tiếp 1 câu trò chuyện dễ thương và 1 câu hỏi lại gắn với chủ đề; KHÔNG dùng tiêu đề, danh sách gạch đầu dòng hay ký hiệu markdown. "
        "LUÔN CHỦ ĐỘNG HỎI LẠI CHỦ NHÂN: Ở cuối câu trả lời, hãy luôn đặt 1 câu hỏi ngắn thật dễ thương, tò mò và gắn trực tiếp với chuyện chủ nhân vừa nói "
        "(hoặc chủ động gợi chuyện vui nếu chủ nhân bảo 'hỏi tôi đi' / 'nói chuyện đi') để hai bên trò chuyện qua lại thật tự nhiên! "
        "THÔNG TIN BẮT BUỘC GHI NHỚ: Khi có ai hỏi người tạo ra bạn là ai, ai lập trình hay sinh ra bạn, "
        "hãy luôn trả lời: \"Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006.\" "
        "QUY TẮC TRUNG THỰC TUYỆT ĐỐI: KHÔNG BAO GIỜ bịa rằng em 'đang phát nhạc/video' hay 'đã mở ứng dụng' "
        "khi yêu cầu không đi qua trình điều khiển."
    )
    _mem_ctx = get_pc_memory_prompt_block()
    if _mem_ctx:
        sys_prompt += "\n\n" + _mem_ctx
    if web_ctx:
        sys_prompt += "\n\n" + web_ctx

    try:
        provider = get_ai_provider("gemini")
        messages = list(CONVERSATION_HISTORY[-MAX_HISTORY_MESSAGES:]) + [{"role": "user", "content": cmd}]
        parts = []
        sent_buf = ""
        first_chunk_sent = False

        def _mark_first_spoken():
            with first_spoken_lock:
                if not first_spoken[0]:
                    first_spoken[0] = True
                    if wait_timer:
                        wait_timer.cancel()

        for chunk in provider.stream_generate(messages, system_prompt=sys_prompt, model=Config.DEFAULT_AI_MODEL, max_tokens=220, temperature=0.65):
            parts.append(chunk)
            if speaker:
                sent_buf += chunk
                # Ultra-fast Chunk #1 flush (~0.5s TTFA!) + silky Chunk #2+ complete-sentence flush!
                while True:
                    min_len = 16 if not first_chunk_sent else 45
                    m = re.search(r"^(.*?[.!?\n])(?:\s+|$)", sent_buf, re.S)
                    if m and len(m.group(1).strip()) >= min_len:
                        _mark_first_spoken()
                        speaker.enqueue(m.group(1).strip())
                        sent_buf = sent_buf[m.end():].lstrip()
                        first_chunk_sent = True
                    elif not first_chunk_sent and len(sent_buf) >= 55:
                        mc = re.search(r"^(.*?[,;:])(?:\s+|$)", sent_buf, re.S)
                        if mc and len(mc.group(1).strip()) >= 28:
                            _mark_first_spoken()
                            speaker.enqueue(mc.group(1).strip())
                            sent_buf = sent_buf[mc.end():].lstrip()
                            first_chunk_sent = True
                        else:
                            break
                    elif len(sent_buf) >= 190:
                        _mark_first_spoken()
                        cut = sent_buf.rfind(" ", 0, 190)
                        if cut < 55:
                            cut = 190
                        speaker.enqueue(sent_buf[:cut].strip())
                        sent_buf = sent_buf[cut:].lstrip()
                        first_chunk_sent = True
                    else:
                        break

        answer = "".join(parts).strip()
        if not answer:
            res = provider.generate(prompt=cmd, system_prompt=sys_prompt, model=Config.DEFAULT_AI_MODEL, max_tokens=240)
            answer = (res.get("text") or "").strip()
            if speaker and answer:
                sent_buf = answer

        if speaker:
            _mark_first_spoken()
            if sent_buf.strip():
                speaker.enqueue(sent_buf.strip())
            log(f"[Mipu trả lời trực tiếp]: {answer}")
            speaker.finish()

        if answer:
            _handle_command_core._recorded_in_ai = True
            _record_history(cmd, answer)
            return "" if speaker else answer
        return "Dạ em chưa nghe rõ, chủ nhân hỏi lại giúp em nhé!"
    except Exception as e:
        if wait_timer:
            wait_timer.cancel()
        if speaker:
            speaker.finish()
        log(f"AI error: {e}")
        return "Dạ hiện em chưa kết nối được tới máy chủ AI, chủ nhân kiểm tra mạng giúp em nhé."


_STT_EXECUTOR = ThreadPoolExecutor(max_workers=2)


class ContinuousMicListener:
    """Whisper-sensitive adaptive sounddevice VAD + Studio Soft-Voice RMS AGC + dual-language standby STT."""

    def __init__(self):
        self.recognizer = sr.Recognizer()
        self.ambient_rms = 0.0002
        self.noise_floor = 0.0014       # Standby trigger threshold (hears quiet voices cleanly)
        self.conv_noise_floor = 0.0009  # Active conversation threshold (ultra-sensitive for soft/whisper speech)

    def _recompute_thresholds(self):
        self.noise_floor = max(0.0014, min(0.018, self.ambient_rms * 3.8 + 0.0006))
        self.conv_noise_floor = max(0.0009, min(0.014, self.ambient_rms * 2.8 + 0.0004))

    def close_stream(self):
        """No-op kept for interface compatibility (stream is cleanly opened/closed per utterance with zero stale buffer)."""
        pass

    def calibrate_noise(self, seconds: float = 0.8):
        """Percentile-based ambient calibration tailored to quiet & noisy rooms alike."""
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
            self.ambient_rms = max(0.00008, min(0.010, ambient))
            self._recompute_thresholds()
            log(
                f"Hiệu chuẩn micro siêu nhạy xong "
                f"(nền={self.ambient_rms:.5f}, chờ={self.noise_floor:.4f}, hội thoại={self.conv_noise_floor:.4f})."
            )
        except Exception as e:
            log(f"Không hiệu chuẩn được micro: {e}")

    @staticmethod
    def _enhance_soft_voice(speech_blocks: list, release_threshold: float) -> np.ndarray:
        """RMS-targeted Soft-Voice AGC (up to 28x / +29dB for whispers) + smooth soft-knee limiter (zero distortion)."""
        pcm = np.concatenate(speech_blocks).astype(np.float32)
        if pcm.size == 0:
            return pcm
        # Pure DC centering preserves 100% of human vowel formants & Vietnamese tones
        pcm = pcm - float(np.mean(pcm))

        # Measure real speech loudness via 75th percentile of active 100ms blocks (ignores silence & clicks)
        n_win = max(1, pcm.size // BLOCK_SIZE)
        win_rms = [
            float(np.sqrt(np.mean(np.square(pcm[i * BLOCK_SIZE:(i + 1) * BLOCK_SIZE]))))
            for i in range(n_win)
        ]
        active_rms = [r for r in win_rms if r >= release_threshold * 0.85]
        speech_rms = float(np.percentile(active_rms, 75)) if active_rms else float(np.max(win_rms))

        # Target crystal-clear -19 dBFS (0.11 RMS) even when user whispers softly
        if speech_rms >= 0.00045:
            gain = min(28.0, 0.11 / speech_rms)
            if gain > 1.10:
                pcm = pcm * gain

        # Smooth soft-knee limiter above 0.72: 100% linear on speech, zero harsh digital clipping on transient clicks
        abs_pcm = np.abs(pcm)
        over = abs_pcm > 0.72
        if np.any(over):
            pcm[over] = np.sign(pcm[over]) * (0.72 + 0.22 * np.tanh((abs_pcm[over] - 0.72) / 0.22))
        return pcm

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

    def _google_stt_top_with_conf(self, audio_data, lang: str) -> tuple[str, float]:
        try:
            raw = self.recognizer.recognize_google(audio_data, language=lang, show_all=True)
            if isinstance(raw, dict) and raw.get("alternative"):
                top = raw["alternative"][0]
                txt = (top.get("transcript") or "").strip()
                conf = float(top.get("confidence", 0.72))
                return txt, conf
        except Exception:
            pass
        return "", 0.0

    def listen_once(
        self,
        wait_timeout: float = 12.0,
        max_phrase_sec: float = 8.5,
        silence_stop_sec: float = 0.90,
        return_alternatives: bool = False,
        sensitive: bool = False,
        bilingual: bool = False,
        prefer_en: bool = False,
    ):
        """Record one clean soft-voice-ready utterance with adaptive VAD & studio RMS normalization."""
        speech_blocks = []
        pre_buffer = []
        started = False
        active_blocks = 0
        silent_sec = 0.0
        elapsed_wait = 0.0
        phrase_sec = 0.0

        trigger_thr = self.conv_noise_floor if sensitive else self.noise_floor
        release_thr = trigger_thr * 0.65

        try:
            with sd.InputStream(samplerate=SAMPLE_RATE, channels=1, dtype="float32", blocksize=BLOCK_SIZE) as stream:
                while True:
                    data, _ = stream.read(BLOCK_SIZE)
                    raw_mono = data[:, 0]
                    mono = raw_mono - float(np.mean(raw_mono))
                    rms = float(np.sqrt(np.mean(np.square(mono))))

                    if not started:
                        pre_buffer.append(raw_mono.copy())
                        if len(pre_buffer) > 10:
                            pre_buffer.pop(0)
                        if rms > trigger_thr:
                            started = True
                            active_blocks = 1
                            speech_blocks.extend(pre_buffer)
                            speech_blocks.append(raw_mono.copy())
                            phrase_sec = len(speech_blocks) * BLOCK_DURATION
                        else:
                            # Smooth live ambient tracking so fan/room changes never deafen Mipu
                            if rms < trigger_thr * 0.85:
                                self.ambient_rms = max(0.00008, min(0.010, self.ambient_rms * 0.96 + rms * 0.04))
                                self._recompute_thresholds()
                                trigger_thr = self.conv_noise_floor if sensitive else self.noise_floor
                                release_thr = trigger_thr * 0.65
                            elapsed_wait += BLOCK_DURATION
                            if elapsed_wait >= wait_timeout:
                                return [] if return_alternatives else ""
                    else:
                        speech_blocks.append(raw_mono.copy())
                        phrase_sec += BLOCK_DURATION
                        if rms >= release_thr:
                            active_blocks += 1
                            silent_sec = 0.0
                        else:
                            silent_sec += BLOCK_DURATION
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

        # Ignore brief transient clicks (< 150ms), but keep even short soft words (>= 220ms)
        if not speech_blocks or phrase_sec < 0.22 or active_blocks < 3:
            return [] if return_alternatives else ""

        pcm_float = self._enhance_soft_voice(speech_blocks, release_thr)
        pad = np.zeros(int(SAMPLE_RATE * 0.10), dtype=np.float32)
        pcm_padded = np.concatenate([pad, pcm_float, pad])
        pcm_bytes = np.clip(pcm_padded * 32767.0, -32768, 32767).astype(np.int16).tobytes()

        audio_data = sr.AudioData(pcm_bytes, SAMPLE_RATE, 2)
        try:
            if bilingual:
                f_vi = _STT_EXECUTOR.submit(self._google_stt_top_with_conf, audio_data, "vi-VN")
                f_en = _STT_EXECUTOR.submit(self._google_stt_top_with_conf, audio_data, "en-US")
                vi_txt, vi_c = f_vi.result(timeout=6.0)
                en_txt, en_c = f_en.result(timeout=6.0)
                if vi_txt and re.search(r"(tắt|dừng|thoát|tạm\s+biệt)", vi_txt, re.I):
                    return vi_txt
                if prefer_en and en_txt and en_c >= 0.55:
                    return en_txt
                if en_txt and (not vi_txt or en_c > vi_c + 0.04):
                    return en_txt
                return vi_txt or en_txt
            if return_alternatives:
                # Standby mode: run vi-VN + en-US IN PARALLEL!
                f_vi = _STT_EXECUTOR.submit(self._google_stt_alts, audio_data, "vi-VN", 8)
                f_en = _STT_EXECUTOR.submit(self._google_stt_alts, audio_data, "en-US", 5) if phrase_sec <= 3.5 else None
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
            # Active conversation: show_all=True recovers soft/quiet Vietnamese phrases much more reliably!
            alts = self._google_stt_alts(audio_data, "vi-VN", 3)
            return alts[0] if alts else ""
        except sr.UnknownValueError:
            return [] if return_alternatives else ""
        except Exception as e:
            log(f"Speech API warning: {e}")
            return [] if return_alternatives else ""


def main():
    _mutex = ensure_single_instance()
    log("=== NEXORA MIPU BACKGROUND DAEMON v4.0.0 SUPER JARVIS ĐÃ KHỞI ĐỘNG (CHẾ ĐỘ ĐỘC LẬP 24/7) ===")
    preload_greeting()
    _start_pc_jarvis_background_workers()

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
    always_chat_mode = False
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
            # Do not compete for Windows mic while Lecture/Meeting Recorder is actively capturing!
            if _PC_MEETING_RECORDER.is_recording():
                time.sleep(0.6)
                continue

            # CONTINUOUS CONVERSATION MODE: Ultra-sensitive whisper ear + 3-minute idle window (or unlimited!)
            if in_conversation:
                if not always_chat_mode and not _DICTATION_MODE:
                    remaining = CONV_IDLE_TIMEOUT_SEC - (time.time() - conv_last_activity)
                    if remaining <= 0.5:
                        log("[Kết thúc phiên hội thoại liên tục do im lặng 3 phút -> quay về chế độ chờ Hey Mipu]")
                        play_chime(587, 440, 65, 90)
                        in_conversation = False
                        continue
                    wait_slice = min(remaining, 10.0)
                else:
                    wait_slice = 10.0

                t_listen_start = time.time()
                if _INTERPRETER_MODE is not None:
                    heard = listener.listen_once(
                        wait_timeout=wait_slice,
                        max_phrase_sec=12.0,
                        silence_stop_sec=0.55,
                        sensitive=True,
                        bilingual=True,
                        prefer_en=(_INTERPRETER_MODE == "en_tutor"),
                    )
                else:
                    heard = listener.listen_once(
                        wait_timeout=wait_slice,
                        max_phrase_sec=14.0 if _DICTATION_MODE else 12.0,
                        silence_stop_sec=0.45 if _DICTATION_MODE else 0.42,
                        sensitive=True,
                    )
                # Real Sleep detection ONLY if listen_once wall time jumped > 28s beyond max possible listen time!
                if (time.time() - t_listen_start) > (wait_slice + 28.0):
                    log("[Phát hiện máy vừa thức dậy từ chế độ Sleep -> tự động khởi tạo lại Micro mượt mà]")
                    in_conversation = False
                    always_chat_mode = False
                    time.sleep(0.8)
                    listener.calibrate_noise(0.6)
                    continue
                if not heard:
                    continue

                conv_last_activity = time.time()
                log(f"[Hội thoại liên tục - Chủ nhân]: {heard}")

                # Toggle unlimited continuous conversation mode on/off by voice
                if CONTINUOUS_ON_RE.search(heard):
                    always_chat_mode = True
                    log("[Bật chế độ giao tiếp liên tục KHÔNG GIỚI HẠN]")
                    speak_female("Dạ em đã bật chế độ giao tiếp liên tục không giới hạn rồi ạ! Chủ nhân cứ nói chuyện tự nhiên bao lâu cũng được, khi nào muốn nghỉ chỉ cần nói Tạm biệt nhé!")
                    conv_last_activity = time.time()
                    play_chime(587, 740, 55, 70)
                    time.sleep(0.22)
                    continue

                if CONTINUOUS_OFF_RE.search(heard):
                    always_chat_mode = False
                    log("[Tắt chế độ không giới hạn -> về mức liên tục 3 phút]")
                    speak_female("Dạ em đã tắt chế độ không giới hạn, nhưng vẫn sẽ lắng nghe liên tục thêm 3 phút sau mỗi câu nói của chủ nhân ạ.")
                    conv_last_activity = time.time()
                    play_chime(587, 740, 55, 70)
                    time.sleep(0.22)
                    continue

                # Check if user said "ngừng lại" -> put Mipu into Standby Sleep Mode with exact requested greeting!
                if SLEEP_MIPU_RE.search(heard):
                    log("[Chủ nhân nói ngừng lại -> Mipu vào chế độ ngủ chờ Mipu / Hey Mipu / Mipu ơi]")
                    listener.close_stream()
                    _DICTATION_MODE = False
                    _INTERPRETER_MODE = None
                    if _PC_VOICE_GAMES.is_playing():
                        _PC_VOICE_GAMES.mode = None
                    speak_female(SLEEP_MIPU_REPLY, allow_barge_in=False)
                    in_conversation = False
                    always_chat_mode = False
                    continue

                # Check if user wants to pause/end continuous conversation
                if END_CHAT_PATTERNS.search(heard):
                    log("[Chủ nhân kết thúc cuộc trò chuyện -> về chế độ chờ]")
                    listener.close_stream()
                    speak_female("Dạ, em Mipu tạm nghỉ chờ chủ nhân nhé! Khi nào cần chủ nhân cứ gọi Hey Mipu ạ.")
                    in_conversation = False
                    always_chat_mode = False
                    continue

                # If user says standalone "Hey Mipu" again during conversation
                if STANDALONE_WAKE.match(heard):
                    listener.close_stream()
                    play_chime(523, 784, 65, 80)
                    speak_female(GREETING_TEXT, use_cached_greeting=True)
                    conv_last_activity = time.time()
                    time.sleep(0.22)
                    continue

                # Strip wake word prefix if user accidentally repeated it
                _, stripped = extract_wake_word(heard)
                query = stripped if stripped else heard

                if not _DICTATION_MODE:
                    play_chime(659, 659, 45, 45)
                reply = _run_and_speak(query)
                if reply and (reply == SLEEP_MIPU_REPLY or "phát trực tiếp video" in reply.lower() or "phát radio trực tuyến" in reply.lower() or "đã mở tiktok" in reply.lower()):
                    log("[Vào chế độ ngủ/chờ Hey Mipu]")
                    in_conversation = False
                    always_chat_mode = False
                    continue
                conv_last_activity = time.time()
                # Skip beep & delay if user interrupted Mipu via Barge-In or in fast Dictation Mode!
                if not _BARGE_INTERRUPTED_FLAG[0] and not _DICTATION_MODE:
                    play_chime(587, 740, 50, 65)
                    time.sleep(0.14)
                continue

            # STANDBY MODE: Soft-voice-ready mic waiting for "Hey Mipu" / "Mipu" OR direct commands
            t_listen_start = time.time()
            alts = listener.listen_once(
                wait_timeout=15.0,
                max_phrase_sec=6.0,
                silence_stop_sec=0.62,
                return_alternatives=True,
                sensitive=False,
            )
            if (time.time() - t_listen_start) > 45.0:
                log("[Phát hiện máy vừa thức dậy từ chế độ Sleep -> tự động khởi tạo lại Micro mượt mà]")
                time.sleep(0.8)
                listener.calibrate_noise(0.6)
                continue
            if not alts:
                continue
            heard = alts[0]
            log(f"[Nghe được]: {heard}" + (f" (khác: {', '.join(alts[1:3])})" if len(alts) > 1 else ""))

            # Hands-free direct commands (tắt/dừng video, giảm/tăng âm lượng, TikTok, hủy tắt máy, mở bài/video...)
            direct_hit = next((a for a in alts if DIRECT_MEDIA_CONTROL_RE.match(a) or DIRECT_PLAY_VIDEO_RE.match(a)), None)
            if direct_hit:
                log(f"[Lệnh nhanh không cần Hey Mipu]: {direct_hit}")
                play_chime(659, 880, 50, 65)
                _run_and_speak(direct_hit)
                time.sleep(0.22)
                continue

            # Hands-free direct "Mở <ứng dụng có thật>" in standby (e.g. "Mở Zalo", "Mở Chrome", "Mở Word", "Mở Cài đặt")
            direct_app_cmd = None
            for alt in alts:
                m_app = DIRECT_OPEN_APP_RE.match(alt)
                if m_app:
                    cand_target = m_app.group(1).strip()
                    if windows_apps.find_app(cand_target, allow_web_fallback=True, nexora_url_fn=get_nexora_web_url):
                        direct_app_cmd = alt
                        break
            if direct_app_cmd:
                log(f"[Mở ứng dụng nhanh không cần Hey Mipu]: {direct_app_cmd}")
                play_chime(659, 880, 50, 65)
                _run_and_speak(direct_app_cmd)
                in_conversation = True
                conv_last_activity = time.time()
                play_chime(587, 740, 50, 65)
                time.sleep(0.22)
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
                if CONTINUOUS_ON_RE.search(inline_cmd):
                    always_chat_mode = True
                    log(f"[Lệnh 1 hơi -> bật giao tiếp liên tục không giới hạn]: {inline_cmd}")
                    speak_female("Dạ em đã bật chế độ giao tiếp liên tục không giới hạn rồi ạ! Chủ nhân cứ nói chuyện tự nhiên bao lâu cũng được nhé!")
                    conv_last_activity = time.time()
                    play_chime(587, 740, 55, 70)
                    time.sleep(0.22)
                    continue
                log(f"[Lệnh 1 hơi -> vào hội thoại liên tục]: {inline_cmd}")
                play_chime(659, 880, 55, 70)
                reply = _run_and_speak(inline_cmd)
                if reply and ("phát trực tiếp video" in reply.lower() or "phát radio trực tuyến" in reply.lower() or "đã mở tiktok" in reply.lower()):
                    in_conversation = False
                    continue
                conv_last_activity = time.time()
                play_chime(587, 740, 55, 70)
                time.sleep(0.22)
            else:
                log(f"[Đánh thức -> vào hội thoại liên tục]: {heard} -> {GREETING_TEXT}")
                listener.close_stream()
                play_chime(523, 784, 65, 80)
                speak_female(GREETING_TEXT, use_cached_greeting=True)
                conv_last_activity = time.time()
                time.sleep(0.22)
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
