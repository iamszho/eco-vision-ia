# Reciclaje IA — App Android (demo)

App de una sola pantalla: cámara en vivo (CameraX) → captura → POST a un
servidor Flask `/detectar` → dibuja las cajas de detección sobre la foto.

## Configuración rápida

1. Abre la carpeta en **Android Studio** (File → Open). Deja que sincronice Gradle.
2. **IP del servidor**: se edita desde el campo de texto en la app. El valor por
   defecto está en `MainActivity.kt`:
   ```kotlin
   private const val DEFAULT_SERVER_IP = "192.168.1.100"
   private const val SERVER_PORT = 5000
   ```
   El teléfono y la laptop deben estar en la **misma red WiFi**. Averigua la IP de
   tu laptop con `ip addr` (Linux) o ` ifconfig` y ponla en el campo.
3. Conecta un teléfono físico (la cámara no va bien en emulador) con depuración
   USB activada y pulsa **Run ▶**.

> El servidor Flask debe escuchar en `0.0.0.0:5000` (no solo `127.0.0.1`) para que
> el teléfono lo alcance. Ejemplo: `app.run(host="0.0.0.0", port=5000)`.

## Detalles técnicos

- **minSdk 24** (Android 7.0), targetSdk/compileSdk 34.
- HTTP en texto plano (`http://`) habilitado vía `usesCleartextTraffic="true"`.
- Timeout de **8 s** (call/connect/read) con mensaje visible en pantalla.
- Las cajas se dibujan **directamente sobre el bitmap capturado** a resolución
  nativa; el `ImageView` (fitCenter) escala imagen + cajas juntas, sin
  matemática de escala manual.

## Nota sobre la versión de Java / Gradle

El proyecto usa **AGP 8.5.2 + Gradle 8.7**, que requieren **JDK 17 o 21**.
Android Studio trae su propio JDK embebido, así que compila sin tocar nada.
Si compilas por línea de comandos (`./gradlew assembleDebug`) con un JDK más
nuevo (p. ej. Java 25), apunta `JAVA_HOME` al JDK 17 de Android Studio:

```bash
export JAVA_HOME=/opt/android-studio/jbr   # ajusta la ruta
./gradlew assembleDebug
```
