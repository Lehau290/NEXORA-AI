import asyncio
import array
import base64
import io
import json
import re
import threading
import time
import wave
from collections import OrderedDict
from datetime import datetime, timedelta
import requests
from requests.adapters import HTTPAdapter
from flask import Blueprint, request, jsonify, Response, stream_with_context
from web_search_service import WebSearchService
from ai_service import get_ai_provider
from config import Config

siri_bp = Blueprint("siri_bp", __name__)

# Shared Keep-Alive HTTP pool for Weather, TTS, Currency, Radio & YouTube
_SIRI_SESSION = requests.Session()
_SIRI_ADAPTER = HTTPAdapter(pool_connections=16, pool_maxsize=32)
_SIRI_SESSION.mount("https://", _SIRI_ADAPTER)
_SIRI_SESSION.mount("http://", _SIRI_ADAPTER)

_CURRENCY_CACHE = {"ts": 0.0, "rates": None}
_WEATHER_CACHE: "OrderedDict[str, tuple]" = OrderedDict()
_RADIO_CACHE: "OrderedDict[str, tuple]" = OrderedDict()
_YOUTUBE_CACHE: "OrderedDict[str, tuple]" = OrderedDict()
_TTS_CACHE: "OrderedDict[str, tuple]" = OrderedDict()

# Cross-Device Phone <-> PC Command Relay (works 24/7 over Render Cloud even when PC local server is OFF!)
_DEVICE_SYNC_TOKEN = "mipu_hau_29092006"
_DEVICE_CMD_LOCK = threading.Lock()
_DEVICE_CMD_QUEUE: "dict[str, list[dict]]" = {}
_DEVICE_CMD_TTL_SEC = 75.0
_HANDOFF_SCREENSHOT_LOCK = threading.Lock()
_HANDOFF_SCREENSHOT: "dict[str, object]" = {"ts": 0.0, "req_id": "", "image_b64": ""}

# 3-Way Persistent Sync (Phone <-> Tablet <-> PC) for Memories, Notes, Reminders, Expenses & Home Address
_SYNC_STATE_LOCK = threading.Lock()
_SYNC_STATE_CACHE: "dict | None" = None


def _default_sync_state() -> dict:
    return {
        "memories": [],
        "deleted_memories": [],
        "notes": [],
        "reminders": [],
        "expenses": [],
        "home_address": "",
        "home_ts": 0.0,
        "updated_at": 0.0,
    }


def _load_sync_state() -> dict:
    global _SYNC_STATE_CACHE
    if _SYNC_STATE_CACHE is not None:
        return _SYNC_STATE_CACHE
    state = _default_sync_state()
    try:
        from database import get_db
        conn = get_db()
        conn.execute(
            "CREATE TABLE IF NOT EXISTS mipu_sync_kv (key TEXT PRIMARY KEY, value_json TEXT NOT NULL, updated_at REAL NOT NULL)"
        )
        row = conn.execute("SELECT value_json FROM mipu_sync_kv WHERE key = 'main'").fetchone()
        conn.commit()
        if row and row[0]:
            loaded = json.loads(row[0])
            if isinstance(loaded, dict):
                state.update(loaded)
    except Exception:
        pass
    _SYNC_STATE_CACHE = state
    return state


def _save_sync_state(state: dict):
    global _SYNC_STATE_CACHE
    state["updated_at"] = time.time()
    _SYNC_STATE_CACHE = state
    try:
        from database import get_db
        conn = get_db()
        conn.execute(
            "CREATE TABLE IF NOT EXISTS mipu_sync_kv (key TEXT PRIMARY KEY, value_json TEXT NOT NULL, updated_at REAL NOT NULL)"
        )
        conn.execute(
            "INSERT OR REPLACE INTO mipu_sync_kv (key, value_json, updated_at) VALUES ('main', ?, ?)",
            (json.dumps(state, ensure_ascii=False), state["updated_at"]),
        )
        conn.commit()
    except Exception:
        pass


def _merge_sync_payload(base: dict, incoming: dict) -> dict:
    """Conflict-free 3-way merge across Realme C53, Xiaomi Redmi Pad 2 9.7 & Windows PC."""
    now = time.time()
    # 1. Deleted memory tombstones (case-insensitive)
    del_set = set(str(x).strip().lower() for x in (base.get("deleted_memories") or []) if str(x).strip())
    for x in (incoming.get("deleted_memories") or []):
        s = str(x).strip().lower()
        if s:
            del_set.add(s)

    # 2. Memories (dedupe by lowercase text, newest ts wins, respect tombstones unless newer re-add)
    mem_map: dict[str, dict] = {}
    for src in (base.get("memories") or [], incoming.get("memories") or []):
        for item in src:
            if isinstance(item, str):
                txt, ts = item.strip(), now
            elif isinstance(item, dict):
                txt = str(item.get("text") or "").strip()
                ts = float(item.get("ts") or 0)
            else:
                continue
            if not txt:
                continue
            k = txt.lower()
            if k in del_set and ts < now - 5.0:
                continue
            if k not in mem_map or ts > mem_map[k]["ts"]:
                mem_map[k] = {"text": txt[:240], "ts": ts}
    # If explicitly in incoming deleted_memories, remove immediately
    inc_del = set(str(x).strip().lower() for x in (incoming.get("deleted_memories") or []) if str(x).strip())
    for dk in inc_del:
        for mk in list(mem_map.keys()):
            if dk == mk or dk in mk:
                mem_map.pop(mk, None)
    memories = sorted(mem_map.values(), key=lambda x: x["ts"], reverse=True)[:60]

    # 3. Quick Notes (dedupe by normalized text)
    note_map: dict[str, dict] = {}
    for src in (base.get("notes") or [], incoming.get("notes") or []):
        for item in src:
            if not isinstance(item, dict):
                continue
            txt = str(item.get("text") or "").strip()
            if not txt:
                continue
            ts = float(item.get("ts") or 0)
            k = txt.lower()[:120]
            if k not in note_map or ts > note_map[k]["ts"]:
                note_map[k] = {
                    "id": str(item.get("id") or f"n_{int(ts)}"),
                    "text": txt[:500],
                    "date": str(item.get("date") or ""),
                    "ts": ts,
                }
    notes = sorted(note_map.values(), key=lambda x: x["ts"], reverse=True)[:80]

    # 4. Timed Reminders (dedupe by id or (hhmm+task), keep active/recent)
    rem_map: dict[str, dict] = {}
    for src in (base.get("reminders") or [], incoming.get("reminders") or []):
        for item in src:
            if not isinstance(item, dict):
                continue
            task = str(item.get("task") or "").strip()
            trig = float(item.get("trigger_ts") or 0)
            if not task or trig <= 0:
                continue
            if trig < now - 86400:
                continue
            rid = int(item.get("id") or (int(trig) % 10000000))
            k = f"{int(trig // 60)}|{task.lower()[:60]}"
            done = bool(item.get("done", False))
            if k not in rem_map:
                rem_map[k] = {
                    "id": rid,
                    "trigger_ts": trig,
                    "hhmm": str(item.get("hhmm") or ""),
                    "task": task[:200],
                    "done": done,
                }
            else:
                rem_map[k]["done"] = bool(rem_map[k]["done"] or done)
    reminders = sorted(rem_map.values(), key=lambda x: x["trigger_ts"])[:40]

    # 5. Expenses & Income (AI Expense Tracker — dedupe by id)
    exp_map: dict[str, dict] = {}
    for src in (base.get("expenses") or [], incoming.get("expenses") or []):
        for item in src:
            if not isinstance(item, dict):
                continue
            amt = int(item.get("amount") or 0)
            if amt <= 0:
                continue
            ts = float(item.get("ts") or 0)
            eid = str(item.get("id") or f"e_{int(ts)}_{amt}")
            if eid not in exp_map:
                exp_map[eid] = {
                    "id": eid,
                    "type": "income" if item.get("type") == "income" else "expense",
                    "amount": amt,
                    "note": str(item.get("note") or "")[:140],
                    "date": str(item.get("date") or ""),
                    "ts": ts,
                }
    expenses = sorted(exp_map.values(), key=lambda x: x["ts"], reverse=True)[:300]

    # 6. Home Address (newest timestamp wins)
    base_home = str(base.get("home_address") or "").strip()
    base_hts = float(base.get("home_ts") or 0)
    inc_home = str(incoming.get("home_address") or "").strip()
    inc_hts = float(incoming.get("home_ts") or 0)
    if inc_home and inc_hts >= base_hts:
        home_address, home_ts = inc_home[:200], inc_hts or now
    else:
        home_address, home_ts = base_home[:200], base_hts

    return {
        "memories": memories,
        "deleted_memories": list(del_set)[-80:],
        "notes": notes,
        "reminders": reminders,
        "expenses": expenses,
        "home_address": home_address,
        "home_ts": home_ts,
        "updated_at": now,
    }


