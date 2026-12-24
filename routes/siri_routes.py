import requests
from flask import Blueprint, request, jsonify

siri_bp = Blueprint("siri_bp", __name__)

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

    try:
        geo_res = requests.get(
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

        wx_res = requests.get(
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

        return jsonify({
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
        })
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
