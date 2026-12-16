"""Persistencia offline-first (JSONL) y sincronización opcional con Supabase REST."""

from __future__ import annotations

import argparse
import json
import os
import sys
import threading
import urllib.error
import urllib.request
import uuid
from datetime import date, datetime
from pathlib import Path
from typing import Any

BASE_DIR = Path(__file__).resolve().parent
DEFAULT_CATCHES_PATH = BASE_DIR / "data" / "catches.jsonl"
DEFAULT_ENV_PATH = BASE_DIR / ".env"

# add_catch corre en el loop de la app y sync en un hilo (asyncio.to_thread).
_FILE_LOCK = threading.Lock()
_SYNC_LOCK = threading.Lock()


def load_env(env_path: Path | None = None) -> dict[str, str]:
    """Lee un archivo .env simple (KEY=VALUE) y lo combina con os.environ."""
    values: dict[str, str] = {}
    path = env_path if env_path is not None else DEFAULT_ENV_PATH
    if path.is_file():
        for raw_line in path.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, val = line.split("=", 1)
            key = key.strip()
            val = val.strip()
            if len(val) >= 2 and val[0] == val[-1] and val[0] in ("'", '"'):
                val = val[1:-1]
            if key:
                values[key] = val
    values.update(os.environ)
    return values


def get_supabase_credentials(env_path: Path | None = None) -> tuple[str | None, str | None]:
    """Devuelve (SUPABASE_URL, SUPABASE_KEY) desde .env o variables de entorno."""
    env = load_env(env_path)
    url = env.get("SUPABASE_URL") or None
    key = env.get("SUPABASE_KEY") or None
    return (url, key)


def add_catch(
    lure: str,
    lat: float,
    lon: float,
    weather_data: dict[str, Any] | None = None,
    *,
    path: Path = DEFAULT_CATCHES_PATH,
    timestamp: datetime | None = None,
) -> dict[str, Any]:
    """Agrega una captura en formato JSONL y devuelve el registro guardado."""
    ts = (timestamp or datetime.now().astimezone()).isoformat(timespec="seconds")
    w = weather_data or {}

    moon_str: str | None = None
    if "moon_name" in w and "moon_pct" in w and w["moon_name"] is not None and w["moon_pct"] is not None:
        moon_str = f"{w['moon_name']} {w['moon_pct']}%"
    elif "moon_phase" in w:
        moon_str = w["moon_phase"]

    record: dict[str, Any] = {
        "id": str(uuid.uuid4()),
        "timestamp": ts,
        "lure": lure,
        "lat": lat,
        "lon": lon,
        "pressure_hpa": w.get("pressure_hpa"),
        "pressure_trend": w.get("pressure_trend"),
        "wind_kmh": w.get("wind_kmh"),
        "temp_c": w.get("temp_c"),
        "moon_phase": moon_str,
        "synced": False,
    }

    path.parent.mkdir(parents=True, exist_ok=True)
    with _FILE_LOCK, path.open("a", encoding="utf-8") as fh:
        fh.write(json.dumps(record, ensure_ascii=False) + "\n")
    return record


def load_catches(path: Path = DEFAULT_CATCHES_PATH) -> list[dict[str, Any]]:
    """Carga todos los registros del archivo JSONL."""
    if not path.is_file():
        return []
    records: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as fh:
        for line in fh:
            stripped = line.strip()
            if stripped:
                records.append(json.loads(stripped))
    return records


def count_today(path: Path = DEFAULT_CATCHES_PATH, *, today: date | None = None) -> int:
    """Cuenta las capturas cuya fecha local coincide con hoy."""
    target = today or datetime.now().astimezone().date()
    total = 0
    for rec in load_catches(path):
        ts = rec.get("timestamp")
        if not ts:
            continue
        try:
            if datetime.fromisoformat(ts).date() == target:
                total += 1
        except ValueError:
            continue
    return total