def _cache_get(store: OrderedDict, key: str, ttl: float):
    item = store.get(key)
    if item and (time.time() - item[0]) < ttl:
        store.move_to_end(key)
        return item[1]
    return None


def _cache_set(store: OrderedDict, key: str, value, max_size: int = 64):
    store[key] = (time.time(), value)
    store.move_to_end(key)
    while len(store) > max_size:
        store.popitem(last=False)

VOICE_PRESETS = {
    "cute_vi": {"engine": "google", "tl": "vi"},
    "sweet_vi": {"engine": "google", "tl": "vi"},
    "hoaimy_vi": {"engine": "google", "tl": "vi"},
    "cute_en": {"engine": "google", "tl": "en"},
}

WMO_WEATHER_VI = {
    0: ("Trời quang đãng, nắng đẹp", "☀️"),
    1: ("Ít mây, nắng nhẹ", "🌤️"),
    2: ("Có mây rải rác", "⛅"),
    3: ("Nhiều mây, trời âm u", "☁️"),
    45: ("Có sương mù", "🌫️"),
    48: ("Sương mù dày", "🌫️"),
    51: ("Mưa phùn nhẹ", "🌦️"),
    53: ("Mưa phùn vừa", "🌦️"),
    55: ("Mưa phùn dày", "🌧️"),
    61: ("Mưa nhỏ", "🌦️"),
    63: ("Mưa vừa", "🌧️"),
    65: ("Mưa to", "🌧️"),
    71: ("Tuyết rơi nhẹ", "🌨️"),
    73: ("Tuyết rơi vừa", "🌨️"),
    75: ("Tuyết rơi dày", "❄️"),
    80: ("Mưa rào nhẹ", "🌦️"),
    81: ("Mưa rào vừa", "🌧️"),
    82: ("Mưa rào rất to", "⛈️"),
    95: ("Có dông và sấm sét", "⛈️"),
    96: ("Mưa dông kèm mưa đá nhẹ", "⛈️"),
    99: ("Mưa dông kèm mưa đá lớn", "⛈️"),
}

CITY_ALIASES = {
    "hcm": "Ho Chi Minh City",
    "tphcm": "Ho Chi Minh City",
    "tp hcm": "Ho Chi Minh City",
    "tp.hcm": "Ho Chi Minh City",
    "sài gòn": "Ho Chi Minh City",
    "sai gon": "Ho Chi Minh City",
    "hồ chí minh": "Ho Chi Minh City",
    "hà nội": "Hanoi",
    "ha noi": "Hanoi",
    "đà nẵng": "Da Nang",
    "da nang": "Da Nang",
    "cần thơ": "Can Tho",
    "can tho": "Can Tho",
    "hải phòng": "Hai Phong",
    "hai phong": "Hai Phong",
    "nha trang": "Nha Trang",
    "đà lạt": "Da Lat",
    "da lat": "Da Lat",
    "huế": "Hue",
    "hue": "Hue",
    "vũng tàu": "Vung Tau",
    "vung tau": "Vung Tau",
    "phú quốc": "Phu Quoc",
    "bình dương": "Thu Dau Mot",
    "đồng nai": "Bien Hoa",
}

