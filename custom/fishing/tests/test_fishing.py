"""Pruebas unitarias y de integración (sin red) para custom/fishing."""

from __future__ import annotations

import asyncio
import json
import urllib.error
import urllib.request
from datetime import UTC, date, datetime
from pathlib import Path
from typing import Any

import fishing_app
import pytest
import storage
import watchface_gen
import weather

from cmfkit.apps.base import AppRunner
from cmfkit.session import Session
from cmfkit.transport.sim import SimWatch

SAMPLE_OPEN_METEO = {
    "current": {
        "temperature_2m": 24.3,
        "wind_speed_10m": 12.4,
        "wind_direction_10m": 45.0,
        "pressure_msl": 1014.8,
    },
    "hourly": {
        "pressure_msl": [1013.9, 1014.1, 1014.5, 1014.8],
    },
}


class _FakeHTTPResponse:
    def __init__(self, body: bytes = b"{}", status: int = 200) -> None:
        self._body = body
        self.status = status
        self.headers: dict[str, str] = {}

    def read(self) -> bytes:
        return self._body

    def getcode(self) -> int:
        return self.status

    def __enter__(self) -> _FakeHTTPResponse:
        return self

    def __exit__(self, *args: object) -> None:
        return None


# ---------------------------------------------------------------------------
# weather.py
# ---------------------------------------------------------------------------


@pytest.mark.parametrize(
    ("delta", "expected"),
    [
        (0.51, ("up", "↑")),
        (2.0, ("up", "↑")),
        (0.5, ("steady", "→")),
        (0.0, ("steady", "→")),
        (-0.5, ("steady", "→")),
        (-0.51, ("down", "↓")),
        (-3.2, ("down", "↓")),
    ],
)
def test_pressure_trend_boundaries(delta: float, expected: tuple[str, str]) -> None:
    assert weather.pressure_trend(delta) == expected


@pytest.mark.parametrize(
    ("deg", "expected"),
    [
        (0, "N"),
        (22.4, "N"),
        (22.5, "NE"),
        (45, "NE"),
        (90, "E"),
        (135, "SE"),
        (180, "S"),
        (225, "SO"),
        (270, "O"),
        (315, "NO"),
        (350, "N"),
        (360, "N"),
    ],
)
def test_cardinal(deg: float, expected: str) -> None:
    assert weather.cardinal(deg) == expected


def test_moon_phase_known_dates() -> None:
    # Luna nueva de referencia: 2000-01-06 18:14 UTC
    pct_new, name_new = weather.moon_phase(datetime(2000, 1, 6, 18, 14, tzinfo=UTC))
    assert pct_new <= 2
    assert name_new == "Nueva"

    # Luna llena conocida: 2024-04-23 (23:49 UTC)
    pct_full, name_full = weather.moon_phase(datetime(2024, 4, 23, 23, 49, tzinfo=UTC))
    assert pct_full > 95
    assert name_full == "Llena"

    # Cuarto creciente (~7.4 días después de la luna nueva de referencia)
    pct_wax, name_wax = weather.moon_phase(datetime(2000, 1, 14, 3, 0, tzinfo=UTC))
    assert 40 <= pct_wax <= 60
    assert name_wax == "Creciente"

    # Cuarto menguante (~22.1 días después de la luna nueva de referencia)
    pct_wan, name_wan = weather.moon_phase(datetime(2000, 1, 28, 21, 0, tzinfo=UTC))
    assert 40 <= pct_wan <= 60
    assert name_wan == "Menguante"


