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

## App compañera Android (spike, rama `argon/native-ble-spike`)
Objetivo a largo plazo: app compañera extensible (apps JS con el SDK de cmfkit, carátulas dinámicas, notificaciones), no solo pesca. Guía de la prueba: `custom/companion-spike/README.md`.

Hallazgos (2026-12-15):
- La app Capacitor original (`web/android`) no conectaba al reloj: la WebView no tiene Web Bluetooth y el Kotlin viejo (`WatchSyncService`, `SyncPlugin`, `ble/`, `protocol/`, `sync/`) usa otro framing/opcodes, sin login. No usarlo. Su README promete cosas que el código no hace.
- El protocolo completo y fiable está en TS (`web/src/lib/session.ts`, `protocol/`).
- Spike: `NativeBleTransport` (`@capacitor-community/bluetooth-le`) + `KeepAliveService`/`KeepAlivePlugin` (foreground connectedDevice + wake lock) + `MainActivity` reanuda la WebView en onPause/onStop. App de prueba `custom/companion-spike/alive-test.js`.
- `npm run build` falla en upstream por `public/*/index.json` desactualizado; usar `npx tsc -b; npx vite build`.
- Verificado en hardware (Watch 3 Pro, Xiaomi 25078PC3EG, Android 15): Bluetooth nativo, pairing (AT GETSECRET), login con clave guardada, foreground service OK.
- Botones de música (`FFFF:A05D`) mandan 2 bytes: `01 00` play/pausa (un solo botón), `02 00` anterior, `02 01` siguiente. Decodificador en `web/src/lib/apps/buttons.ts`. El core Python (`DEFAULT_BUTTON_MAP`, solo payload[0]) está mal para este reloj: anterior/siguiente llegan como "pause"; `custom/fishing` registraría capturas con ellos hasta corregirlo.
- `gemini_code` (Neon) falló dos veces con "status ERROR" vacío en esta tarea; se implementó a mano.

Resultado de la prueba de pantalla apagada: el proceso principal (FGS) sobrevive y mantiene BLE; el proceso de la WebView lo congela HyperOS (`SmartPower`) aunque se use `setRendererPriorityPolicy(IMPORTANT, false)`. Opción 1 (lógica en WebView) descartada → opción 2.

## App compañera nativa (opción 2)
Diseño en `custom/companion/DESIGN.md` (borrador, pendiente de revisión del usuario): núcleo Kotlin en el servicio (protocolo portado del TS, validado con `web/src/lib/__fixtures__/vectors.json`), apps JS en QuickJS (`dokar3/quickjs-kt`) con el mismo contrato del Worker web, carátulas con shim Canvas nativo, UI Compose, CDM para segundo plano. Decisiones del usuario (2026-12-15): UI nativa Compose, fork propio (`origin` = Kaplar1208/CMF-Open, `upstream` = TechJeeper/CMF-Open), nombre "CMF Companion" / `dev.cmfcompanion`, carátulas (fase 4) antes que notificaciones (fase 5).