@siri_bp.route("/weather", methods=["GET"])
def get_live_weather():
    """Live real-time weather using Open-Meteo (free, no API key required)."""
    raw_city = (request.args.get("city") or "Ho Chi Minh City").strip()
    city_key = raw_city.lower().strip(" .,?!-")
    search_name = CITY_ALIASES.get(city_key, raw_city)

    cached_wx = _cache_get(_WEATHER_CACHE, search_name.lower(), ttl=600.0)
    if cached_wx:
        return jsonify(cached_wx)

    try:
        geo_res = _SIRI_SESSION.get(
            "https://geocoding-api.open-meteo.com/v1/search",
            params={"name": search_name, "count": 1, "language": "vi", "format": "json"},
            timeout=10
        )
        geo_data = geo_res.json() if geo_res.status_code == 200 else {}
        results = geo_data.get("results") or []

        if not results:
            # Fallback to Ho Chi Minh City coordinates
            lat, lon, display_name, country = 10.8231, 106.6297, raw_city or "TP. Hồ Chí Minh", "Việt Nam"
        else:
            top = results[0]
            lat = top["latitude"]
            lon = top["longitude"]
            display_name = top.get("name", raw_city)
            country = top.get("country", "")

        wx_res = _SIRI_SESSION.get(
            "https://api.open-meteo.com/v1/forecast",
            params={
                "latitude": lat,
                "longitude": lon,
                "current": "temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m",
                "daily": "temperature_2m_max,temperature_2m_min,precipitation_probability_max",
                "timezone": "auto",
                "forecast_days": 1
            },
            timeout=10
        )
        if wx_res.status_code != 200:
            return jsonify({"success": False, "error": "Không thể kết nối máy chủ thời tiết."}), 502

        wx = wx_res.json()
        cur = wx.get("current", {})
        daily = wx.get("daily", {})
        code = int(cur.get("weather_code", 0))
        desc, icon = WMO_WEATHER_VI.get(code, ("Thời tiết ổn định", "🌤️"))

        payload = {
            "success": True,
            "location": f"{display_name}, {country}".strip(", "),
            "temperature": round(cur.get("temperature_2m", 0), 1),
            "feels_like": round(cur.get("apparent_temperature", 0), 1),
            "humidity": cur.get("relative_humidity_2m", 0),
            "wind_speed": round(cur.get("wind_speed_10m", 0), 1),
            "description": desc,
            "icon": icon,
            "temp_max": round((daily.get("temperature_2m_max") or [0])[0], 1),
            "temp_min": round((daily.get("temperature_2m_min") or [0])[0], 1),
            "rain_chance": (daily.get("precipitation_probability_max") or [0])[0],
        }
        _cache_set(_WEATHER_CACHE, search_name.lower(), payload, max_size=40)
        return jsonify(payload)
    except Exception as e:
        return jsonify({"success": False, "error": f"Lỗi tra cứu thời tiết: {str(e)}"}), 500


@siri_bp.route("/smarthome/webhook", methods=["POST"])
def trigger_smarthome_webhook():
    """Optional webhook bridge to control real HomeKit/Matter/Home Assistant/IFTTT devices."""
    from auth import token_required
    @token_required
    def handle():
        data = request.get_json() or {}
        webhook_url = (data.get("webhook_url") or "").strip()
        payload = data.get("payload") or {}
        bearer_token = (data.get("bearer_token") or "").strip()

        if not webhook_url or not (webhook_url.startswith("https://") or webhook_url.startswith("http://")):
            return jsonify({"success": False, "error": "URL Webhook không hợp lệ (cần bắt đầu bằng http:// hoặc https://)."}), 400

        headers = {"Content-Type": "application/json"}
        if bearer_token:
            headers["Authorization"] = f"Bearer {bearer_token}"

        try:
            r = requests.post(webhook_url, json=payload, headers=headers, timeout=8)
            return jsonify({
                "success": 200 <= r.status_code < 300,
                "status_code": r.status_code,
                "message": "Đã gửi lệnh tới thiết bị nhà thông minh!" if 200 <= r.status_code < 300 else f"Thiết bị phản hồi mã {r.status_code}"
            })
        except Exception as e:
            return jsonify({"success": False, "error": f"Không kết nối được webhook: {str(e)}"}), 502

    return handle()


async def _synthesize_edge_tts(text: str, voice: str, rate: str, pitch: str) -> bytes:
    import edge_tts
    comm = edge_tts.Communicate(text, voice=voice, rate=rate, pitch=pitch)
    chunks = []
    async for ch in comm.stream():
        if ch.get("type") == "audio":
            chunks.append(ch["data"])
    return b"".join(chunks)


def _split_tts_segments(text: str, max_len: int = 180):
    sentences = [s.strip() for s in re.split(r"(?<=[.!?;,\n])\s+", text) if s.strip()]
    segments = []
    buf = ""
    for s in sentences:
        if len(buf) + len(s) + 1 <= max_len:
            buf = f"{buf} {s}".strip()
        else:
            if buf:
                segments.append(buf)
            if len(s) <= max_len:
                buf = s
            else:
                words = s.split()
                sub = ""
                for w in words:
                    if len(sub) + len(w) + 1 > max_len:
                        if sub:
                            segments.append(sub)
                        sub = w
                    else:
                        sub = f"{sub} {w}".strip()
                buf = sub
    if buf:
        segments.append(buf)
    return segments or [text[:max_len]]


def _synthesize_google_female_tts(text: str, tl: str = "vi") -> bytes:
    cache_key = f"{tl}:{text}"
    cached = _cache_get(_TTS_CACHE, cache_key, ttl=3600.0)
    if cached:
        return cached

    audio_parts = []
    headers = {"User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"}
    for seg in _split_tts_segments(text, 180):
        r = _SIRI_SESSION.get(
            "https://translate.google.com/translate_tts",
            params={"ie": "UTF-8", "client": "tw-ob", "tl": tl, "q": seg},
            headers=headers,
            timeout=8
        )
        if r.status_code == 200 and r.content:
            audio_parts.append(r.content)
    data = b"".join(audio_parts)
    if data and len(text) <= 260:
        _cache_set(_TTS_CACHE, cache_key, data, max_size=64)
    return data


def _resample_cute_pcm16(pcm_bytes: bytes, factor: float = 1.055) -> bytes:
    """Gentle +5.5% bright youthful cute sparkle resample -> standard 24kHz PCM (100% hardware-safe!)."""
    if not pcm_bytes or abs(factor - 1.0) < 0.005:
        return pcm_bytes
    src = array.array("h")
    src.frombytes(pcm_bytes[: len(pcm_bytes) - (len(pcm_bytes) % 2)])
    n_in = len(src)
    if n_in < 4:
        return pcm_bytes
    n_out = max(2, int(n_in / factor))
    out = array.array("h", [0]) * n_out
    max_idx = n_in - 1
    for i in range(n_out):
        pos = i * factor
        idx = int(pos)
        if idx >= max_idx:
            out[i] = src[max_idx]
        else:
            frac = pos - idx
            out[i] = int(src[idx] + (src[idx + 1] - src[idx]) * frac)
    return out.tobytes()


def _pcm24k_to_wav(pcm_bytes: bytes, sample_rate: int = 24000, cute_factor: float = 1.055) -> bytes:
    processed = _resample_cute_pcm16(pcm_bytes, factor=cute_factor)
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wf:
        wf.setnchannels(1)
        wf.setsampwidth(2)
        wf.setframerate(sample_rate)
        wf.writeframes(processed)
    return buf.getvalue()