def pending(path: Path = DEFAULT_CATCHES_PATH) -> list[dict[str, Any]]:
    """Devuelve los registros con synced == False."""
    return [rec for rec in load_catches(path) if not rec.get("synced", False)]


def _rewrite_atomic(path: Path, records: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp_path = path.with_suffix(path.suffix + ".tmp")
    with tmp_path.open("w", encoding="utf-8") as fh:
        for rec in records:
            fh.write(json.dumps(rec, ensure_ascii=False) + "\n")
    os.replace(tmp_path, path)


def sync(
    url: str | None = None,
    key: str | None = None,
    *,
    path: Path = DEFAULT_CATCHES_PATH,
    env_path: Path | None = None,
    timeout: float = 8.0,
) -> int:
    """Sube capturas pendientes a Supabase REST API y marca synced=True atómicamente."""
    if not url or not key:
        env_url, env_key = get_supabase_credentials(env_path)
        url = url or env_url
        key = key or env_key
    if not url or not key:
        raise ValueError("Faltan SUPABASE_URL y/o SUPABASE_KEY (en entorno o custom/fishing/.env).")

    # Un solo sync a la vez: evita subir duplicados si se disparan dos seguidos.
    with _SYNC_LOCK:
        return _sync_locked(url, key, path=path, timeout=timeout)


def _sync_locked(url: str, key: str, *, path: Path, timeout: float) -> int:
    to_sync = pending(path)
    if not to_sync:
        return 0

    payload = [{k: v for k, v in rec.items() if k != "synced"} for rec in to_sync]
    endpoint = f"{url.rstrip('/')}/rest/v1/catches"
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        endpoint,
        data=body,
        method="POST",
        headers={
            "apikey": key,
            "Authorization": f"Bearer {key}",
            "Content-Type": "application/json",
            "Prefer": "return=minimal",
        },
    )

    with urllib.request.urlopen(req, timeout=timeout) as resp:
        status = getattr(resp, "status", resp.getcode())
        if not (200 <= status < 300):
            raise urllib.error.HTTPError(endpoint, status, f"HTTP {status}", resp.headers, None)

    # Releer tras el POST: pudieron agregarse capturas mientras esperábamos la red.
    synced_ids = {rec["id"] for rec in to_sync if "id" in rec}
    with _FILE_LOCK:
        all_records = load_catches(path)
        for rec in all_records:
            if rec.get("id") in synced_ids:
                rec["synced"] = True
        _rewrite_atomic(path, all_records)
    return len(to_sync)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description="Gestión local y sincronización de capturas de pesca.")
    parser.add_argument("--path", type=Path, default=DEFAULT_CATCHES_PATH, help="Ruta del archivo catches.jsonl")
    sub = parser.add_subparsers(dest="cmd", required=True)
    sub.add_parser("list", help="Lista las capturas guardadas localmente")
    sub.add_parser("sync", help="Sincroniza capturas pendientes con Supabase")

    args = parser.parse_args(argv)
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")  # consola Windows cp1252
    if args.cmd == "list":
        records = load_catches(args.path)
        if not records:
            print("No hay capturas registradas.")
            return
        for i, rec in enumerate(records, 1):
            mark = "✓" if rec.get("synced") else "…"
            print(
                f"{i:2d}. [{mark}] {rec.get('timestamp', '?')} | {rec.get('lure', '?')} | "
                f"{rec.get('pressure_hpa', '?')} hPa ({rec.get('pressure_trend', '?')}) | "
                f"{rec.get('wind_kmh', '?')} km/h | {rec.get('temp_c', '?')}°C | {rec.get('moon_phase', '?')}"
            )
    elif args.cmd == "sync":
        try:
            count = sync(path=args.path)
            print(f"Sincronizadas {count} captura(s).")
        except (ValueError, urllib.error.URLError, OSError) as exc:
            sys.exit(f"Error al sincronizar: {exc}")


if __name__ == "__main__":
    main()
