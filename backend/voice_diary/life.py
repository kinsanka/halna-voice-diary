"""Location place-matching, dwell-time (stay) aggregation, and cached Open-Meteo weather."""

from __future__ import annotations

import math
import threading
import time
from datetime import datetime

import httpx

from .config import SHANGHAI

WMO_WEATHER_ZH: dict[int, tuple[str, str]] = {
    0: ("晴朗", "☀️"),
    1: ("晴间多云", "🌤️"),
    2: ("多云", "⛅"),
    3: ("阴天", "☁️"),
    45: ("有雾", "🌫️"),
    48: ("冻雾", "🌫️"),
    51: ("毛毛雨", "🌦️"),
    53: ("小毛毛雨", "🌦️"),
    55: ("密毛毛雨", "🌧️"),
    56: ("冻毛毛雨", "🌧️"),
    57: ("较强冻雨", "🌧️"),
    61: ("小雨", "🌧️"),
    63: ("中雨", "🌧️"),
    65: ("大雨", "🌧️"),
    66: ("冻小雨", "🌧️"),
    67: ("冻大雨", "🌧️"),
    71: ("小雪", "🌨️"),
    73: ("中雪", "🌨️"),
    75: ("大雪", "❄️"),
    77: ("雪粒", "🌨️"),
    80: ("阵雨", "🌦️"),
    81: ("中阵雨", "🌧️"),
    82: ("强阵雨", "⛈️"),
    85: ("小阵雪", "🌨️"),
    86: ("大阵雪", "❄️"),
    95: ("雷阵雨", "⛈️"),
    96: ("雷雨伴冰雹", "⛈️"),
    99: ("强雷雨伴冰雹", "⛈️"),
}

CATEGORY_LABELS: dict[str, str] = {
    "home": "家",
    "work": "上班",
    "dining": "吃饭",
    "custom": "常去",
}

_weather_lock = threading.Lock()
_weather_cache: dict[tuple[float, float], tuple[float, dict]] = {}
_WEATHER_TTL_SEC = 1800.0  # 30 minutes per ~1km grid cell


def haversine_m(lat1: float, lon1: float, lat2: float, lon2: float) -> float:
    r = 6_371_000.0
    p1, p2 = math.radians(lat1), math.radians(lat2)
    dp = math.radians(lat2 - lat1)
    dl = math.radians(lon2 - lon1)
    a = math.sin(dp / 2.0) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2.0) ** 2
    return 2.0 * r * math.asin(min(1.0, math.sqrt(a)))


def match_saved_place(lat: float, lon: float, places: list[dict]) -> dict | None:
    best: tuple[float, dict] | None = None
    for place in places:
        try:
            plat = float(place["lat"])
            plon = float(place["lon"])
            radius = max(50.0, float(place.get("radius_m") or 250.0))
        except (TypeError, ValueError, KeyError):
            continue
        dist = haversine_m(lat, lon, plat, plon)
        if dist <= radius:
            if best is None or dist < best[0]:
                best = (dist, place)
    return best[1] if best is not None else None


def _ping_label(ping: dict, places: list[dict]) -> tuple[str | None, str, str]:
    lat = ping.get("lat")
    lon = ping.get("lon")
    if lat is not None and lon is not None:
        matched = match_saved_place(float(lat), float(lon), places)
        if matched is not None:
            return matched["id"], matched["name"], matched.get("category") or "custom"
    if ping.get("place_name"):
        return ping.get("place_id"), str(ping["place_name"]), str(ping.get("category") or "other")
    for key in ("poi", "address", "district", "city"):
        val = str(ping.get(key) or "").strip()
        if val:
            return None, val[:36], "other"
    return None, "未知位置", "other"


def compute_stays(
    pings: list[dict],
    places: list[dict],
    *,
    now_dt: datetime | None = None,
    cluster_radius_m: float = 260.0,
) -> list[dict]:
    """Group chronologically ordered location pings into stays with accurate dwell minutes."""
    if not pings:
        return []
    ordered = sorted(pings, key=lambda p: p.get("recorded_at") or "")
    clusters: list[dict] = []

    for ping in ordered:
        ts_str = ping.get("recorded_at")
        if not ts_str:
            continue
        try:
            ts = datetime.fromisoformat(ts_str).astimezone(SHANGHAI)
        except ValueError:
            continue
        lat = ping.get("lat")
        lon = ping.get("lon")
        place_id, label, category = _ping_label(ping, places)
        address = str(ping.get("address") or ping.get("district") or "").strip()

        same_cluster = False
        if clusters:
            cur = clusters[-1]
            if place_id and cur["place_id"] == place_id:
                same_cluster = True
            elif (
                not place_id
                and not cur["place_id"]
                and lat is not None
                and lon is not None
                and cur["lat"] is not None
                and cur["lon"] is not None
                and haversine_m(float(lat), float(lon), float(cur["lat"]), float(cur["lon"])) <= cluster_radius_m
            ):
                same_cluster = True
            elif label == cur["place_name"] and label != "未知位置":
                same_cluster = True

        if same_cluster:
            cur = clusters[-1]
            cur["ended_dt"] = ts
            cur["ping_count"] += 1
            if address and not cur["address"]:
                cur["address"] = address
        else:
            clusters.append({
                "place_id": place_id,
                "place_name": label,
                "category": category,
                "address": address,
                "lat": float(lat) if lat is not None else None,
                "lon": float(lon) if lon is not None else None,
                "started_dt": ts,
                "ended_dt": ts,
                "ping_count": 1,
            })

    now_ref = (now_dt or datetime.now(SHANGHAI)).astimezone(SHANGHAI)
    stays: list[dict] = []
    for idx, c in enumerate(clusters):
        start_dt = c["started_dt"]
        end_dt = c["ended_dt"]
        # Extend duration toward next transition (capped at 45m) or current time for the ongoing stay
        if idx + 1 < len(clusters):
            next_start = clusters[idx + 1]["started_dt"]
            gap_min = max(0.0, (next_start - end_dt).total_seconds() / 60.0)
            span_min = (end_dt - start_dt).total_seconds() / 60.0 + min(gap_min, 20.0)
        else:
            tail_min = max(0.0, (now_ref - end_dt).total_seconds() / 60.0)
            if now_ref.date() == end_dt.date() and tail_min <= 45.0:
                end_dt = now_ref
            span_min = (end_dt - start_dt).total_seconds() / 60.0
        duration_min = max(1, int(round(span_min)))
        stays.append({
            "place_id": c["place_id"],
            "place_name": c["place_name"],
            "category": c["category"],
            "address": c["address"],
            "started_at": start_dt.isoformat(timespec="seconds"),
            "ended_at": end_dt.isoformat(timespec="seconds"),
            "duration_minutes": duration_min,
            "ping_count": c["ping_count"],
        })
    return stays


