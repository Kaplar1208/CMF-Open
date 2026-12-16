# Diseño: app compañera Android para CMF Watch 3 Pro

Estado: **aprobado** · 2026-12-15

## 1. Objetivo

Una app Android propia que reemplace a Nothing X en el día a día y que permita **agregar
funciones al reloj sin recompilar**:

- Mantener el reloj conectado 24/7, **también con la pantalla apagada** en HyperOS.
- Ejecutar **apps del reloj** escritas en JS con el formato de cmfkit (las 38 de la tienda
  funcionan; la de pesca es una más).
- **Carátulas dinámicas** que se regeneran solas cada X minutos con datos (clima, luna…).
- Hora, clima y, en una fase posterior, **reenvío de notificaciones** del teléfono.

Fuera de alcance por ahora: firmware propio, iOS, publicar en Play Store.

## 2. Lo que ya sabemos (prueba del 2026-12-15)

Probado en un Xiaomi 25078PC3EG (Android 15, HyperOS) con el Watch 3 Pro real:

| Hecho | Consecuencia |
|---|---|
| Bluetooth nativo + emparejamiento (`AT GETSECRET`) + login con clave guardada funcionan con el protocolo de cmfkit | El protocolo documentado en el Pro 2 vale para el Watch 3 Pro |
| El proceso principal con servicio en primer plano **no** se congela; la conexión BLE siguió viva | Todo lo que deba funcionar con pantalla apagada vive en ese proceso |
| El proceso de la WebView **sí** se congela (HyperOS `SmartPower`), incluso con `RENDERER_PRIORITY_IMPORTANT` | Nada crítico puede depender de una WebView |
| Botones de música (`FFFF:A05D`) llegan en 2 bytes: `01 00` play/pausa, `02 00` anterior, `02 01` siguiente | Mapeo confirmado; el de cmfkit (1 byte) es incorrecto para este reloj |

## 3. Arquitectura

```
┌──────────────────────── proceso principal (nunca se congela) ────────────────────────┐
│                                                                                       │
│  WatchService (foreground, connectedDevice, wake lock parcial)                        │
│   ├─ BleLink ............ GATT nativo, cola de escrituras, reconexión con backoff      │
│   ├─ Session ............ protocolo CMF en Kotlin (frames F5, AES, login, opcodes)    │
│   ├─ AppRuntime ......... QuickJS (quickjs-kt): ejecuta apps JS del formato cmfkit     │
│   ├─ FaceEngine ......... dibuja carátulas JS con un shim de Canvas → RGB565 → subida  │
│   ├─ Sync ............... hora, clima (Open-Meteo), luna; cada X min                   │
│   └─ NotificationBridge . (fase 5) NotificationListenerService → notify del reloj      │
│                                                                                       │
│  UI (Jetpack Compose) ── se comunica con el servicio vía StateFlow/binder              │
│   └─ si la UI está cerrada o congelada, el servicio sigue igual                       │
└───────────────────────────────────────────────────────────────────────────────────────┘
```

### 3.1 Módulos (Gradle)

| Módulo | Tipo | Contenido | Pruebas |
|---|---|---|---|
| `core` | Kotlin/JVM puro | frames, crypto, payloads, opcodes, `Session`, LZ4, RGB565, contenedor de foto, `SimWatch` | JUnit en la PC, sin teléfono |
| `runtime` | Kotlin/JVM + quickjs-kt | host de apps JS: API `watch`, timers, `fetch`, storage, settings | JUnit con `SimWatch` |
| `faces` | Android | shim Canvas 2D → `android.graphics.Canvas` | test instrumentado + comparación de imágenes |
| `app` | Android | servicio, BLE, CDM, UI Compose, catálogo, onboarding HyperOS | manual en el teléfono |

`core` y `runtime` no dependen de Android: se prueban en la PC con el simulador, igual
que hicimos con Python.

### 3.2 Protocolo (`core`)

Se porta desde la versión **TypeScript** (`web/src/lib/session.ts` + `protocol/`), que es
la más completa y la que verificamos en hardware. Python queda como segunda referencia.

- **Framing:** cabecera F5 de 11 bytes (big-endian), fragmentación por MTU, reensamblado
  por opcode, resincronización.
- **Cripto:** AES-128-CBC con IV fijo, PKCS7, CRC32 LE dentro del cifrado; SHA-256 para
  `sign`, `authkey` y `sessionKey` (todo en `javax.crypto` / `MessageDigest`).