def _synthesize_gemini_sweet_tts(text: str, voice_name: str = "Zephyr", api_key: str = "") -> bytes:
    """Studio-grade super-cute, bright, bubbly, sweet Vietnamese girl voice (Gemini 2.5 Native Zephyr 24kHz HD WAV)."""
    clean = (text or "").strip()
    if not clean:
        return b""
    key = (api_key or Config.GEMINI_API_KEY or "").strip()
    if not key:
        return b""

    cache_key = f"gemini_cute_v4:{voice_name}:{clean}"
    cached = _cache_get(_TTS_CACHE, cache_key, ttl=3600.0)
    if cached:
        return cached

    prompt = f"Say in a super cute, bright, bubbly, playful, sweet smiling young Vietnamese girl voice: {clean[:380]}"
    payload = {
        "contents": [{"parts": [{"text": prompt}]}],
        "generationConfig": {
            "responseModalities": ["AUDIO"],
            "speechConfig": {
                "voiceConfig": {
                    "prebuiltVoiceConfig": {"voiceName": voice_name}
                }
            },
        },
    }
    try:
        r = _SIRI_SESSION.post(
            f"https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent?key={key}",
            json=payload,
            timeout=(3.5, 7.5),
        )
        if r.status_code == 200:
            j = r.json()
            parts = (((j.get("candidates") or [{}])[0].get("content") or {}).get("parts") or [])
            for p in parts:
                inline = p.get("inlineData") or {}
                b64 = inline.get("data")
                if b64:
                    pcm = base64.b64decode(b64)
                    if len(pcm) >= 1600:
                        wav_bytes = _pcm24k_to_wav(pcm, sample_rate=24000, cute_factor=1.055)
                        if len(clean) <= 260:
                            _cache_set(_TTS_CACHE, cache_key, wav_bytes, max_size=64)
                        return wav_bytes
    except Exception:
        pass
    return b""


@siri_bp.route("/tts", methods=["POST"])
def synthesize_cute_female_voice():
    """Unified single-voice unlimited cute female Vietnamese TTS (0.35s, zero daily quota, 100% consistent!)."""
    data = request.get_json() or {}
    text = (data.get("text") or "").strip()
    style = (data.get("style") or "cute_vi").strip()
    lang = (data.get("lang") or "vi-VN").strip().lower()

    if not text:
        return jsonify({"success": False, "error": "Thiếu nội dung cần đọc."}), 400

    text = text[:1000]
    if style not in VOICE_PRESETS:
        style = "cute_en" if lang.startswith("en") else "cute_vi"
    preset = VOICE_PRESETS[style]

    try:
        audio_bytes = _synthesize_google_female_tts(text, tl=preset.get("tl", "vi"))
    except Exception as e:
        return jsonify({"success": False, "error": f"Lỗi tổng hợp giọng nữ: {str(e)}"}), 502

    if not audio_bytes:
        return jsonify({"success": False, "error": "Không tạo được dữ liệu âm thanh."}), 502

    return Response(
        audio_bytes,
        mimetype="audio/mpeg",
        headers={"Cache-Control": "no-store"}
    )


@siri_bp.route("/search", methods=["GET"])
def live_web_search():
    """Live Internet & Google News search endpoint."""
    q = (request.args.get("q") or "").strip()
    if not q:
        return jsonify({"success": False, "error": "Thiếu từ khóa tìm kiếm."}), 400
    results = WebSearchService.search(q, max_results=6, fetch_top_page=True)
    return jsonify({"success": True, "query": q, "results": results, "count": len(results)})


@siri_bp.route("/currency", methods=["GET"])
def live_currency_rates():
    """Free live VND exchange rates cached for 30 minutes."""
    now = time.time()
    if _CURRENCY_CACHE["rates"] and (now - _CURRENCY_CACHE["ts"]) < 1800:
        return jsonify({"success": True, "rates_to_vnd": _CURRENCY_CACHE["rates"], "cached": True})

    try:
        r = _SIRI_SESSION.get("https://open.er-api.com/v6/latest/VND", timeout=8)
        if r.status_code == 200:
            raw = r.json().get("rates", {})
            rates_to_vnd = {"vnd": 1.0}
            for code in ("USD", "EUR", "GBP", "JPY", "KRW", "CNY", "AUD", "SGD", "THB"):
                v = raw.get(code)
                if v and v > 0:
                    rates_to_vnd[code.lower()] = round(1.0 / v, 4)
            _CURRENCY_CACHE["rates"] = rates_to_vnd
            _CURRENCY_CACHE["ts"] = now
            return jsonify({"success": True, "rates_to_vnd": rates_to_vnd, "cached": False})
    except Exception:
        pass

    return jsonify({
        "success": True,
        "rates_to_vnd": {"vnd": 1.0, "usd": 26000.0, "eur": 28000.0, "jpy": 170.0, "krw": 18.5, "cny": 3600.0, "gbp": 33000.0},
        "cached": False
    })


# ============================================================
# ONLINE AUDIO & LIVE RADIO STREAMING APIs (Zero API Key)
# ============================================================
RADIO_MIRRORS = [
    "https://de1.api.radio-browser.info/json/stations/search",
    "https://fi1.api.radio-browser.info/json/stations/search",
    "https://at1.api.radio-browser.info/json/stations/search",
]

FALLBACK_STATIONS = [
    {"id": "fb-rfi-vi", "name": "RFI Tiếng Việt (Live)", "url": "https://rfienvietnamien64k.ice.infomaniak.ch/rfienvietnamien-64.mp3", "tags": "vietnam,news", "codec": "MP3", "bitrate": 64, "country": "Vietnam", "category": "vietnam"},
    {"id": "fb-tnt-vi", "name": "TNT Vietnamese Radio (Live)", "url": "https://cast4.servcast.net/proxy/longpham2/stream", "tags": "vietnam,music", "codec": "MP3", "bitrate": 64, "country": "Vietnam", "category": "vietnam"},
    {"id": "fb-lofi-1", "name": "North LoFi FM (192kbps)", "url": "https://lofifm.ru/listen/north_lofi_fm/radio.mp3", "tags": "lofi,chill,study", "codec": "MP3", "bitrate": 192, "country": "Global", "category": "lofi"},
    {"id": "fb-lofi-2", "name": "4YOU.fm Lofi & Chill (320kbps)", "url": "https://myradio24.org/2455", "tags": "lofi,chill", "codec": "MP3", "bitrate": 320, "country": "Global", "category": "lofi"},
    {"id": "fb-lofi-3", "name": "Retro Lofi Chiptune Radio", "url": "https://a5.asurahosting.com:8150/radio.mp3", "tags": "lofi,retro", "codec": "MP3", "bitrate": 128, "country": "Global", "category": "lofi"},
    {"id": "fb-pop-1", "name": "Radio Armisa Pop Hits", "url": "https://onair.armisa.it/listen/armisa/radio.mp3", "tags": "pop,hits", "codec": "MP3", "bitrate": 128, "country": "Global", "category": "pop"},
    {"id": "fb-pop-2", "name": "EuroDance 90 Non-stop", "url": "https://stream-eurodance90.fr/radio/8000/128.mp3", "tags": "pop,dance", "codec": "MP3", "bitrate": 128, "country": "France", "category": "pop"},
]