def summarize_place_totals(stays: list[dict]) -> list[dict]:
    totals: dict[str, dict] = {}
    for st in stays:
        name = st["place_name"]
        cur = totals.get(name)
        if cur is None:
            totals[name] = {
                "place_name": name,
                "category": st.get("category", "other"),
                "total_minutes": int(st.get("duration_minutes") or 0),
                "visits": 1,
            }
        else:
            cur["total_minutes"] += int(st.get("duration_minutes") or 0)
            cur["visits"] += 1
    return sorted(totals.values(), key=lambda x: x["total_minutes"], reverse=True)


def _weather_advice(temp: float | None, temp_min: float | None, temp_max: float | None, rain_prob: int | None, code: int | None) -> str:
    tips: list[str] = []
    if (rain_prob is not None and rain_prob >= 45) or (code is not None and code >= 51):
        tips.append("可能有雨记得带伞")
    if temp is not None:
        if temp <= 8:
            tips.append("天气较冷注意保暖")
        elif temp >= 32:
            tips.append("气温较高注意防暑补水")
    if temp_max is not None and temp_min is not None and (temp_max - temp_min) >= 10:
        tips.append("昼夜温差大注意加减衣物")
    return "；".join(tips) if tips else "天气整体舒适"


def fetch_weather(lat: float, lon: float, *, transport: httpx.BaseTransport | None = None) -> dict | None:
    """Fetch current + today's weather from Open-Meteo (free, no API key), cached 30 min per ~1km grid."""
    key = (round(float(lat), 2), round(float(lon), 2))
    now_mono = time.monotonic()
    with _weather_lock:
        cached = _weather_cache.get(key)
        if cached and (now_mono - cached[0]) < _WEATHER_TTL_SEC:
            return dict(cached[1])
    try:
        with httpx.Client(timeout=httpx.Timeout(6.0, connect=3.0), follow_redirects=False, transport=transport) as client:
            resp = client.get(
                "https://api.open-meteo.com/v1/forecast",
                params={
                    "latitude": f"{key[0]:.2f}",
                    "longitude": f"{key[1]:.2f}",
                    "current": "temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,wind_speed_10m",
                    "daily": "temperature_2m_max,temperature_2m_min,precipitation_probability_max",
                    "timezone": "Asia/Shanghai",
                    "forecast_days": "1",
                },
            )
            if not resp.is_success:
                return None
            data = resp.json()
    except Exception:
        return None

    cur = data.get("current") or {}
    daily = data.get("daily") or {}
    code = cur.get("weather_code")
    code_int = int(code) if code is not None else None
    desc, icon = WMO_WEATHER_ZH.get(code_int, ("未知天气", "🌡️"))
    temp = cur.get("temperature_2m")
    feels = cur.get("apparent_temperature")
    humidity = cur.get("relative_humidity_2m")
    wind = cur.get("wind_speed_10m")
    tmax_list = daily.get("temperature_2m_max") or []
    tmin_list = daily.get("temperature_2m_min") or []
    rain_list = daily.get("precipitation_probability_max") or []
    temp_max = float(tmax_list[0]) if tmax_list and tmax_list[0] is not None else None
    temp_min = float(tmin_list[0]) if tmin_list and tmin_list[0] is not None else None
    rain_prob = int(rain_list[0]) if rain_list and rain_list[0] is not None else None

    result = {
        "temperature_c": round(float(temp), 1) if temp is not None else None,
        "apparent_c": round(float(feels), 1) if feels is not None else None,
        "humidity_pct": int(round(float(humidity))) if humidity is not None else None,
        "wind_kmh": round(float(wind), 1) if wind is not None else None,
        "weather_code": code_int,
        "condition": desc,
        "icon": icon,
        "temp_max_c": round(temp_max, 1) if temp_max is not None else None,
        "temp_min_c": round(temp_min, 1) if temp_min is not None else None,
        "rain_probability_pct": rain_prob,
        "advice": _weather_advice(
            float(temp) if temp is not None else None, temp_min, temp_max, rain_prob, code_int
        ),
        "fetched_at": datetime.now(SHANGHAI).isoformat(timespec="seconds"),
    }
    with _weather_lock:
        _weather_cache[key] = (now_mono, result)
    return dict(result)
