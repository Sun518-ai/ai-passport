# AI Passport Recorder — Android Companion

Minimalist Kotlin + Jetpack Compose companion receiver app for the ESP32-C3 FoloToy AI Passport voice recorder.

It connects over BLE (Nordic UART dual-channel), decodes 208-byte IMA-ADPCM audio frames in real time (16 kHz / 16-bit mono PCM), and saves `.wav` files directly to Android's public **`Recordings/AIPassport/`** folder so recordings immediately appear in the built-in **Files** app.

## 工牌任务与飞书

1. 在电脑端配置飞书群机器人和本地桥接程序。只复制 `feishu.groupWebhook`、`feishu.flashGroupChatId` 和 `bridge.pairingKey` 三行 `key=value` 到手机，妥善保管 Webhook 和配对密钥。
2. 打开 **设置 → 工牌任务与飞书 → 粘贴三行配置**，粘贴后点 **填入**。也可以逐项填写。Webhook 决定派发到哪个群，请核对群 ID。留空单独回复的会话 ID，默认从目标群读取。若电脑配置了私聊回复，在这里填入对应的 `oc_` 会话 ID。
3. 点击 **保存配置**，然后在 **玩法 → 工作流与语音闪念** 输入文字，点 **发送给 Codex**。也可以用工牌按键派发工作流。两种方式都可直接在飞书查看结果，无需填写 App ID 或 App Secret。保存和填入都不会发送消息。默认双击 UP 预订会议室需要在电脑端额外授权。
4. 若要在工牌接收回复或使用语音闪念，填写飞书应用的 App ID 和 App Secret，确认应用能读取对应会话并具备语音识别权限，再保存。妙记 OAuth 授权独立于这条任务链路。

手机和电脑使用 AP1 签名消息，每次任务都有独立 ID。配置应用凭据后，手机等待约 205 秒，只接受签名有效且 ID 匹配的回复。签名用于核对来源，群成员仍能看到正文。语音播报默认关闭。凭据经 Android Keystore 加密保存在应用私有目录，换机或重新安装后需重新配置。

Webhook 域名决定应用服务区域。`open.feishu.cn` 和 `open.larkoffice.com` 使用飞书国内 API，`open.larksuite.com` 使用 Lark 国际版。切换区域会清除表单中的旧凭据，保存后原授权失效。

## BLE Dual-Channel Protocol

| Role | UUID | Format |
| --- | --- | --- |
| Service | `6e400001-b5a3-f393-e0a9-e50e24dcca9e` | Nordic UART extended |
| Control RX (Phone → Device) | `6e400002-b5a3-f393-e0a9-e50e24dcca9e` | `\n`-delimited UTF-8 JSON (`rec/ack`, `time/sync`, `voice/set`) |
| Control TX (Device → Phone) | `6e400003-b5a3-f393-e0a9-e50e24dcca9e` | `\n`-delimited UTF-8 JSON (`rec/start`, `rec/pause`, `rec/resume`, `rec/mark`, `rec/stop`, `device/status`) |
| Audio Stream TX (Device → Phone) | `6e400004-b5a3-f393-e0a9-e50e24dcca9e` | Raw 208-byte binary frame (8-byte LE header + 200-byte IMA-ADPCM = 400 samples / 25 ms) |
| Audio Stream RX (Phone → Device) | `6e400005-b5a3-f393-e0a9-e50e24dcca9e` | 208-byte IMA-ADPCM result audio when voice playback is enabled |

## Voice playback

**设置 → 语音播报** is off by default. The phone saves this setting and sends it again on each connection. Turning it off stops sending result audio and skips future audio downloads. Workflow and Codex text cards, the “爸爸加油” image, recording, and the manual wooden fish still work with current firmware.

The phone sends `{"cmd":"voice/set","enabled":false}` or the corresponding `true` value, followed by a newline. The board confirms the setting with a boolean `voice_enabled` in `device/status`. If older firmware cannot confirm mute, the app skips the “爸爸加油” trigger because it would play audio. Older firmware may still sound a short tone for text cards and weekly reports.

## Requirements

- Android Studio Hedgehog (2023.1.1) or newer with JDK 17
- Android SDK 34 (`compileSdk = 34`, `targetSdk = 34`, `minSdk = 26`)
- Android 8.0+ phone with BLE support

## Open & Build in Android Studio

1. Open the `android-companion/` directory in Android Studio (`File -> Open...`).
2. Wait for Gradle sync to complete (uses AGP 8.5.2, Gradle 8.7, Kotlin 1.9.25).
3. Connect an Android device with USB debugging enabled and click **Run (`app`)**.

## Build & Test from CLI

With JDK 17 and Android SDK 34 installed, use the wrapper:

```bash
cd android-companion

./gradlew testShareUnitTest assembleShare
```

The share build at `app/build/outputs/apk/share/app-share.apk` uses a separate application ID, `com.folotoy.passportrecorder.share`. It is non-debuggable and uses the local Android debug key for private testing. Use your own release signing key for public distribution. Share and release builds leave all personal defaults empty. The debug build still reads existing `local.properties` defaults and **must not be shared**.

## 个人版免填配置

确认 Mac 桥接配置和 Android 本地配置均属于自己，在 `android-companion` 目录执行以下命令。

```bash
./gradlew --no-build-cache -PpassportPersonalBuild=true testPersonalUnitTest assemblePersonal
```

只有显式开启上述选项才创建 personal 构建。它沿用原调试版的包名和本机签名，可覆盖安装签名一致的旧调试版。请保留原应用数据。已安装独立的 share 版时，避免同时运行两个版本连接工卡。

个人版从 Mac 桥接配置读取飞书 App ID、App Secret、Webhook、群 ID、单聊回复会话和配对密钥。配置文件默认位于 `~/.ai-passport/config.properties`，也可通过 `AI_PASSPORT_HOME` 或 `AI_PASSPORT_CONFIG` 选择。名片 URL 和 Wi-Fi 名称来自 Android 的 `local.properties`。新安装直接使用默认值。旧版已保存的值优先，其他应用、群或区域不会自动混入本机配对密钥。可以在「设置 → 工牌任务与飞书 → 填入个人版默认配置」查看并保存内置设置。妙记 OAuth 授权和系统权限仍由手机管理。

**个人版 APK 内含可提取的密钥。** 仅在受信任设备上安装，勿上传公共仓库或转发给其他人。更换密钥后需要重新构建或在手机上手动更新。对外分发使用 share 或自行签名的 release。

## Runtime Permissions & Background Reliability

1. Tap **Grant Permissions** and allow **Nearby devices** on Android 12+ or **Location** on Android 8–11. **设置 → 权限与后台保活 → 申请可选权限** handles notification access, reading older recordings, and Wi-Fi identification separately. These optional grants do not block BLE scanning.
2. Tap **Battery Unrestricted** and set **AI Passport Recorder** to *Unrestricted* so Android does not suspend the BLE foreground service while the screen is off.
3. Tap **Scan & Connect** and confirm the 6-digit BLE passkey pairing prompt on your phone.
4. Recorded `.wav` files are saved to **`Recordings/AIPassport/YYYYMMDD_HHMMSS.wav`** and can be played inline, shared, or opened directly in Android's **Files** app.