CATEGORY_QUERY_MAP = {
    "vietnam": {"countrycode": "VN"},
    "lofi": {"tag": "lofi"},
    "chill": {"tag": "chillout"},
    "pop": {"tag": "pop"},
    "piano": {"tag": "piano"},
    "jazz": {"tag": "jazz"},
    "kpop": {"tag": "kpop"},
    "classical": {"tag": "classical"},
    "news": {"tag": "news"},
}


@siri_bp.route("/audio/stations", methods=["GET"])
def list_online_audio_stations():
    """Fetch live, browser-compatible HTTPS online radio & music streams."""
    category = (request.args.get("category") or "lofi").strip().lower()
    query = (request.args.get("q") or "").strip()

    radio_key = f"{category}|{query.lower()}"
    cached_radio = _cache_get(_RADIO_CACHE, radio_key, ttl=300.0)
    if cached_radio:
        return jsonify(cached_radio)

    params = {"limit": 18, "order": "votes", "reverse": "true", "hidebroken": "true"}
    if query:
        params["name"] = query
    elif category in CATEGORY_QUERY_MAP:
        params.update(CATEGORY_QUERY_MAP[category])
    else:
        params["tag"] = category

    stations = []
    for mirror in RADIO_MIRRORS:
        try:
            r = _SIRI_SESSION.get(mirror, params=params, headers={"User-Agent": "NexoraAI/2.5"}, timeout=5)
            if r.status_code != 200:
                continue
            for item in r.json():
                url = (item.get("url_resolved") or item.get("url") or "").strip()
                codec = (item.get("codec") or "").upper()
                # Strictly allow native HTML5 HTTPS streams (exclude HLS m3u8 / pls that fail on desktop Chrome <audio>)
                if not url.startswith("https://"):
                    continue
                if any(ext in url.lower() for ext in (".m3u8", ".pls", ".asx", "playlist.m3u")):
                    continue
                if item.get("lastcheckok") != 1:
                    continue
                if codec and codec not in ("MP3", "AAC", "AAC+", "OGG", "OPUS", "UNKNOWN"):
                    continue
                stations.append({
                    "id": item.get("stationuuid") or url,
                    "name": (item.get("name") or "Live Stream").strip()[:60],
                    "url": url,
                    "favicon": item.get("favicon") or "",
                    "tags": (item.get("tags") or category)[:60],
                    "codec": codec or "MP3",
                    "bitrate": item.get("bitrate") or 128,
                    "country": item.get("country") or "Global",
                    "category": category,
                })
                if len(stations) >= 10:
                    break
            if stations:
                break
        except Exception:
            continue

    # Merge reliable fallback stations if mirror returned few/none
    if len(stations) < 3:
        existing_urls = {s["url"] for s in stations}
        for fb in FALLBACK_STATIONS:
            if fb["url"] not in existing_urls and (not query or query.lower() in fb["name"].lower() or query.lower() in fb["tags"].lower()):
                if category in ("vietnam", "lofi", "pop") and fb["category"] == category:
                    stations.append(fb)
        if not stations:
            stations = FALLBACK_STATIONS[:6]

    payload = {"success": True, "category": category, "query": query, "stations": stations, "count": len(stations)}
    _cache_set(_RADIO_CACHE, radio_key, payload, max_size=32)
    return jsonify(payload)


def fetch_youtube_videos(query: str, limit: int = 8):
    """Search YouTube live and return direct watch/embed tracks (zero API key, 5-min TTL cached)."""
    q = (query or "").strip()
    if not q:
        return []
    yt_key = f"{q.lower()}|{limit}"
    cached_yt = _cache_get(_YOUTUBE_CACHE, yt_key, ttl=300.0)
    if cached_yt is not None:
        return cached_yt

    r = _SIRI_SESSION.get(
        "https://www.youtube.com/results",
        params={"search_query": q},
        headers={
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36",
            "Accept-Language": "vi-VN,vi;q=0.9,en;q=0.8",
        },
        timeout=8,
    )
    html_str = r.text
    # Extract videoId + title pairs cleanly from ytInitialData JSON embedded in YouTube HTML
    pattern = re.compile(
        r'"videoRenderer":\{"videoId":"([a-zA-Z0-9_-]{11})".*?"title":\{"runs":\[\{"text":"([^"]+)"\}\]',
        re.DOTALL,
    )
    tracks = []
    seen = set()
    for vid, raw_title in pattern.findall(html_str):
        if vid in seen:
            continue
        seen.add(vid)
        try:
            title = json.loads(f'"{raw_title}"')
        except Exception:
            title = raw_title
        tracks.append({
            "videoId": vid,
            "title": title[:90],
            "thumbnail": f"https://i.ytimg.com/vi/{vid}/hqdefault.jpg",
            "embedUrl": f"https://www.youtube.com/embed/{vid}?autoplay=1&enablejsapi=1&playsinline=1&rel=0",
            "watchUrl": f"https://www.youtube.com/watch?v={vid}",
        })
        if len(tracks) >= limit:
            break

    # Simple regex fallback if YouTube slightly changed JSON layout
    if not tracks:
        for vid in list(dict.fromkeys(re.findall(r'"videoId":"([a-zA-Z0-9_-]{11})"', html_str)))[:min(6, limit)]:
            tracks.append({
                "videoId": vid,
                "title": f"{q} (YouTube)",
                "thumbnail": f"https://i.ytimg.com/vi/{vid}/hqdefault.jpg",
                "embedUrl": f"https://www.youtube.com/embed/{vid}?autoplay=1&enablejsapi=1&playsinline=1&rel=0",
                "watchUrl": f"https://www.youtube.com/watch?v={vid}",
            })
    if tracks:
        _cache_set(_YOUTUBE_CACHE, yt_key, tracks, max_size=64)
    return tracks


