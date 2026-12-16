# Fishing Companion & Carátula Dinámica para CMF Watch 3 Pro

Extensión modular sobre `cmfkit` (todo contenido dentro de `custom/fishing/`) que incluye:

1. **Carátula dinámica (`watchface_gen.py`)**: renderiza una imagen 466×466 de alto contraste para AMOLED con presión barométrica y tendencia, viento + rumbo cardinal, temperatura y fase lunar (dejando libre la zona superior donde el reloj dibuja la hora nativa), compila el `.bin` con `cmfkit` y puede subirlo al reloj o al simulador.
2. **Widget interactivo de capturas (`fishing_app.py`)**: una `WatchApp` offline-first que usa la pantalla de música y sus controles (`next`, `prev`, `play`/`pause`) para cambiar el señuelo activo y registrar capturas en `custom/fishing/data/catches.jsonl`, con sincronización opcional a Supabase.

---

## Configuración

- Edita `custom/fishing/config.json` para ajustar coordenadas (`lat`, `lon`), lista de señuelos (`lures`), intervalo de refresco (`weather_refresh_min`) y posición/estilo del reloj nativo (`watchface`).
- *(Opcional)* Para sincronizar capturas con Supabase, copia `custom/fishing/.env.example` a `custom/fishing/.env` y rellena `SUPABASE_URL` y `SUPABASE_KEY` (o defínelas como variables de entorno).

---

## Comandos (PowerShell, desde la raíz del repositorio)

### 1. Consultar clima actual y fase lunar
```powershell
uv run python custom/fishing/weather.py
```

### 2. Generar carátula y preview local
Genera `custom/fishing/out/fishing_face.png`, `fishing_face.bin` y `preview.png` (decodificado como lo verá el reloj):
```powershell
uv run python custom/fishing/watchface_gen.py --preview
```

### 3. Subir carátula al simulador o al reloj real
En el simulador (`--sim`):
```powershell
uv run python custom/fishing/watchface_gen.py --push --sim
```

En el reloj real (Bluetooth BLE):
```powershell
uv run python custom/fishing/watchface_gen.py --push
```
*(Puedes añadir `--address XX:XX:XX:XX:XX:XX` y `--style 0 --x 56 --y 77 --color FFFF` si deseas sobreescribir `config.json`.)*

### 4. Correr la app de capturas en el simulador
```powershell
uv run cmfkit --sim run custom/fishing/fishing_app.py
```
En la consola del simulador escribe `next`, `prev`, `play` (o `pause`) y pulsa **Enter** para simular los botones multimedia del reloj; escribe `q` para salir.

### 5. Correr la app de capturas en el reloj real
```powershell
uv run cmfkit run custom/fishing/fishing_app.py
```

> **Nota sobre botones en hardware:** El mapeo de códigos `MUSIC_BUTTON` en el CMF Watch 3 Pro está sin confirmar en hardware real. Antes de salir a pescar, verifica los códigos que emite tu reloj ejecutando:
> ```powershell
> uv run cmfkit listen
> ```
> y pulsando los controles de música en el reloj. Si difieren de `DEFAULT_BUTTON_MAP`, puedes sobreescribir `button_map` en `FishingApp`.

### 6. Listar y sincronizar capturas guardadas
Ver capturas locales (`custom/fishing/data/catches.jsonl`):
```powershell
uv run python custom/fishing/storage.py list
```

Sincronizar capturas pendientes con Supabase (`POST /rest/v1/catches`):
```powershell
uv run python custom/fishing/storage.py sync
```

### 7. Ejecutar pruebas unitarias y de integración (sin red)
```powershell
uv run pytest custom/fishing/tests
```
