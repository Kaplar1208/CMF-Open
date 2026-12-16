"""Cliente Open-Meteo, tendencia barométrica, fase lunar y caché local."""

from __future__ import annotations

import json
import logging
import math
import os
import sys
import urllib.error
import urllib.parse
import urllib.request
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

log = logging.getLogger(__name__)

BASE_DIR = Path(__file__).resolve().parent
DEFAULT_CONFIG_PATH = BASE_DIR / "config.json"
OPEN_METEO_URL = "https://api.open-meteo.com/v1/forecast"

# Ciclo sinódico medio y luna nueva de referencia (2000-01-06 18:14 UTC)
SYNODIC_MONTH = 29.530588853
REF_NEW_MOON = datetime(2000, 1, 6, 18, 14, tzinfo=UTC)

CARDINALS = ("N", "NE", "E", "SE", "S", "SO", "O", "NO")


def load_config(config_path: Path | None = None) -> dict[str, Any]:
    path = config_path or DEFAULT_CONFIG_PATH
    with path.open("r", encoding="utf-8") as fh:
        return json.load(fh)


def resolve_cache_path(config: dict[str, Any], base_dir: Path = BASE_DIR) -> Path:
    data_dir = Path(config.get("data_dir", "data"))
    if not data_dir.is_absolute():
        data_dir = base_dir / data_dir
    return data_dir / "last_weather.json"


def pressure_trend(delta: float) -> tuple[str, str]:
    """Devuelve (nombre, flecha) para el cambio de presión en 3 horas (hPa)."""
    if delta > 0.5:
        return ("up", "↑")
    if delta < -0.5:
        return ("down", "↓")
    return ("steady", "→")


def cardinal(deg: float) -> str:
    """Convierte grados azimutales (0-360) a 8 rumbos en español."""
    idx = int(((deg % 360.0) + 22.5) // 45.0) % 8
    return CARDINALS[idx]


def moon_phase(dt: datetime | None = None) -> tuple[int, str]:
    """Calcula (iluminación_pct, nombre) para la fecha dada usando el ciclo sinódico."""
    if dt is None:
        dt_utc = datetime.now(UTC)
    elif dt.tzinfo is None:
        dt_utc = dt.replace(tzinfo=UTC)
    else:
        dt_utc = dt.astimezone(UTC)

    days = (dt_utc - REF_NEW_MOON).total_seconds() / 86400.0
    phase = (days % SYNODIC_MONTH) / SYNODIC_MONTH  # [0, 1)
    illum = (1.0 - math.cos(2.0 * math.pi * phase)) / 2.0
    illum_pct = round(illum * 100.0)

    if phase < 0.0625 or phase >= 0.9375:
        name = "Nueva"
    elif phase < 0.4375:
        name = "Creciente"
    elif phase < 0.5625:
        name = "Llena"
    else:
        name = "Menguante"
    return (illum_pct, name)


def parse_open_meteo(payload: dict[str, Any], now: datetime | None = None) -> dict[str, Any]:
    """Parsea la respuesta JSON de Open-Meteo a un diccionario normalizado."""
    current = payload["current"]
    pressure_hpa = float(current["pressure_msl"])
    wind_kmh = float(current["wind_speed_10m"])
    wind_dir_deg = float(current["wind_direction_10m"])
    temp_c = float(current["temperature_2m"])

    hourly_pressures = payload.get("hourly", {}).get("pressure_msl", [])
    valid = [float(p) for p in hourly_pressures if p is not None]
    delta = (pressure_hpa - valid[0]) if valid else 0.0

    trend, arrow = pressure_trend(delta)
    dt_now = now or datetime.now().astimezone()
    moon_pct, moon_name = moon_phase(dt_now)

    return {
        "pressure_hpa": round(pressure_hpa, 1),
        "pressure_trend": trend,
        "trend_arrow": arrow,
        "wind_kmh": round(wind_kmh, 1),
        "wind_dir_deg": round(wind_dir_deg, 1),
        "wind_cardinal": cardinal(wind_dir_deg),
        "temp_c": round(temp_c, 1),
        "moon_pct": moon_pct,
        "moon_name": moon_name,
        "fetched_at": dt_now.isoformat(timespec="seconds"),
        "stale": False,
    }


def load_cache(cache_path: Path) -> dict[str, Any] | None:
    """Lee el último clima guardado en caché y lo marca como stale=True."""
    if not cache_path.is_file():
        return None
    try:
        with cache_path.open("r", encoding="utf-8") as fh:
            data = json.load(fh)
        if isinstance(data, dict):
            data["stale"] = True
            return data
    except (OSError, json.JSONDecodeError) as exc:
        log.warning("No se pudo leer caché de clima %s: %s", cache_path, exc)
    return None


def save_cache(cache_path: Path, data: dict[str, Any]) -> None:
    """Guarda el clima en caché de forma atómica."""
    cache_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = cache_path.with_suffix(cache_path.suffix + ".tmp")
    with tmp_path.open("w", encoding="utf-8") as fh:
        json.dump(data, fh, ensure_ascii=False, indent=2)
    os.replace(tmp_path, cache_path)


def fetch_open_meteo(lat: float, lon: float, *, timeout: float = 8.0) -> dict[str, Any]:
    """Consulta la API pública de Open-Meteo sin API key."""
    params = urllib.parse.urlencode(
        {
            "latitude": lat,
            "longitude": lon,
            "current": "temperature_2m,wind_speed_10m,wind_direction_10m,pressure_msl",
            "hourly": "pressure_msl",
            "past_hours": 3,
            "forecast_hours": 1,
            "timezone": "auto",
            "wind_speed_unit": "kmh",
        }
    )
    url = f"{OPEN_METEO_URL}?{params}"
    req = urllib.request.Request(url, headers={"User-Agent": "cmfkit-fishing/1.0"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read().decode("utf-8")
    return json.loads(raw)


def get_weather(
    config: dict[str, Any] | None = None,
    *,
    cache_path: Path | None = None,
    timeout: float = 8.0,
    now: datetime | None = None,
) -> dict[str, Any] | None:
    """Obtiene clima actual desde Open-Meteo con fallback automático a caché."""
    cfg = config if config is not None else load_config()
    cpath = cache_path if cache_path is not None else resolve_cache_path(cfg)
    try:
        payload = fetch_open_meteo(float(cfg["lat"]), float(cfg["lon"]), timeout=timeout)
        data = parse_open_meteo(payload, now=now)
        try:
            save_cache(cpath, data)
        except OSError as exc:
            log.warning("No se pudo guardar caché de clima: %s", exc)
        return data
    except (urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError, KeyError, TypeError, ValueError) as exc:
        log.warning("Error consultando Open-Meteo (%s); usando caché si existe.", exc)
        return load_cache(cpath)


def format_summary(data: dict[str, Any] | None) -> str:
    if data is None:
        return "Sin datos de clima disponibles (sin red ni caché)."
    stale_tag = " [CACHÉ / SIN RED]" if data.get("stale") else ""
    return (
        f"Presión: {data['pressure_hpa']} hPa {data['trend_arrow']} ({data['pressure_trend']})\n"
        f"Viento:  {data['wind_kmh']} km/h {data['wind_cardinal']} ({data['wind_dir_deg']}°)\n"
        f"Temp:    {data['temp_c']} °C\n"
        f"Luna:    {data['moon_name']} {data['moon_pct']}%\n"
        f"Fecha:   {data['fetched_at']}{stale_tag}"
    )


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")  # consola Windows cp1252
    data = get_weather()
    print(format_summary(data))


if __name__ == "__main__":
    main()