Fase 0 hecha en la rama `companion/phase0`: proyecto Gradle en `companion/` (módulos `core`, `runtime`, `faces`, `app`; AGP 8.13, Kotlin 2.2.21, Compose BOM 2025.09, bytecode Java 17 compilado con el JDK 21 del PATH). `.\gradlew.bat test :app:assembleDebug` pasa. Fase 1 hecha en la rama `companion/phase1`: protocolo portado del TS a `companion/core` (`protocol/` Bytes, Crypto, Opcodes, Frame, Payloads, MusicButtons; `watchface/` Lz4, PhotoDial; `transport/Transport`; `Session` con corrutinas; `sim/SimWatch` con respuestas síncronas y botones de 2 bytes). 18 tests pasan, incluidos todos los vectores de `vectors.json`. Añadido `serialNumber()` (faltaba en TS). Fase 2 en la rama `companion/phase2`: `ble/BleTransport` (GATT nativo, una operación a la vez, escrituras sin respuesta), `watch/WatchService` (FGS connectedDevice, wake lock parcial, reconexión con `Backoff`, a partir del 4.º fallo `autoConnect=true`), `WatchStore` (clave cifrada con Android Keystore AES-GCM), `Companion.kt` (asociación CDM, presencia, `BootReceiver`), sonda `ProbeStats` (tick cada 30 s, pausa = hueco > 75 s, contadores en la pantalla de música), UI Compose `ui/WatchScreen`. Logs en logcat con la etiqueta `CMFCompanion`.
Probado en hardware 2026-12-15: asociación CDM → presencia → GATT listo (MTU 247, 3 canales) → pair/login/TIME/firmware OK; con pantalla apagada sigue respondiendo (prueba de 8 h en curso). La instalación por `adb install` falla con INSTALL_FAILED_USER_RESTRICTED: se copia el APK a `/sdcard/Download` y el usuario lo instala a mano.
Hallazgos: tras TIME el reloj envía sin pedirlo `FFFF:A056`, `BATTERY`, `FFFF:A06B`, `FFFF:A06A` y `DIAL_COMMAND_REPLY`; la petición de batería posterior expira porque la respuesta ya llegó antes Arreglado en `companion/phase2` (sin instalar aún): la batería se toma del mensaje espontáneo, los `*_ACK` no se registran, los opcodes desconocidos se registran en hex, y el decoder acepta un `APP_NOTIFICATION_ACK` cifrado de menos de 4 bytes (sin CRC). Pendiente: descifrar `A056`/`A06A`/`A06B` (¿`A06B` = el reloj pide el clima?).
Prueba de pantalla apagada: a los 13 min, 25 ticks, 0 pausas, hueco máx. 38 s, 15 botones respondidos, 0 reinicios; el teléfono aún no había entrado en doze profundo. Prueba ampliada (2026-12-15, 22:42 a 00:06, 84 min): 165 ticks, 0 pausas, hueco máx. 38 s, 0 reinicios, 0 desconexiones, 20 botones respondidos. Sin USB, el teléfono pasó por `device_idle=full` unos 15 min (23:02 a 23:17) y 2 min (00:04), y los ticks siguieron cada 30 s: el enlace aguanta el doze profundo, que es lo que mataba al WebView. El usuario dio la prueba por buena sin las 8 h. Falta medir el gasto de batería (hubo 36 min de pantalla encendida en medio: 46 % a 40 %). Opcodes nuevos: `FFFF:A090` (varias veces) y `A06B` dos veces a las 00:00:01, quizá una sincronización diaria al cambiar de fecha; su contenido se verá con el build que registra hex (`cmf-companion-fase2b.apk` en Descargas). Neon (`gemini_code`) falló por tercera vez con "agy finished with status ERROR" vacío; la fase 0 se escribió a mano.

Otros hallazgos del análisis: `stretch.js`, `journal.js` y `bpm.js` llaman `watch.notify`/`watch.vibrate`, que no existen en el SDK; el login del TS (`POLL + "CMF App Store"`) y el de Python (`0xA5 + "CMF Watch 3 Pro"`) difieren; 13 carátulas usan `Math.random` en vez de `env.random`.

## Pendientes
- Confirmar en hardware el mapeo de botones de música (`uv run cmfkit listen`); cmfkit lo marca como no confirmado. Si difiere, sobreescribir `button_map` en `FishingApp`.
- Confirmar que la fuente del reloj muestra ↑↓→ en la pantalla de música; si no, cambiar `trend_arrow` por texto (p. ej. `+`/`-`/`=`).
- Correr la prueba de pantalla apagada en el teléfono real y decidir opción 1 (extender web) u opción 2 (núcleo nativo Kotlin + motor JS).
- Reenvío de notificaciones del teléfono (no existe en ninguna variante); capturar con HCI snoop cómo lo hace Nothing X.
- Probar `storage.py sync` contra una tabla `catches` real en Supabase.
- La carátula es una imagen estática: para que el clima se actualice hay que regenerarla y reinstalarla (`watchface_gen.py --push`), p. ej. con una tarea programada.
