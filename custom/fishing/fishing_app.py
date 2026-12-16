"""WatchApp de cmfkit para seleccionar señuelos y registrar capturas desde el reloj.

Ejecutar en simulador:
    uv run cmfkit --sim run custom/fishing/fishing_app.py

Ejecutar en el reloj real:
    uv run cmfkit run custom/fishing/fishing_app.py
"""

from __future__ import annotations

import asyncio
import logging
import sys
import time
from pathlib import Path
from typing import Any

from cmfkit.apps.base import WatchApp

_DIR = Path(__file__).resolve().parent

# La consola de Windows (cp1252) no puede imprimir ↑↓→ y el simulador de cmfkit
# imprime las líneas de música: forzamos UTF-8 en stdout sin tocar el core.
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

if str(_DIR) not in sys.path:
    sys.path.insert(0, str(_DIR))

import storage  # noqa: E402
import weather  # noqa: E402

log = logging.getLogger(__name__)

MUSIC_MAX_BYTES = 64
CARD_TITLE_MAX_BYTES = 20
CARD_BODY_MAX_BYTES = 128


def fit(text: str, max_bytes: int) -> str:
    """Trunca texto a como máximo `max_bytes` bytes UTF-8 sin cortar caracteres."""
    if max_bytes <= 0:
        return ""
    if len(text.encode("utf-8")) <= max_bytes:
        return text

    ellipsis = "…"
    ellipsis_bytes = len(ellipsis.encode("utf-8"))  # 3 bytes
    if max_bytes < ellipsis_bytes:
        out = []
        used = 0
        for ch in text:
            b = len(ch.encode("utf-8"))
            if used + b > max_bytes:
                break
            out.append(ch)
            used += b
        return "".join(out)

    budget = max_bytes - ellipsis_bytes
    out = []
    used = 0
    for ch in text:
        b = len(ch.encode("utf-8"))
        if used + b > budget:
            break
        out.append(ch)
        used += b
    return "".join(out) + ellipsis


class FishingApp(WatchApp):
    name = "fishing"
    description = "Selector de señuelos y registro offline-first de capturas de pesca"
    tick_interval = 60.0

    # Atributos sobreescribibles en tests para inyectar rutas temporales
    config_path: Path = _DIR / "config.json"
    catches_path: Path | None = None
    weather_cache_path: Path | None = None
    env_path: Path = _DIR / ".env"

    async def start(self) -> None:
        self.config: dict[str, Any] = weather.load_config(self.config_path)
        data_dir = Path(self.config.get("data_dir", "data"))
        if not data_dir.is_absolute():
            data_dir = self.config_path.resolve().parent / data_dir

        self._catches_path: Path = self.catches_path or (data_dir / "catches.jsonl")
        self._cache_path: Path = self.weather_cache_path or (data_dir / "last_weather.json")

        lures = self.config.get("lures") or ["Señuelo"]
        self.lures: list[str] = [str(x) for x in lures]
        self.lure_idx: int = 0
        self.today_count: int = storage.count_today(self._catches_path)
        self.weather_refresh_min: float = float(self.config.get("weather_refresh_min", 15))
        self._last_weather_fetch: float = time.monotonic()
        self._bg_tasks: set[asyncio.Task[Any]] = set()

        # Render inmediato desde caché para no bloquear el inicio en red lenta/offline
        self.current_weather: dict[str, Any] | None = weather.load_cache(self._cache_path)
        await self.render()

        # Actualiza clima en segundo plano
        self._spawn(self._refresh_weather())

    def _spawn(self, coro: Any) -> asyncio.Task[Any]:
        task = asyncio.create_task(coro)
        self._bg_tasks.add(task)
        task.add_done_callback(self._bg_tasks.discard)
        return task

    async def _refresh_weather(self) -> None:
        self._last_weather_fetch = time.monotonic()
        try:
            fresh = await asyncio.to_thread(
                weather.get_weather,
                self.config,
                cache_path=self._cache_path,
            )
        except Exception as exc:  # noqa: BLE001
            log.warning("Error actualizando clima: %s", exc)
            return
        if fresh is not None:
            self.current_weather = fresh
            await self.render()

    async def _sync_catches(self, url: str, key: str) -> None:
        try:
            synced = await asyncio.to_thread(
                storage.sync,
                url,
                key,
                path=self._catches_path,
            )
            if synced:
                log.info("Sincronizadas %d capturas con Supabase.", synced)
        except Exception as exc:  # noqa: BLE001
            log.warning("Sincronización diferida (sin red o error): %s", exc)

    def _format_lines(self) -> tuple[str, str]:
        lure = self.lures[self.lure_idx]
        suffix = f" | {self.today_count}"
        lure_budget = MUSIC_MAX_BYTES - len(suffix.encode("utf-8"))
        line1 = fit(f"{fit(lure, lure_budget)}{suffix}", MUSIC_MAX_BYTES)

        if self.current_weather:
            p = float(self.current_weather["pressure_hpa"])
            arrow = str(self.current_weather.get("trend_arrow", "→"))
            w = float(self.current_weather["wind_kmh"])
            line2 = fit(f"{p:.0f} hPa{arrow} | {w:.0f} km/h", MUSIC_MAX_BYTES)
        else:
            line2 = fit("Clima sin datos", MUSIC_MAX_BYTES)
        return line1, line2

    async def render(self) -> None:
        line1, line2 = self._format_lines()
        await self.screen.status(line1, line2)

    async def on_button(self, button: str) -> None:
        if button == "next":
            self.lure_idx = (self.lure_idx + 1) % len(self.lures)
            await self.render()
        elif button == "prev":
            self.lure_idx = (self.lure_idx - 1) % len(self.lures)
            await self.render()
        elif button in ("play", "pause"):
            lure = self.lures[self.lure_idx]
            lat = float(self.config.get("lat", 0.0))
            lon = float(self.config.get("lon", 0.0))

            storage.add_catch(
                lure=lure,
                lat=lat,
                lon=lon,
                weather_data=self.current_weather,
                path=self._catches_path,
            )
            self.today_count += 1

            title = fit(f"Captura #{self.today_count}", CARD_TITLE_MAX_BYTES)
            body = fit(f"Captura #{self.today_count} guardada ({lure})", CARD_BODY_MAX_BYTES)
            await self.screen.card(title, body)
            await self.render()

            url, key = storage.get_supabase_credentials(self.env_path)
            if url and key:
                self._spawn(self._sync_catches(url, key))

    async def tick(self) -> None:
        elapsed = time.monotonic() - self._last_weather_fetch
        if elapsed >= self.weather_refresh_min * 60.0:
            await self._refresh_weather()

    async def stop(self) -> None:
        for task in list(self._bg_tasks):
            task.cancel()
        if self._bg_tasks:
            await asyncio.gather(*self._bg_tasks, return_exceptions=True)
        self._bg_tasks.clear()