@siri_bp.route("/audio/youtube", methods=["GET"])
def search_youtube_audio():
    """Search YouTube songs live to stream directly inside NEXORA Online Audio Player."""
    q = (request.args.get("q") or "").strip()
    if not q:
        return jsonify({"success": False, "error": "Thiếu tên bài hát hoặc ca sĩ."}), 400

    try:
        tracks = fetch_youtube_videos(q, limit=8)
        return jsonify({"success": True, "query": q, "tracks": tracks, "count": len(tracks)})
    except Exception as e:
        return jsonify({"success": False, "error": f"Không tìm được bài hát trực tuyến: {str(e)}"}), 502


# ============================================================
# WINDOWS PC POWER CONTROLS (SLEEP / SHUTDOWN / CANCEL / WAKE & WoL)
# ============================================================
def _is_local_or_lan_request() -> bool:
    ip = (request.remote_addr or "").strip()
    if ip in ("127.0.0.1", "::1", "localhost"):
        return True
    return ip.startswith(("192.168.", "10.", "172.16.", "172.17.", "172.18.", "172.19.", "172.2", "172.30.", "172.31."))


@siri_bp.route("/system/network-info", methods=["GET"])
def get_system_network_info():
    """Return local PC MAC & LAN IP for Wake-on-LAN setup."""
    from system_power import get_local_network_info
    if not _is_local_or_lan_request():
        return jsonify({"success": False, "is_local": False, "error": "Chỉ khả dụng khi chạy NEXORA AI trên máy tính cục bộ."})
    info = get_local_network_info()
    info["success"] = True
    info["is_local"] = True
    return jsonify(info)


@siri_bp.route("/system/power", methods=["POST"])
def control_system_power():
    """Execute Sleep / Shutdown / Restart / Cancel Shutdown / Wake Screen / Wake-on-LAN / Wake Timer."""
    from auth import token_required
    from system_power import (
        is_windows, sleep_pc, shutdown_pc, restart_pc,
        cancel_shutdown, wake_screen, send_wol_magic_packet,
        schedule_wake_timer, get_local_network_info
    )

    @token_required
    def handle():
        data = request.get_json() or {}
        action = (data.get("action") or "").strip().lower()

        if action == "wol":
            mac = (data.get("mac_address") or "").strip()
            if not mac and _is_local_or_lan_request():
                mac = get_local_network_info().get("mac_address", "")
            res = send_wol_magic_packet(mac, broadcast_ip=data.get("broadcast_ip") or "255.255.255.255")
            return jsonify(res), (200 if res.get("success") else 400)

        if not is_windows() or not _is_local_or_lan_request():
            return jsonify({
                "success": False,
                "error": "Lệnh điều khiển nguồn (Sleep / Tắt máy / Bật máy) chỉ chạy được trên máy tính Windows cục bộ (http://localhost:5000) hoặc qua trợ lý Seri chạy ngầm trên máy bạn."
            }), 400

        if action == "sleep":
            res = sleep_pc(delay_sec=float(data.get("delay_sec", 1.2)))
            return jsonify(res)
        if action == "shutdown":
            res = shutdown_pc(delay_sec=int(data.get("delay_sec", 15)))
            return jsonify(res)
        if action == "restart":
            res = restart_pc(delay_sec=int(data.get("delay_sec", 15)))
            return jsonify(res)
        if action == "cancel_shutdown":
            res = cancel_shutdown()
            return jsonify(res)
        if action == "wake_screen":
            res = wake_screen()
            return jsonify(res)
        if action == "wake_timer":
            res = schedule_wake_timer(int(data.get("delay_seconds", 60)))
            return jsonify(res)

        return jsonify({"success": False, "error": f"Hành động nguồn không hợp lệ: {action}"}), 400

    return handle()


# ============================================================
# STANDALONE MOBILE / TABLET MIPU VOICE CHAT (Realme C53 & Redmi Pad 2 9.7)
# Works 24/7 on Cloud HTTPS with real-time SSE streaming & zero login friction!
# ============================================================
_MIPU_CREATOR_REPLY = "Người cha đáng kính của tôi tên Lê Trung Hậu, sinh ngày 29 tháng 9 năm 2006."
_MIPU_CREATOR_RE = re.compile(
    r"(?:(?:người\s+(?:đã\s+)?tạo|ai\s+(?:là\s+người\s+)?(?:đã\s+)?(?:tạo|làm|viết|lập\s+trình|phát\s+triển|sinh|sáng\s+tạo)|cha\s+đẻ|cha\s+của|bố\s+của|tác\s+giả).*(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot|ai\s+này)|"
    r"(?:bạn|em|mipu|mi\s*pu|m[iíì]\s*p[uúù]|mibu|nexora|trợ\s+lý|chatbot).*(?:do\s+ai\s+tạo|được\s+ai\s+tạo|ai\s+tạo\s+ra|người\s+tạo\s+ra.*là\s+ai|cha\s+đẻ.*là\s+ai)|"
    r"who\s+(?:created|made|built|invented|developed)\s+(?:you|mipu|nexora)|who\s+is\s+your\s+(?:creator|father|maker|author))",
    re.I,
)


@siri_bp.route("/device-cmd", methods=["POST"])
def push_cross_device_command():
    """Queue a voice command from Phone -> PC (or PC -> Phone) via Render Cloud Relay."""
    data = request.get_json(silent=True) or {}
    token = (data.get("token") or "").strip()
    if token != _DEVICE_SYNC_TOKEN:
        return jsonify({"success": False, "error": "Unauthorized device sync token."}), 403

    target = (data.get("target") or "pc").strip().lower()[:24]
    command = (data.get("command") or "").strip()[:1200]
    source = (data.get("source") or "android").strip()[:24]
    if not command:
        return jsonify({"success": False, "error": "Thiếu nội dung lệnh."}), 400

    now = time.time()
    with _DEVICE_CMD_LOCK:
        q = [item for item in _DEVICE_CMD_QUEUE.get(target, []) if (now - item["ts"]) <= _DEVICE_CMD_TTL_SEC]
        q.append({"ts": now, "command": command, "source": source})
        if len(q) > 12:
            q = q[-12:]
        _DEVICE_CMD_QUEUE[target] = q
        count = len(q)

    return jsonify({"success": True, "target": target, "queued": count})


