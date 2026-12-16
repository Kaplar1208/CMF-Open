# AGENTS.md

Notas para agentes que trabajen en este clon de `TechJeeper/CMF-Open` (cmfkit).

## Reglas
- No modificar el core (`src/cmfkit/`, `tests/` raíz, `pyproject.toml`): todo lo propio vive en `custom/`, para poder hacer `git pull` del upstream sin conflictos.
- Python 3.12 vía `uv` (el Python del sistema es 3.10): siempre `uv run ...`.
- Verificar con `uv run pytest -q` y `uv run ruff check custom/`.

## custom/fishing (carátula de pesca + app de capturas)
Spec original: `custom/fishing/SPEC.md`. Comandos: `custom/fishing/README.md`.

Decisiones (2026-12-15):
- cmfkit no tiene formato declarativo de carátula: `watchface build` convierte una imagen 466×466 a `.bin`. La hora la dibuja el reloj encima y se posiciona al instalar (`--style/--x/--y/--color`), así que `watchface_gen.py` deja libre la franja superior (y≈60–170) y no dibuja la hora.
- La pantalla de música solo tiene `screen.status(line1, line2)` (64 bytes UTF-8 cada una); las notificaciones `screen.card(title 20 B, body 128 B)`. `fishing_app.fit()` trunca por bytes.
- `play` y `pause` registran captura (el reloj alterna entre ambos con el mismo botón).
- El runner carga la app con `spec_from_file_location`: nada de imports relativos; `fishing_app.py` añade su carpeta a `sys.path`.
- Solo stdlib + Pillow (HTTP con `urllib`). Open-Meteo sin key; caché en `custom/fishing/data/last_weather.json`.
- `storage.sync` usa locks y relee el archivo tras el POST para no perder capturas añadidas durante la sincronización.
- La consola de Windows (cp1252) no imprime ↑↓→: los scripts hacen `sys.stdout.reconfigure(encoding="utf-8")`.
- `data/`, `out/` y `.env` de `custom/fishing` están en `.gitignore`.

## Pendientes
- Confirmar en hardware el mapeo de botones de música (`uv run cmfkit listen`); cmfkit lo marca como no confirmado. Si difiere, sobreescribir `button_map` en `FishingApp`.
- Confirmar que la fuente del reloj muestra ↑↓→ en la pantalla de música; si no, cambiar `trend_arrow` por texto (p. ej. `+`/`-`/`=`).
- Probar `storage.py sync` contra una tabla `catches` real en Supabase.
- La carátula es una imagen estática: para que el clima se actualice hay que regenerarla y reinstalarla (`watchface_gen.py --push`), p. ej. con una tarea programada.
