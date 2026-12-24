"""Clima, táctica y ventanas solunares: port de companion/apps/fishing.js para el bot.

test_fishing_data.py lo compara con el original (necesita node): si cambia uno, cambiar el otro.
Los instantes van en ms epoch, como en el original; `offset` es el desfase UTC del sitio en segundos.
"""
import json
import math
import re
import urllib.request
from datetime import datetime, timezone

MIN, HOUR, DAY = 60_000, 3_600_000, 86_400_000
SYNODIC = 29.530588853
REF_NEW_MOON = datetime(2000, 1, 6, 18, 14, tzinfo=timezone.utc).timestamp() * 1000
CARDINALS = ("N", "NE", "E", "SE", "S", "SO", "O", "NO")
COLORS = {"ACTIVA": "#4ade80", "MODERADA": "#facc15", "LENTA": "#f87171"}


def jround(x):
    return math.floor(x + 0.5)  # como Math.round


def round1(x):
    return jround(x * 10) / 10


def clock(ms, offset):
    return datetime.fromtimestamp(ms / 1000 + offset, timezone.utc).strftime("%H:%M")


def day_start(ms, offset):
    """Medianoche local del día de `ms`."""
    return (ms + offset * 1000) // DAY * DAY - offset * 1000


def moon_phase(ms):
    phase = ((ms - REF_NEW_MOON) / DAY % SYNODIC) / SYNODIC
    name = ("Nueva" if phase < 0.0625 or phase >= 0.9375 else "Creciente" if phase < 0.4375
            else "Llena" if phase < 0.5625 else "Menguante")
    return jround((1 - math.cos(2 * math.pi * phase)) / 2 * 100), name


# ---- clima --------------------------------------------------------------------------------
def pressure_trend5(d):
    if d <= -2.5:
        return "down_fast", "Caída brusca"
    if d <= -0.6:
        return "down_mild", "Baja leve"
    if d < 0.6:
        return "steady", "Estable"
    if d < 2.5:
        return "up_mild", "Sube leve"
    return "up_fast", "Sube fuerte"


def local_ms(iso, offset):
    m = re.match(r"(\d{4})-(\d\d)-(\d\d)T(\d\d):(\d\d)", iso or "")
    return datetime(*map(int, m.groups()), tzinfo=timezone.utc).timestamp() * 1000 - offset * 1000 if m else None