@siri_bp.route("/device-cmd/poll", methods=["GET"])
def poll_cross_device_commands():
    """Poll & pop pending remote commands for target device (called every 4s by standalone PC Mipu)."""
    token = (request.args.get("token") or "").strip()
    if token != _DEVICE_SYNC_TOKEN:
        return jsonify({"success": False, "error": "Unauthorized device sync token."}), 403

    target = (request.args.get("target") or "pc").strip().lower()[:24]
    now = time.time()
    with _DEVICE_CMD_LOCK:
        raw = _DEVICE_CMD_QUEUE.pop(target, [])
        fresh = [item for item in raw if (now - item["ts"]) <= _DEVICE_CMD_TTL_SEC]

    return jsonify({"success": True, "target": target, "commands": fresh})


@siri_bp.route("/sync/state", methods=["GET"])
def get_mipu_sync_state():
    """Fetch unified 3-way synced state (Memories, Notes, Reminders, Expenses, Home Address)."""
    token = (request.args.get("token") or "").strip()
    if token != _DEVICE_SYNC_TOKEN:
        return jsonify({"success": False, "error": "Unauthorized sync token."}), 403
    with _SYNC_STATE_LOCK:
        st = _load_sync_state()
        return jsonify({"success": True, "state": st})


@siri_bp.route("/sync/merge", methods=["POST"])
def merge_mipu_sync_state():
    """Merge & persist Memories, Notes, Reminders, Expenses & Home Address across Phone, Tablet & PC."""
    data = request.get_json(silent=True) or {}
    token = (data.get("token") or "").strip()
    if token != _DEVICE_SYNC_TOKEN:
        return jsonify({"success": False, "error": "Unauthorized sync token."}), 403
    with _SYNC_STATE_LOCK:
        cur = _load_sync_state()
        merged = _merge_sync_payload(cur, data)
        _save_sync_state(merged)
        return jsonify({"success": True, "state": merged})


@siri_bp.route("/handoff/screenshot", methods=["POST"])
def upload_handoff_screenshot():
    """PC Mipu uploads a fresh desktop JPEG screenshot for instant viewing on Phone/Tablet."""
    data = request.get_json(silent=True) or {}
    token = (data.get("token") or "").strip()
    if token != _DEVICE_SYNC_TOKEN:
        return jsonify({"success": False, "error": "Unauthorized token."}), 403
    b64 = (data.get("image_b64") or "").strip()
    if len(b64) < 200 or len(b64) > 3_000_000:
        return jsonify({"success": False, "error": "Ảnh không hợp lệ."}), 400
    now = time.time()
    with _HANDOFF_SCREENSHOT_LOCK:
        _HANDOFF_SCREENSHOT["ts"] = now
        _HANDOFF_SCREENSHOT["req_id"] = str(data.get("req_id") or "")[:40]
        _HANDOFF_SCREENSHOT["image_b64"] = b64
    return jsonify({"success": True, "ts": now})


@siri_bp.route("/handoff/screenshot", methods=["GET"])
def fetch_handoff_screenshot():
    """Phone/Tablet fetches the latest PC desktop screenshot if newer than after_ts."""
    token = (request.args.get("token") or "").strip()
    if token != _DEVICE_SYNC_TOKEN:
        return jsonify({"success": False, "error": "Unauthorized token."}), 403
    after_ts = float(request.args.get("after_ts") or 0)
    now = time.time()
    with _HANDOFF_SCREENSHOT_LOCK:
        ts = float(_HANDOFF_SCREENSHOT.get("ts") or 0.0)
        b64 = str(_HANDOFF_SCREENSHOT.get("image_b64") or "")
        if b64 and ts > after_ts and (now - ts) <= 180.0:
            return jsonify({"success": True, "ready": True, "ts": ts, "image_b64": b64})
    return jsonify({"success": True, "ready": False, "ts": 0.0})


