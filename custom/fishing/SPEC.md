# SPEC: Fishing Companion & Dynamic Weather Watchface para CMF Watch 3 Pro (`cmfkit`)

## 1. Contexto y Objetivo
Construir una extensión modular sobre el repositorio `TechJeeper/CMF-Open` (`cmfkit`, Python 3.12+ con `uv`) para un **CMF Watch 3 Pro** (pantalla circular AMOLED 466×466 px, conexión BLE).

El proyecto tiene dos módulos independientes que deben poder ejecutarse y probarse primero en el simulador de `cmfkit` (`--sim`) antes de conectar el reloj físico:
1. **Carátula dinámica de pesca y clima (`fishing_face`):** Genera una imagen 466×466 con datos meteorológicos y lunares en vivo, la compila a `.bin` usando `cmfkit` y la sube al reloj.
2. **Widget interactivo de capturas (`fishing_app`):** Una `WatchApp` que usa la pantalla de música y sus botones (`Prev`, `Next`, `Play/Pause`) para cambiar el señuelo activo y registrar capturas sin sacar el teléfono.

---

## 2. Reglas de Arquitectura y Restricciones
- **No modificar el core de `cmfkit`:** Todo el código nuevo debe vivir en `custom/fishing/` para facilitar `git pull` futuros.
- **Offline-first:** En zonas de pesca suele no haber señal. Las capturas deben guardarse siempre primero en un archivo local (`data/catches.jsonl`) con bandera `synced: false`, y sincronizarse opcionalmente a Supabase cuando haya conexión.
- **Inspección previa obligatoria:** Antes de escribir código, inspeccionar `src/cmfkit/apps/` (ej. `stopwatch_app.py` o `pomodoro`) y el CLI de `watchface build` para usar las interfaces, clases base y firmas exactas de la versión instalada en este repo.
- **Sin API keys obligatorias para clima:** Usar **Open-Meteo** (gratis, sin key).

---

## 3. Estructura de Archivos Propuesta
```text
custom/fishing/
├── config.json          # Coordenadas, lista de señuelos, intervalos y Supabase opcional
├── weather.py           # Cliente Open-Meteo + cálculo de tendencia barométrica y fase lunar
├── watchface_gen.py     # Generador de imagen 466x466 (Pillow) + wrapper para cmfkit watchface build
├── storage.py           # Persistencia local (JSONL) + sync opcional a Supabase REST API
├── fishing_app.py       # WatchApp para cmfkit (controles de música + notificaciones)
└── tests/
    └── test_fishing.py  # Tests unitarios (clima, fase lunar, storage, generación PNG)
```

---

## 4. Especificación Funcional

### Módulo A: `weather.py` (Clima y Fase Lunar)
- Consultar Open-Meteo (`/v1/forecast`) con `lat` y `lon` de `config.json`:
  - `current`: `temperature_2m`, `wind_speed_10m`, `wind_direction_10m`, `pressure_msl`.
  - `hourly`: `pressure_msl` (últimas 3 horas) para calcular la **tendencia barométrica**:
    - Diferencia mayor a `+0.5 hPa`: `↑` (subiendo)
    - Diferencia menor a `-0.5 hPa`: `↓` (bajando)
    - Entre ambos: `→` (estable)
- Calcular la **fase lunar** localmente (porcentaje de iluminación y nombre corto: Nueva, Creciente, Llena, Menguante) sin dependencias externas pesadas.
- Cachear la última respuesta válida en `data/last_weather.json` para fallback si no hay red.

### Módulo B: `watchface_gen.py` (Carátula 466×466)
- Usar `Pillow` (`PIL`) para renderizar un fondo oscuro de alto contraste (optimizado para AMOLED y visibilidad bajo sol) en `466×466` px con margen de seguridad circular (todo el contenido dentro de un radio de 205 px desde el centro).
- Layout mínimo:
  - **Centro superior:** Hora y fecha (o dejar espacio limpio si `cmfkit` superpone la hora nativa; verificar cómo maneja `watchface build` los elementos digitales).
  - **Bloque izquierdo:** Presión barométrica + flecha de tendencia (ej. `1014 hPa ↑`).
  - **Bloque derecho:** Viento + dirección cardinal (ej. `12 km/h NE`) y temperatura (`24°C`).
  - **Parte inferior:** Icono/texto de fase lunar (ej. `Luna 72%`).
- Invocar el flujo de `cmfkit watchface build` para generar `fishing_face.bin` y `preview.png`.
- Flag CLI `--push` para enviarla al reloj conectado (o solo `--preview` para desarrollo local).

### Módulo C: `fishing_app.py` (`WatchApp` de Capturas)
- Heredar de la clase base de apps de `cmfkit`.
- Cargar lista de señuelos/arreglos desde `config.json` (ej. `["Senko Negro/Rojo (Texas)", "Senko Verde (Wacky)", "Jig", "Crankbait"]`).
- **Mapeo de pantalla de música:**
  - **Título:** `<Señuelo activo> | <Total hoy>` (truncado limpiamente para caber en pantalla).
  - **Artista:** `<Presión hPa + tendencia> | <Viento km/h>`.
- **Mapeo de controles del reloj:**
  - `Next`: Siguiente señuelo en la lista (circular) y refresca pantalla.
  - `Prev`: Señuelo anterior en la lista (circular) y refresca pantalla.
  - `Play/Pause`: Registra una captura con timestamp ISO-8601, señuelo activo, coordenadas de `config.json` y snapshot del clima actual.
    - Incrementa el contador de la sesión.
    - Envía una notificación corta al reloj: `"Captura #<N> guardada (<Señuelo>)"`.
    - Dispara intento de sync no bloqueante si Supabase está configurado.

### Módulo D: `storage.py` (Persistencia + Supabase opcional)
- Guardar cada captura como una línea JSON en `data/catches.jsonl`.
- Esquema de registro:
  ```json
  {
    "id": "uuid4",
    "timestamp": "2026-12-15T16:30:00-06:00",
    "lure": "Senko Negro/Rojo (Texas)",
    "lat": 25.70,
    "lon": -99.25,
    "pressure_hpa": 1014.2,
    "pressure_trend": "up",
    "wind_kmh": 11.5,
    "temp_c": 23.0,
    "moon_phase": "Creciente 65%",
    "synced": false
  }
  ```
- Si `SUPABASE_URL` y `SUPABASE_KEY` existen en variables de entorno (`.env`), incluir un comando `sync` que suba los registros con `synced: false` vía `POST /rest/v1/catches` y actualice su estado local.

---

## 5. Plan de Ejecución para Claude Code
1. **Explorar el repo:** Leer `src/cmfkit/apps/` y el módulo de `watchface` para confirmar APIs reales antes de codificar.
2. **Implementar `weather.py` y `storage.py`** con sus pruebas unitarias en `pytest`.
3. **Implementar `watchface_gen.py`** y generar un `preview.png` verificable.
4. **Implementar `fishing_app.py`** y probar el flujo completo (`next`, `prev`, `play`) usando `uv run cmfkit --sim run custom/fishing/fishing_app.py`.
5. **Documentar en `custom/fishing/README.md`** los comandos exactos para:
   - Generar preview de carátula.
   - Subir carátula al reloj real.
   - Correr la app en simulador y en reloj real.
   - Sincronizar capturas pendientes.