def parse_weather(payload):
    c = payload["current"]
    pressure, wind, deg, temp = (float(c[k]) for k in
                                 ("pressure_msl", "wind_speed_10m", "wind_direction_10m", "temperature_2m"))
    hourly = [p for p in (payload.get("hourly") or {}).get("pressure_msl") or [] if p is not None]
    delta = pressure - hourly[0] if hourly else 0
    trend, label = pressure_trend5(delta)
    offset = payload["utc_offset_seconds"]
    daily = payload.get("daily") or {}
    rise, sunset = ((daily.get(k) or [None])[0] for k in ("sunrise", "sunset"))
    return {
        "pressure_hpa": round1(pressure),
        "pressure_trend": "up" if delta > 0.5 else "down" if delta < -0.5 else "steady",
        "delta_3h": round1(delta), "trend": trend, "trend_label": label,
        "sunrise_ms": local_ms(rise, offset), "sunset_ms": local_ms(sunset, offset),
        "sunrise": rise[11:16] if rise else None, "sunset": sunset[11:16] if sunset else None,
        "utc_offset_s": offset, "wind_kmh": round1(wind),
        "wind_cardinal": CARDINALS[int((deg % 360 + 22.5) // 45) % 8], "temp_c": round1(temp),
    }


def fetch_weather(lat, lon):
    url = ("https://api.open-meteo.com/v1/forecast"
           f"?latitude={lat}&longitude={lon}&current=temperature_2m,wind_speed_10m,wind_direction_10m,pressure_msl"
           "&hourly=pressure_msl&past_hours=3&forecast_hours=1&daily=sunrise,sunset&forecast_days=1"
           "&wind_speed_unit=kmh&timezone=auto")
    with urllib.request.urlopen(url, timeout=15) as r:
        return parse_weather(json.load(r))


# ---- táctica ------------------------------------------------------------------------------
def time_window(now, rise, sunset, offset):
    if rise is None or sunset is None or sunset <= rise:
        today = day_start(now, offset)
        rise, sunset = today + 6.5 * HOUR, today + 18.5 * HOUR
    else:
        k = jround((now - (rise + sunset) / 2) / DAY)
        rise, sunset = rise + k * DAY, sunset + k * DAY
    if rise - 30 * MIN <= now <= rise + 90 * MIN or sunset - 90 * MIN <= now <= sunset + 30 * MIN:
        return "golden"
    return "day" if rise < now < sunset else "night"


def tactics(w, now):
    window = time_window(now, w["sunrise_ms"], w["sunset_ms"], w["utc_offset_s"])
    wind, temp, trend = w["wind_kmh"], w["temp_c"], w["trend"]
    if trend == "down_mild" or (window == "golden" and 6 <= wind <= 22):
        activity = "ACTIVA"
    elif trend in ("down_fast", "up_fast") or wind > 28 or (temp < 14 and window == "day"):
        activity = "LENTA"
    else:
        activity = "MODERADA"
    if 10 <= wind <= 25:
        tactic = "ORILLA VIENTO"
    elif temp < 18 or trend in ("up_fast", "down_fast") or (window == "day" and temp > 29):
        tactic = "FONDO / LENTO"
    elif window == "golden" and wind < 12:
        tactic = "SUPERFICIE / MEDIA"
    else:
        tactic = "MEDIA AGUA"
    return {"window": window, "activity": activity, "color": COLORS[activity], "tactic": tactic}


# ---- ventanas solunares -------------------------------------------------------------------
RAD = math.pi / 180
OBLIQ = RAD * 23.4397


def _moon_at(ms, lat, lon):
    d = ms / DAY - 0.5 + 2440588 - 2451545
    m, f = RAD * (134.963 + 13.064993 * d), RAD * (93.272 + 13.22935 * d)
    l = RAD * (218.316 + 13.176396 * d) + RAD * 6.289 * math.sin(m)
    b = RAD * 5.128 * math.sin(f)
    ra = math.atan2(math.sin(l) * math.cos(OBLIQ) - math.tan(b) * math.sin(OBLIQ), math.cos(l))
    dec = math.asin(math.sin(b) * math.cos(OBLIQ) + math.cos(b) * math.sin(OBLIQ) * math.sin(l))
    h = math.fmod(RAD * (280.16 + 360.9856235 * d) + RAD * lon - ra, 2 * math.pi)
    h += -2 * math.pi if h > math.pi else 2 * math.pi if h <= -math.pi else 0
    phi = RAD * lat
    return math.asin(math.sin(phi) * math.sin(dec) + math.cos(phi) * math.cos(dec) * math.cos(h)), h


def periods(lat, lon, now, offset):
    """Ventanas de hoy y mañana (hora del sitio), por inicio: {type, start, end}."""
    step, h0, today = 10 * MIN, 0.133 * RAD, day_start(now, offset)
    t = (today - 2 * HOUR) // step * step
    alt, h = _moon_at(t, lat, lon)
    out = []

    def add(major, a, b):
        at, half = t + step * a / (a - b), HOUR if major else HOUR / 2
        start, end = (jround(x / MIN) * MIN for x in (at - half, at + half))
        if end > today and start < today + 2 * DAY:
            out.append({"type": "MAYOR" if major else "MENOR", "start": start, "end": end})

    while t + step <= today + 2 * DAY + 2 * HOUR:
        alt2, h2 = _moon_at(t + step, lat, lon)
        if (alt - h0 < 0) != (alt2 - h0 < 0):
            add(False, alt - h0, alt2 - h0)
        if h < 0 <= h2 and h2 - h < math.pi:
            add(True, h, h2)
        if h > 0 > h2 and h - h2 > math.pi:
            add(True, h - math.pi, h2 + math.pi)
        alt, h, t = alt2, h2, t + step
    return sorted(out, key=lambda p: p["start"])


def solunar_status(ps, now, offset):
    """Etiqueta de la carátula: ventana actual, próxima en minutos o próxima con su hora."""
    inside = [p["type"] for p in ps if p["start"] <= now < p["end"]]
    if inside:
        kind = "MAYOR" if "MAYOR" in inside else "MENOR"
        return {"state": "major" if kind == "MAYOR" else "minor", "label": f"VENTANA {kind}"}
    nxt = next((p for p in ps if p["start"] > now), None)
    if not nxt:
        return {"state": "none", "label": None}
    minutes = max(15, math.ceil((nxt["start"] - now) / MIN / 15) * 15)
    if minutes <= 90:
        return {"state": "soon", "label": f"PRÓX. VENTANA {minutes}m"}
    return {"state": "later", "label": f"{nxt['type']} {clock(nxt['start'], offset)}"}