@siri_bp.route("/mipu-chat", methods=["POST"])
def mipu_mobile_chat():
    """Low-latency SSE/JSON voice chat endpoint for Mipu Mobile/Tablet PWA (works independently of desktop server!)."""
    data = request.get_json() or {}
    prompt = (data.get("message") or "").strip()
    history = data.get("history") or []
    device_name = (data.get("device") or "điện thoại Android").strip()[:60]
    location_context = (data.get("locationContext") or "").strip()[:320]
    memory_context = (data.get("memoryContext") or "").strip()[:1200]
    want_stream = bool(data.get("stream", True))

    if not prompt:
        return jsonify({"success": False, "error": "Thiếu câu hỏi."}), 400

    p_low = prompt.lower()

    # Instant 0ms local answers (Creator / Current Date & Time)
    instant_answer = None
    if _MIPU_CREATOR_RE.search(prompt):
        instant_answer = f"Dạ, {_MIPU_CREATOR_REPLY} Chủ nhân còn muốn hỏi gì về em nữa không ạ?"
    elif re.search(r"(mấy giờ|bây giờ là mấy|hôm nay.*(thứ mấy|ngày bao nhiêu|ngày mấy|ngày gì)|ngày mai.*(thứ mấy|ngày bao nhiêu|ngày mấy|ngày gì))", p_low):
        days = ["Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy", "Chủ Nhật"]
        now = datetime.utcnow() + timedelta(hours=7)  # Vietnam GMT+7 even on Cloud Render UTC servers!
        if "ngày mai" in p_low:
            dt = now + timedelta(days=1)
            instant_answer = f"Dạ ngày mai là {days[dt.weekday()]}, ngày {dt.day} tháng {dt.month} năm {dt.year} ạ. Chủ nhân có lịch gì cho ngày mai không ạ?"
        elif "mấy giờ" in p_low or "bây giờ" in p_low:
            instant_answer = f"Dạ bây giờ là {now.hour} giờ {now.minute:02d} phút, {days[now.weekday()]} ngày {now.day} tháng {now.month} năm {now.year} ạ. Chủ nhân cần em hẹn giờ hay giúp gì nữa không ạ?"
        else:
            instant_answer = f"Dạ hôm nay là {days[now.weekday()]}, ngày {now.day} tháng {now.month} năm {now.year} ạ. Chủ nhân muốn em xem thời tiết hay tin tức hôm nay không ạ?"

    if instant_answer:
        if not want_stream:
            return jsonify({"success": True, "reply": instant_answer, "citations": []})
        def _gen_instant():
            yield f"data: {json.dumps({'chunk': instant_answer}, ensure_ascii=False)}\n\n"
            yield f"data: {json.dumps({'done': True, 'reply': instant_answer, 'citations': []}, ensure_ascii=False)}\n\n"
        return Response(stream_with_context(_gen_instant()), mimetype="text/event-stream", headers={"Cache-Control": "no-cache"})

    # Fast live Google/Web search when needed
    web_ctx, web_cits = "", []
    try:
        force_web = bool(re.search(
            r"(tra google|tìm trên google|tìm kiếm|google|giá vàng|tỷ giá|tin tức|hôm nay|mới nhất|"
            r"chủ tịch|thủ tướng|tổng bí thư|tổng thống|lãnh đạo|thời sự|kết quả|xổ số|giá xăng|giá đô)",
            p_low,
        ))
        search_q = prompt
        if re.search(r"(chủ tịch nước|thủ tướng|tổng bí thư)", p_low) and not re.search(r"(việt nam|mỹ|trung quốc|nga|pháp|nhật|hàn)", p_low):
            search_q = f"{prompt} Việt Nam"
        web_ctx, web_cits = WebSearchService.build_web_context(search_q, force=force_web, fast_mode=True)
    except Exception:
        pass

    now_vn = datetime.utcnow() + timedelta(hours=7)
    days_vi = ["Thứ Hai", "Thứ Ba", "Thứ Tư", "Thứ Năm", "Thứ Sáu", "Thứ Bảy", "Chủ Nhật"]
    now_str = f"{now_vn.hour} giờ {now_vn.minute:02d} phút, {days_vi[now_vn.weekday()]} ngày {now_vn.day} tháng {now_vn.month} năm {now_vn.year}"

    loc_bit = f"{location_context} " if location_context else ""
    sys_prompt = (
        f"Bạn là Mipu — một cô trợ lý giọng nói tiếng Việt siêu dễ thương, cute, nhí nhảnh, ngọt ngào và đáng yêu y như người thật đang tâm sự cùng chủ nhân trên {device_name}. "
        f"Thời gian hiện tại ở Việt Nam là {now_str}. {loc_bit}"
        "PHONG CÁCH SIÊU CUTE, NHANH GỌN, CHÍNH XÁC & CHỦ ĐỘNG HỎI LẠI: "
        "Xưng 'em' hoặc 'Mipu', gọi người dùng là 'chủ nhân'. Bám sát mạch hội thoại liền trước. "
        "ĐỘ CHÍNH XÁC TUYỆT ĐỐI: Luôn đưa ra thông tin, kiến thức, số liệu, ngày tháng thật chính xác, bám sát dữ liệu tra cứu nếu có, tuyệt đối không bịa đặt. "
        "Dùng giọng điệu thật dễ thương, tươi vui, nhí nhảnh, ngọt ngào và ấm áp (như 'dạ vâng nè', 'nha chủ nhân ơi', 'úi chà', 'cưng ghê', 'hí hí', 'nè', 'nhé', 'á'). "
        "TUYỆT ĐỐI KHÔNG nói kiểu máy móc hay lặp lại khuôn mẫu như lúc nào cũng mở đầu 'Dạ thưa chủ nhân' hay câu nào cũng kết thúc 'Chủ nhân cần em giúp gì thêm không ạ?'. "
        "Khi trò chuyện bình thường, TUYỆT ĐỐI KHÔNG tự nói các câu 'chờ em tra thông tin' hay 'để em tra cứu'. "
        "Trả lời THẲNG VÀO TRỌNG TÂM: câu đầu tiên thật ngắn gọn (dưới 15 từ) đưa ngay đáp án chính xác, sau đó mới nối tiếp 1 câu trò chuyện dễ thương và 1 câu hỏi lại; KHÔNG dùng markdown hay gạch đầu dòng. "
        "LUÔN CHỦ ĐỘNG HỎI LẠI CHỦ NHÂN: Ở cuối câu trả lời, hãy luôn đặt 1 câu hỏi ngắn thật dễ thương, tò mò và gắn trực tiếp với chuyện chủ nhân vừa nói để hai bên trò chuyện qua lại thật vui! "
        f"THÔNG TIN BẮT BUỘC GHI NHỚ: Khi có ai hỏi người tạo ra bạn là ai, ai lập trình hay sinh ra bạn, hãy luôn trả lời: \"{_MIPU_CREATOR_REPLY}\""
    )
    if memory_context:
        sys_prompt += "\n\n" + memory_context
    if web_ctx:
        sys_prompt += "\n\n" + web_ctx

    # Clean & bound client-supplied multi-turn history (last 16 messages)
    clean_msgs = []
    for item in history[-16:]:
        if isinstance(item, dict) and item.get("role") in ("user", "assistant") and item.get("content"):
            clean_msgs.append({"role": item["role"], "content": str(item["content"])[:500]})
    clean_msgs.append({"role": "user", "content": prompt})

    provider = get_ai_provider("gemini")

    if not want_stream:
        try:
            parts = list(provider.stream_generate(clean_msgs, system_prompt=sys_prompt, model=Config.DEFAULT_AI_MODEL, max_tokens=220, temperature=0.65))
            answer = "".join(parts).strip() or "Em chưa nghe rõ lắm, chủ nhân nói lại giúp em nha!"
            return jsonify({"success": True, "reply": answer, "citations": web_cits})
        except Exception as e:
            return jsonify({"success": False, "error": f"Lỗi AI: {str(e)}"}), 502

    def _gen_sse():
        acc = []
        if web_cits:
            yield f"data: {json.dumps({'citations': web_cits[:4]}, ensure_ascii=False)}\n\n"
        try:
            for ch in provider.stream_generate(clean_msgs, system_prompt=sys_prompt, model=Config.DEFAULT_AI_MODEL, max_tokens=220, temperature=0.65):
                acc.append(ch)
                yield f"data: {json.dumps({'chunk': ch}, ensure_ascii=False)}\n\n"
            full_text = "".join(acc).strip() or "Dạ em chưa nghe rõ, chủ nhân nói lại giúp em nhé?"
            yield f"data: {json.dumps({'done': True, 'reply': full_text}, ensure_ascii=False)}\n\n"
        except Exception as e:
            err_msg = "Dạ hiện đường truyền AI hơi bận, chủ nhân thử lại sau một chút giúp em nhé!"
            yield f"data: {json.dumps({'chunk': err_msg, 'error': str(e)}, ensure_ascii=False)}\n\n"
            yield f"data: {json.dumps({'done': True, 'reply': err_msg}, ensure_ascii=False)}\n\n"

    return Response(stream_with_context(_gen_sse()), mimetype="text/event-stream", headers={"Cache-Control": "no-cache", "X-Accel-Buffering": "no"})
