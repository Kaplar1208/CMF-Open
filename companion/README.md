# CMF Companion

App compañera Android para el CMF Watch 3 Pro: mantiene el reloj conectado 24/7 (también
con la pantalla apagada), ejecuta apps del reloj escritas en JS con el formato de cmfkit
y genera carátulas dinámicas. Diseño completo: [`../custom/companion/DESIGN.md`](../custom/companion/DESIGN.md).

Estado: **fase 0** (esqueleto del proyecto).

## Módulos

| Módulo | Tipo | Qué contiene |
|---|---|---|
| `core` | Kotlin/JVM | Protocolo del reloj (fase 1). Hoy: utilidades hex y los vectores compartidos en `src/test/resources/vectors.json` |
| `runtime` | Kotlin/JVM | Motor de apps JS con QuickJS (fase 3) |
| `faces` | Android library | Dibujo de carátulas con un shim de Canvas (fase 4) |
| `app` | Android app | Servicio, Bluetooth, interfaz Compose |

`core` y `runtime` no dependen de Android: sus tests corren en la PC.

## Compilar y probar

```powershell
cd D:\Proyectos\CMF-Watch\CMF-Open\companion
.\gradlew.bat test
.\gradlew.bat :app:assembleDebug
```

El APK queda en `app\build\outputs\apk\debug\app-debug.apk`. Para instalarlo en el
teléfono conectado por USB:

```powershell
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Requisitos: JDK 17 o superior y el Android SDK (`ANDROID_HOME`).