- **Sesión:** correlación por opcode con timeouts (8 s base, 60 s para emparejar),
  `pair`, `login` (con el reintento del TS), `setMusic`, `notify`, `setWeather`,
  `setContacts`, `uploadPhotoDial`, batería, firmware, `findWatch`, comandos AT.
- **Imágenes:** LZ4 de bloque, RGB565 con máscara redonda y contenedor de foto 466/270.
- **Pruebas:** `web/src/lib/__fixtures__/vectors.json` (claves, tramas, payloads y un
  dial generado por Python) más un `SimWatch` portado del TS. **La fase 1 no avanza si
  todos los vectores no coinciden byte a byte.**
- Dudas a resolver: el TS manda `POLL + "CMF App Store"` como nombre en el login y
  Python `0xA5 + "CMF Watch 3 Pro"`; probar cuál prefiere el reloj (los dos funcionan con
  el TS). Diales estructurados: después (solo existen en TS).

### 3.3 Conexión y segundo plano (`app`)

- **Asociación con CompanionDeviceManager (CDM)** al emparejar, pidiendo
  `REQUEST_COMPANION_START_FOREGROUND_SERVICES_FROM_BACKGROUND` y
  `REQUEST_COMPANION_RUN_IN_BACKGROUND`. Da exención de batería oficial, permite arrancar
  el servicio desde segundo plano y observar la presencia del reloj (API nueva en
  Android 16, antigua en 12–15). No hay informes de cómo lo trata HyperOS: hay que medirlo.
- **Servicio en primer plano** `connectedDevice`, wake lock parcial, `START_STICKY`.
- **Reconexión:** al perder el enlace, reintento con backoff (2 s → 5 min) más
  `autoConnect=true` como red de seguridad; al reconectar, `login` con la clave guardada.
- **Clave del reloj** en `EncryptedSharedPreferences` (o Keystore), nunca en texto plano.
- **Onboarding HyperOS:** una pantalla que guía a los ajustes que el sistema no deja tocar
  por código (inicio automático, batería "Sin restricciones", bloqueo en recientes,
  "Pausar actividad de la app" desactivado).

### 3.4 Motor de apps (`runtime`)

- **Motor (fase 3):** quickjs-kt 1.0.15 con Kotlin 2.4. Las razones de esa versión están en AGENTS.md.
- **Motor:** `dokar3/quickjs-kt` (QuickJS, Apache-2.0): ES modules, `evaluate` suspendible,
  funciones async expuestas desde Kotlin. Alternativa si falla: Zipline. V8 (Javet) se
  descarta por tamaño.
- **Contrato a respetar** (idéntico al Worker web, para que las apps existentes funcionen):
  - Módulo con `export const manifest` y `export default { start, onButton, tick, stop }`.
  - Objeto `watch`: `settings`, `status`, `card`, `ticker`, `menu`, `buzz`,
    `storage.get/set`, `log`, `exit`.
  - Una sola cola por app: `start`, `onButton`, `tick` y `stop` nunca se solapan; un tick
    no se encola si el anterior sigue; los botones sí se encolan.
  - `tickInterval` por defecto 1 s, mínimo 0.25 s, `null` lo desactiva; `stop` con
    1,5 s de gracia; fuente máx. 512 KB; errores en handlers no matan la app.
  - Deduplicación de `status`/`ticker`/`menu` como `screen.ts`.
- **Globals que el host implementa:** `setTimeout`/`setInterval`, `Date`, `console`,
  `fetch` (solo con `permissions: ['network']`), `Intl.DateTimeFormat` básico
  (lo usa `world-clock`), `TextEncoder`. QuickJS trae `Date`/`Math`/`JSON`.
- **Aislamiento:** un contexto QuickJS por app, con límite de memoria y de tiempo por
  llamada (a medir con quickjs-kt).
- **Compatibilidad extra:** alias `watch.vibrate → buzz` y `watch.notify → card`, porque
  `stretch.js`, `journal.js` y `bpm.js` los usan sin comprobar que existan.
- **Una app activa a la vez** en la pantalla de música (como hoy); varias apps "de fondo"
  quedan para después.

### 3.5 Carátulas dinámicas (`faces`)

- Mismo formato de cmfkit: `export const face = {...}` y `draw(ctx, env)`.
- Se dibujan en Kotlin con un **shim de Canvas 2D** sobre `android.graphics.Canvas`. Las
  31 carátulas solo usan formas, trazos, transformaciones, gradientes lineales, radiales
  y cónicos (→ `SweepGradient`), sombras (→ `setShadowLayer`), texto con fuentes
  genéricas, `getImageData`/`putImageData` y copiar el propio canvas. Nada exótico.
