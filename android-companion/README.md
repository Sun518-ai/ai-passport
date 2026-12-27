# AI Passport Recorder — Android Companion

Minimalist Kotlin + Jetpack Compose companion receiver app for the ESP32-C3 FoloToy AI Passport voice recorder.

It connects over BLE (Nordic UART dual-channel), decodes 208-byte IMA-ADPCM audio frames in real time (16 kHz / 16-bit mono PCM), and saves `.wav` files directly to Android's public **`Recordings/AIPassport/`** folder so recordings immediately appear in the built-in **Files** app.

## BLE Dual-Channel Protocol

| Role | UUID | Format |
| --- | --- | --- |
| Service | `6e400001-b5a3-f393-e0a9-e50e24dcca9e` | Nordic UART extended |
| Control RX (Phone → Device) | `6e400002-b5a3-f393-e0a9-e50e24dcca9e` | `\n`-delimited UTF-8 JSON (`rec/ack`, `time/sync`) |
| Control TX (Device → Phone) | `6e400003-b5a3-f393-e0a9-e50e24dcca9e` | `\n`-delimited UTF-8 JSON (`rec/start`, `rec/pause`, `rec/resume`, `rec/mark`, `rec/stop`, `device/status`) |
| Audio Stream TX (Device → Phone) | `6e400004-b5a3-f393-e0a9-e50e24dcca9e` | Raw 208-byte binary frame (8-byte LE header + 200-byte IMA-ADPCM = 400 samples / 25 ms) |

## Requirements

- Android Studio Hedgehog (2023.1.1) or newer with JDK 17
- Android SDK 34 (`compileSdk = 34`, `targetSdk = 34`, `minSdk = 26`)
- Android 8.0+ phone with BLE support

## Open & Build in Android Studio

1. Open the `android-companion/` directory in Android Studio (`File -> Open...`).
2. Wait for Gradle sync to complete (uses AGP 8.5.2, Gradle 8.7, Kotlin 1.9.25).
3. Connect an Android device with USB debugging enabled and click **Run (`app`)**.

## Build & Test from CLI

If you have Gradle and Android SDK installed in your shell:

```bash
cd android-companion

# Run JVM unit tests (IMA-ADPCM decoder, WAV writer, protocol framing)
gradle testDebugUnitTest

# Build debug APK
gradle assembleDebug

# Install onto a connected Android device
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Runtime Permissions & Background Reliability

1. On first launch, tap **Grant Permissions** to allow:
   - **Nearby devices** (`BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT` on Android 12+; Location on Android 8–11)
   - **Notifications** (`POST_NOTIFICATIONS` on Android 13+) for the `connectedDevice` foreground service notification
   - **Music and audio** (`READ_MEDIA_AUDIO` on Android 13+) to list saved files in `Recordings/AIPassport/`
2. Tap **Battery Unrestricted** and set **AI Passport Recorder** to *Unrestricted* so Android does not suspend the BLE foreground service while the screen is off.
3. Tap **Scan & Connect** and confirm the 6-digit BLE passkey pairing prompt on your phone.
4. Recorded `.wav` files are saved to **`Recordings/AIPassport/YYYYMMDD_HHMMSS.wav`** and can be played inline, shared, or opened directly in Android's **Files** app.
