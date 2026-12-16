# Prueba: Bluetooth nativo + pantalla apagada (app Android)

Objetivo: saber si la app Android de cmfkit (Capacitor, `web/android/`) puede mantener el
reloj conectado y las apps JS funcionando **con la pantalla del teléfono apagada**. El
resultado decide la arquitectura de la app compañera (ver `AGENTS.md`).

Qué cambió para esta prueba:
- `web/src/lib/transport/nativeble.ts`: conexión Bluetooth nativa con
  `@capacitor-community/bluetooth-le` (la WebView de Android no tiene Web Bluetooth). Usa
  el mismo protocolo TypeScript que la versión web.
- `KeepAliveService` + `KeepAlivePlugin` (Kotlin): servicio en primer plano con wake lock
  mientras hay un reloj conectado. `MainActivity` evita que la WebView pause el JS.
- `alive-test.js`: app de prueba que mide pausas y cuenta los botones.

## 1. Compilar el APK (en la PC)

```powershell
cd D:\Proyectos\CMF-Watch\CMF-Open\web
npx tsc -b
npx vite build
npx cap sync android
cd android
.\gradlew.bat assembleDebug
```

(`npm run build` falla en el repo original porque `public/*/index.json` está
desactualizado; `tsc` + `vite build` es lo mismo sin esa comprobación.)

El APK queda en `web\android\app\build\outputs\apk\debug\app-debug.apk`.

## 2. Instalarlo en el teléfono

Con el teléfono conectado por USB y la depuración USB activada:

```powershell
adb install -r D:\Proyectos\CMF-Watch\CMF-Open\web\android\app\build\outputs\apk\debug\app-debug.apk
```

Sin cable: copia el APK al teléfono y ábrelo (permite "instalar apps desconocidas").

## 3. Preparar
1. Desconecta el reloj de **Nothing X** (o fuerza su cierre). El reloj solo acepta una conexión.
2. Abre la app **CMF App Store** → **Connect watch** → **CMF Watch over Bluetooth**.
   Acepta los permisos de Bluetooth y de notificaciones, elige tu reloj y **acepta el
   emparejamiento en la pantalla del reloj**.
3. En el mismo diálogo pulsa **Exclude from battery optimisation** y acepta.
4. Debe aparecer la notificación fija "CMF conectado".
5. Instala la app de prueba: **Sideload** → elige `alive-test.js` (cópialo al teléfono) o
   pega la URL raw del archivo si está en GitHub. Ábrela y pulsa **Run**.

## 4. La prueba
1. En el reloj abre la pantalla de **música**: debe mostrar `- #0` y `0 min · ticks 0 · pausas 0`.
2. Pulsa cada botón (anterior, siguiente, play/pausa) y anota qué nombre aparece. Si sale
   `raw:XX`, anota el código: así confirmamos el mapeo real de tu reloj.
3. **Apaga la pantalla del teléfono** y déjalo en el bolsillo o en la mesa 30–60 minutos.
4. Cada ~10 minutos pulsa un botón en el reloj y mira si la pantalla de música responde.
5. Al final pulsa **play**: llega una notificación con los minutos, el hueco máximo entre
   ticks y las pausas.

## 5. Cómo leer el resultado
- **Éxito:** los botones respondieron siempre, `pausas 0` y hueco máximo ≈ 30 s → la
  opción 1 (extender la app web) es viable.
- **Pausas pero botones OK:** Android frena los timers pero no la conexión; se puede
  resolver moviendo los ticks a nativo.
- **Botones sin respuesta o desconexión:** la WebView no aguanta en segundo plano → hay
  que ir al núcleo nativo (opción 2).

Anota también: modelo de teléfono, versión de Android y si la notificación "CMF conectado"
siguió visible.