- **Extensión nuestra:** `env.data` con clima, luna y lo que publiquen las apps
  (p. ej. capturas de pesca del día), para que una carátula muestre datos vivos.
- Cada `refreshMinutes` (por carátula) se vuelve a dibujar, se codifica y se sube con
  `uploadPhotoDial`, solo si la imagen cambió.
- Las diferencias de fuentes (Roboto frente a las del navegador) cambian un poco las
  medidas del texto; se acepta.

### 3.6 Interfaz (`app`)

Jetpack Compose, mínima al principio:

1. **Reloj:** estado de conexión, batería, emparejar/olvidar, onboarding HyperOS.
2. **Apps:** catálogo (mismo `index.json` de cmfkit, desde URL configurable), instalar
   desde URL o archivo, ajustes por app generados desde `manifest.settings`, iniciar/detener.
3. **Carátulas:** galería, ajustes, intervalo de refresco.
4. **Registro:** log de Bluetooth y de apps, para depurar.

Se descarta reutilizar la UI web: depende de ejecutar apps en la WebView y habría que
reescribir buena parte de ella para hablar con el servicio.

### 3.7 Dónde vive el código

Proyecto Gradle nuevo en `companion/` en la raíz del repo, en **un fork tuyo** de
CMF-Open, con `applicationId` propio (p. ej. `dev.cmfcompanion`), para que conviva con
la app de prueba y no choque con el código del autor original. Lo que sirva a todos
(mapeo de botones, arreglo del core Python) se propone al repo original por separado.

## 4. Fases

Cada fase termina con algo que se puede probar. Neon implementa por partes; Claude
revisa el diff, corre las pruebas y corrige.

| Fase | Entrega | Cómo se valida | Tamaño aprox. |
|---|---|---|---|
| **0. Esqueleto** | Fork, proyecto `companion/` con los 4 módulos, CI local (`gradlew test`) | compila | pequeño |
| **1. Protocolo** | `core` completo + `SimWatch` Kotlin | todos los vectores de `vectors.json` + sesión contra el simulador | ~1500 líneas |
| **2. Conexión 24/7** | servicio, BLE, CDM, reconexión, login, botones; UI de "Reloj" | **prueba de pantalla apagada 8 h** con un tick nativo; botones al instante | ~900 líneas |
| **3. Apps JS** | `runtime` con QuickJS; UI de "Apps" | `alive-test.js` con pantalla apagada; 5 apps de la tienda (incl. `weather-live`, `world-clock`, `morse`); **app de pesca en JS** | ~1000 líneas |
| **4. Carátulas** | shim Canvas + refresco periódico + `env.data`; UI de "Carátulas" | las 31 carátulas dibujan sin errores; comparación visual con la web; **carátula de pesca en JS** con clima real | ~900 líneas |
| **5. Notificaciones** | `NotificationListenerService` → reloj | WhatsApp y llamadas llegan al reloj con Nothing X desinstalada o detenida | depende de la captura |
| **6. Extras** | clima en el reloj, contactos, buscar teléfono, diales estructurados | manual | según se necesite |

**Criterio de éxito global:** 1 semana de uso diario sin Nothing X, sin abrir la app, con
el reloj respondiendo siempre.

## 5. Riesgos

| Riesgo | Mitigación |
|---|---|
| HyperOS mata también el proceso principal tras horas | CDM + onboarding de ajustes; la fase 2 mide 8 h antes de seguir |
| quickjs-kt no cumple (async, límites, 16 KB page size) | probarlo en la fase 3 antes de construir encima; plan B Zipline |
| Reenvío de notificaciones: formato desconocido (iconos, tipo de app) | captura HCI de Nothing X con `cmfkit snoop` antes de la fase 5 |
| Android 15 oculta códigos OTP a listeners no confiables y bloquea "ajustes restringidos" en apps instaladas a mano | aceptar el texto oculto; guiar al usuario a permitir ajustes restringidos |
| Los botones de volumen u otros gestos no están mapeados | registrar todo `raw:` y ampliar el decodificador |
| Mantener un fork divergente | todo lo nuestro en `companion/` y `custom/`; el resto se sincroniza con el original |

## 6. Decisiones (2026-12-15)

1. **UI nativa (Jetpack Compose)**, no se reutiliza la web.
2. **Fork en GitHub** creado con `gh` desde la cuenta del usuario. Un fork de un repo
   público es público: no subir datos personales (coordenadas reales, claves, `.env`).
3. **Nombre:** "CMF Companion", `applicationId` `dev.cmfcompanion`.
4. **Orden:** carátulas (fase 4) antes que notificaciones (fase 5).