def test_open_meteo_parse_and_cache_fallback(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    cache_file = tmp_path / "last_weather.json"
    cfg = {"lat": 25.70, "lon": -99.25, "data_dir": str(tmp_path)}

    # 1. Sin red y sin caché -> None
    def fail_urlopen(*args: Any, **kwargs: Any) -> Any:
        raise urllib.error.URLError("offline")

    monkeypatch.setattr(urllib.request, "urlopen", fail_urlopen)
    assert weather.get_weather(cfg, cache_path=cache_file) is None

    # 2. Con respuesta válida -> guarda caché y devuelve stale=False
    body = json.dumps(SAMPLE_OPEN_METEO).encode("utf-8")
    monkeypatch.setattr(urllib.request, "urlopen", lambda req, timeout=8.0: _FakeHTTPResponse(body))
    now = datetime(2024, 4, 23, 23, 49, tzinfo=UTC)
    data = weather.get_weather(cfg, cache_path=cache_file, now=now)

    assert data is not None
    assert data["pressure_hpa"] == 1014.8
    assert data["pressure_trend"] == "up"
    assert data["trend_arrow"] == "↑"
    assert data["wind_kmh"] == 12.4
    assert data["wind_dir_deg"] == 45.0
    assert data["wind_cardinal"] == "NE"
    assert data["temp_c"] == 24.3
    assert data["moon_name"] == "Llena"
    assert data["moon_pct"] > 95
    assert data["stale"] is False
    assert cache_file.is_file()

    # 3. Falla la red ahora -> usa caché con stale=True
    monkeypatch.setattr(urllib.request, "urlopen", fail_urlopen)
    cached = weather.get_weather(cfg, cache_path=cache_file)
    assert cached is not None
    assert cached["stale"] is True
    assert cached["pressure_hpa"] == 1014.8


# ---------------------------------------------------------------------------
# storage.py
# ---------------------------------------------------------------------------


def test_storage_add_count_pending_and_sync(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    catches_file = tmp_path / "catches.jsonl"
    sample_weather = {
        "pressure_hpa": 1014.2,
        "pressure_trend": "up",
        "wind_kmh": 11.5,
        "temp_c": 23.0,
        "moon_name": "Creciente",
        "moon_pct": 65,
    }

    today_dt = datetime(2026, 12, 15, 16, 30, 0).astimezone()
    yesterday_dt = datetime(2026, 12, 14, 10, 0, 0).astimezone()

    rec1 = storage.add_catch(
        "Senko Negro/Rojo (Texas)", 25.70, -99.25, sample_weather, path=catches_file, timestamp=today_dt
    )
    rec2 = storage.add_catch("Jig", 25.70, -99.25, sample_weather, path=catches_file, timestamp=yesterday_dt)

    assert rec1["synced"] is False
    assert rec1["moon_phase"] == "Creciente 65%"
    assert len(storage.load_catches(catches_file)) == 2
    assert storage.count_today(catches_file, today=date(2026, 12, 15)) == 1
    assert len(storage.pending(catches_file)) == 2

    captured: dict[str, Any] = {}

    def fake_urlopen(req: urllib.request.Request, timeout: float = 8.0) -> _FakeHTTPResponse:
        captured["url"] = req.full_url
        captured["method"] = req.get_method()
        captured["headers"] = {k.lower(): v for k, v in req.header_items()}
        captured["body"] = json.loads(req.data.decode("utf-8")) if req.data else None
        return _FakeHTTPResponse(b"", status=201)

    monkeypatch.setattr(urllib.request, "urlopen", fake_urlopen)

    synced_count = storage.sync("https://demo.supabase.co/", "secret-key", path=catches_file)
    assert synced_count == 2
    assert captured["url"] == "https://demo.supabase.co/rest/v1/catches"
    assert captured["method"] == "POST"
    assert captured["headers"]["apikey"] == "secret-key"
    assert captured["headers"]["authorization"] == "Bearer secret-key"
    assert captured["headers"]["content-type"] == "application/json"
    assert captured["headers"]["prefer"] == "return=minimal"
    assert len(captured["body"]) == 2
    assert all("synced" not in item for item in captured["body"])
    assert {item["id"] for item in captured["body"]} == {rec1["id"], rec2["id"]}

    # Tras sync, no quedan pendientes y todos están marcados synced=True
    assert storage.pending(catches_file) == []
    reloaded = storage.load_catches(catches_file)
    assert len(reloaded) == 2
    assert all(r["synced"] is True for r in reloaded)


def test_storage_load_env(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    env_file = tmp_path / ".env"
    env_file.write_text('# comentario\nSUPABASE_URL="https://env.supabase.co"\nSUPABASE_KEY=abc123\n', encoding="utf-8")
    monkeypatch.delenv("SUPABASE_URL", raising=False)
    monkeypatch.delenv("SUPABASE_KEY", raising=False)

    url, key = storage.get_supabase_credentials(env_file)
    assert url == "https://env.supabase.co"
    assert key == "abc123"


# ---------------------------------------------------------------------------
# watchface_gen.py
# ---------------------------------------------------------------------------


def test_watchface_render_dimensions_and_circular_margin() -> None:
    sample_weather = {
        "pressure_hpa": 1014.2,
        "pressure_trend": "up",
        "trend_arrow": "↑",
        "wind_kmh": 12.0,
        "wind_cardinal": "NE",
        "temp_c": 24.0,
        "moon_pct": 72,
        "moon_name": "Creciente",
        "stale": False,
    }
    img = watchface_gen.render(sample_weather, now=datetime(2026, 12, 15, 16, 30))
    assert img.size == (466, 466)
    assert img.mode == "RGB"

    # Todos los píxeles fuera del radio 215 deben ser negros (0, 0, 0)
    cx, cy = 233, 233
    r2 = 215 * 215
    pixels = img.load()
    assert pixels is not None
    non_black_inside = 0
    for y in range(466):
        dy2 = (y - cy) * (y - cy)
        for x in range(466):
            dist2 = (x - cx) * (x - cx) + dy2
            px = pixels[x, y]
            if dist2 > r2:
                assert px == (0, 0, 0), f"Pixel no negro fuera del radio 215 en ({x}, {y}): {px}"
            elif px != (0, 0, 0):
                non_black_inside += 1
    assert non_black_inside > 1000

    # También debe renderizar sin fallar cuando no hay datos (offline)
    img_offline = watchface_gen.render(None, now=datetime(2026, 12, 15, 16, 30))
    assert img_offline.size == (466, 466)


# ---------------------------------------------------------------------------
# fishing_app.py + integración con SimWatch
# ---------------------------------------------------------------------------


def test_fit_utf8_byte_truncation() -> None:
    text = "Señuelo de prueba con acentos áéíóú y flecha ↑"
    out = fishing_app.fit(text, 20)
    assert len(out.encode("utf-8")) <= 20
    assert out.endswith("…")
    # Verifica que es UTF-8 válido sin caracteres rotos
    out.encode("utf-8").decode("utf-8")


async def test_fishing_app_simulator_integration(tmp_path: Path, monkeypatch: pytest.MonkeyPatch) -> None:
    cfg_path = tmp_path / "config.json"
    cfg_path.write_text(
        json.dumps(
            {
                "lat": 25.70,
                "lon": -99.25,
                "lures": ["Senko Negro/Rojo (Texas)", "Senko Verde (Wacky)", "Jig"],
                "weather_refresh_min": 15,
                "watchface": {"style": 0, "x": 56, "y": 77, "color": "FFFF"},
                "data_dir": str(tmp_path),
            }
        ),
        encoding="utf-8",
    )
    catches_path = tmp_path / "catches.jsonl"
    cache_path = tmp_path / "last_weather.json"
    empty_env = tmp_path / ".env"

    fake_weather = {
        "pressure_hpa": 1014.0,
        "pressure_trend": "up",
        "trend_arrow": "↑",
        "wind_kmh": 12.0,
        "wind_dir_deg": 45.0,
        "wind_cardinal": "NE",
        "temp_c": 24.0,
        "moon_pct": 72,
        "moon_name": "Creciente",
        "fetched_at": "2026-12-15T16:30:00-06:00",
        "stale": False,
    }
    monkeypatch.setattr(weather, "get_weather", lambda *a, **kw: fake_weather)
    monkeypatch.delenv("SUPABASE_URL", raising=False)
    monkeypatch.delenv("SUPABASE_KEY", raising=False)

    jsonl_path = catches_path  # el cuerpo de clase no ve variables locales con el mismo nombre

    class TestFishingApp(fishing_app.FishingApp):
        tick_interval = 0.05
        config_path = cfg_path
        catches_path = jsonl_path
        weather_cache_path = cache_path
        env_path = empty_env

    watch = SimWatch()
    await watch.connect()
    session = Session(watch, timeout=2)
    await session.pair()

    runner = AppRunner(session, TestFishingApp, [])
    task = asyncio.create_task(runner.run(duration=2.0))
    await asyncio.sleep(0.15)

    # Inicialmente señuelo 0 con 0 capturas y clima cargado
    assert watch.state.music[0] == "Senko Negro/Rojo (Texas) | 0"
    assert watch.state.music[1] == "1014 hPa↑ | 12 km/h"

    # next -> señuelo 1
    watch.press("next")
    await asyncio.sleep(0.1)
    assert watch.state.music[0] == "Senko Verde (Wacky) | 0"

    # prev -> vuelve a señuelo 0
    watch.press("prev")
    await asyncio.sleep(0.1)
    assert watch.state.music[0] == "Senko Negro/Rojo (Texas) | 0"

    # play -> registra captura #1
    watch.press("play")
    await asyncio.sleep(0.15)
    assert watch.state.music[0] == "Senko Negro/Rojo (Texas) | 1"
    assert len(watch.state.notifications) == 1
    title, body = watch.state.notifications[0]
    assert title == "Captura #1"
    assert body == "Captura #1 guardada (Senko Negro/Rojo (Texas))"

    runner.app.exit()
    await task

    records = storage.load_catches(catches_path)
    assert len(records) == 1
    assert records[0]["lure"] == "Senko Negro/Rojo (Texas)"
    assert records[0]["pressure_hpa"] == 1014.0
    assert records[0]["moon_phase"] == "Creciente 72%"
    assert records[0]["synced"] is False
