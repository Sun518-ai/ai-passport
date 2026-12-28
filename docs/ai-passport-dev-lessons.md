# AI 工卡（AI Passport）开发踩坑与工程经验总结

本文档复盘基于 **ESP32-C3（FoloToy AI Passport） + Android 伴侣 App + Mac Bridge / Codex + 飞书生态** 打造 AI 电子工卡过程中遇到的典型技术坑、根因定位方法与可复用的工程实践。

---

## 一、硬件与 ESP32-C3 资源边界

### 1. 先核对硬件 BOM，再设计交互玩法
- **踩坑**：最初设想“摇一摇敲木鱼”、“敲木鱼震动反馈”、“刷门禁自动触发彩蛋”。
- **核实结果**：查阅板级引脚定义（`components/bsp/include/bsp_pins.h`）与官方硬件规格后确认：
  - **无 IMU 体感芯片**（不支持晃动检测）；
  - **无震动马达**（只能靠扬声器音效 + 屏幕动画反馈）；
  - **NFC 为无源 NTAG213 标签**（独立于主控芯片，MCU 无法感知刷门禁事件）。
- **解法**：
  - 电子木鱼改为 `UP` 键单击 + 合成敲击音效 + 屏幕波纹/`+1` 动画；
  - 进出工区彩蛋改为 **手机端监听目标 Wi-Fi 连接事件**，通过 BLE 下发 `cheer/trigger` 触发设备亮屏、切换壁纸并播报语音。

### 2. 无 PSRAM + 紧凑 Flash 分区的内存纪律
- **约束**：ESP32-C3 无外部 PSRAM，应用分区剩余空间约 5%（~80 KB），且同时运行 NimBLE、LVGL、I2S 全双工与多条 FreeRTOS 任务。
- **经验**：
  - **音频与 BLE 缓冲区全部静态分配**（`s_audio_ring`、`s_spk_ring`、`s_capture_pcm`），零动态 `malloc/free`，避免堆碎片导致长稳运行崩溃。
  - **息屏省电闭环**：电子工卡常态无需常亮，加入 15 秒无操作自动关闭背光（`bsp_display_backlight(0)`）并跳过 LVGL 渲染；按键、录音、配对、推送卡片或语音播报时即时唤醒。

---

## 二、音频链路与 BLE 语音播报（最典型排查案例）

### 1. ES8311 全双工配置铁律
- 单声道麦克风录音必须设置 `.no_dac_ref = true`，否则 ES8311 进入 ADCL+DACR 参考模式，单声道读出的 PCM 恒为 0。
- `esp_codec_dev_open()` 之后**禁止手动覆写 ES8311 时钟分频寄存器（REG01~06）**，否则 ADC/DAC 时序错乱导致全频杂音。

### 2. 为什么本地「爸爸加油」很清晰，BLE 语音播报却有滋滋/噼啪杂音？
**排查方法（控制变量法）**：两条链路共用同一个 `recorder_adpcm_decode_frame()`、同一个 PCM 缓冲、同一个 `bsp_audio_write()` 和 ES8311 扬声器，因此首先 100% 排除硬件与解码器故障，聚焦在“数据来源与时序差异”上。

对比波形与实测日志后定位到 **3 个叠加根因**：

| 维度 | 本地彩蛋语音（清晰） | BLE 下行 TTS 语音（最初有杂音） | 根因与修复 |
| --- | --- | --- | --- |
| **播放速率 vs 供给速率** | Flash 同步阻塞读取，0 丢帧 | 手机按 `20ms/帧`（50 帧/秒）灌包，ESP32-C3 按 `25ms/帧`（40 帧/秒）播放 | 32 帧环形缓冲在 **2.4 秒后必塞满**，后续每 5 帧硬丢 1 帧产生波形阶跃爆音。<br>**修复**：前 10 帧按 `12ms` 预填缓冲，之后按 `SystemClock.elapsedRealtime()` **绝对时钟 25.0ms/帧**精准节拍，超长语音也 0 溢出、0 欠载。 |
| **PCM 响度与信噪比** | `peak = 24860 (0.76)`<br>`rms = 4745` | 固定 `gain = 0.65` 将神经 TTS 压到 `peak = 12038 (0.37)`、`rms = 2188` | 4-bit IMA-ADPCM 在半幅信号下量化底噪占比翻倍（SNR 掉 ~6 dB），放大了功放与射频底噪。<br>**修复**：改为动态 **Peak Normalize 到 `0.76`**，信噪比直接对齐本地参考音频。 |
| **收尾与任务抢占** | 播放期间无 BLE 流量 | 播放期间 BLE 持续收包 + 音频任务与 LVGL 同优先级（4） | **修复**：播放结束补写 2 帧静音冲刷 I2S DMA 消爆音；将音频播放任务优先级提到 `6`（高于 LVGL 刷屏）。 |

> **核心经验**：BLE 流式音频绝不能用“略快于实时的固定 `delay`”来防欠载——在有限环形缓冲下，**发得比播得快必然溢出丢帧**；正确姿势是 **预缓冲 + 单调绝对时钟精确对频 + 卡顿重锚定**。

---

## 三、Android / 鸿蒙卓易通（DroiTong）伴侣 App 踩坑

### 1. 熄屏/后台等待 AI 回复时 DNS 解析失败（`UnknownHostException`）
- **现象**：工牌触发语音闪念后锁屏等待 Codex 执行，约 20~60 秒后伴侣 App 报无法解析飞书域名。
- **根因**：鸿蒙卓易通 / Android 省电策略会在熄屏后冻结后台进程的网络栈与 DNS。
- **解法**：在语音上传 ASR + 轮询等待结果期间，申请有界 **`PARTIAL_WAKE_LOCK`**（上限 210 秒，结束或异常时 `finally` 立即释放），保证后台长链路稳定不掉线。

### 2. 跨设备时钟偏移导致轮询漏消息
- **现象**：最初用手机本地 `System.currentTimeMillis()` 过滤飞书消息创建时间，因手机与服务端时钟存在秒级偏差，偶发漏掉刚发出的回复。
- **解法**：发送前先记录群/私聊最新一条消息的 `message_id` 作为基线，发送后只拉取该 `message_id` 之后的新消息，完全免疫时钟偏移。

### 3. 飞书移动端 OAuth 回调踩坑
- **踩坑**：
  - 飞书开放平台回调地址仅允许 `http://` / `https://`，不识别自定义 Scheme（如 `passportrecorder://`）；
  - App 内嵌 WebView 拉起 `lark://client/verify` 时会报 `ERR_UNKNOWN_URL_SCHEME`；
  - 启用“无密钥认证”的新应用与传统 App ID / App Secret 应用在 OAuth Token 换取参数上存在差异。
- **解法**：在手机端启动本地 loopback HTTP 回调服务（`http://127.0.0.1:<port>/callback`），并通过系统浏览器（Custom Tabs / External Browser）拉起授权，拦截 `lark://` Intent 交给飞书客户端完成确认。

---

## 四、飞书开放平台权限与免审闭环设计

### 1. 绕过敏感审核权限的“零审批”消息闭环
- **踩坑**：手机 App 用自建应用 `tenant_access_token` 读取群聊天记录时报错 `code: 230027`——因为 `im:message.group_msg` 属于**需审核的敏感权限**，个人开发很难通过审批。
- **巧解**：
  - 群消息投递走**群自定义 Webhook**（无需权限审批）；
  - Mac 端 Bridge 使用已登录个人身份的 `lark-cli` 拉取群内新消息并触发 Codex；
  - 执行完成后，Mac 端把结果发回群聊的同时，**镜像发送到机器人私聊（P2P）**并附上 `.adpcm` 音频文件；
  - 手机端读取机器人私聊仅需 **`im:message.p2p_msg:readonly`**，下载附件仅需 **`im/v1/files`**，两者均为**免审权限**，实现零审批全自动闭环。

### 2. 语音合成（TTS）选型与内网代理坑
- 飞书开放平台仅提供语音识别（ASR），**无原生 TTS 接口**；最终采用 Mac 端 `edge-tts`（`zh-CN-XiaoxiaoNeural`，网络异常自动降级为 macOS 本地 `Tingting`）+ `afconvert` 转 16 kHz 单声道 PCM + IMA-ADPCM 编码。
- 在企业内网代理环境下，`lark-cli`、`npm`（访问内网 registry）与 Python `urllib` 走默认 HTTP 代理时容易超时或隧道卡死；执行相关命令时显式设置 `LARK_CLI_NO_PROXY=1` 或直连（清空 `HTTP_PROXY/HTTPS_PROXY`）即可恢复秒级响应。

---

## 五、Mac 桥接守护进程与确定性工作流

### 1. 常驻进程化（告别交互式终端超时）
- **踩坑**：早期直接在终端会话后台跑 `python3 bridge.py`，超过 10 分钟被会话超时发送 `SIGTERM` 杀掉，导致工牌请求一直超时。
- **解法**：封装全局命令 `ai-passport`（`start / stop / restart / status / logs`），托管到 macOS `LaunchAgent`（`KeepAlive=true`, `RunAtLoad=true`），开机自启、崩溃自动拉起。
- **细节坑**：`launchctl bootout` 后立刻 `bootstrap` 会触发竞态报错 `Bootstrap failed: 5`，`restart` 逻辑必须轮询确认旧服务完全退出后再加载。

### 2. 从“AI 探索”到“确定性零模型工作流”
- **经验**：像“立刻预定当前楼层空闲会议室”这类高频、规则明确的操作，**先用 AI 跑通 API 与参数细节，再固化为纯脚本工作流**（`book_room.py`），绑定到设备 `UP` 键双击：
  - 端到端耗时从 ~20 秒（LLM 推理）降到 **~1.5 秒**；
  - 零 Token 消耗、零幻觉，执行结果与语音播报完全可控。

---

## 六、个人化定制与开源隐私隔离实践

将日常自用项目同步到公共 GitHub 仓库时，建立三层防泄漏防线：
1. **配置隔离**：所有个人凭证、Webhook、Chat ID、Wi-Fi SSID、NFC 链接、默认办公楼层全部收口到 `.gitignore` 的 `android-companion/local.properties`，仓库仅追踪脱敏模板 `local.properties.example`（占位符用 `<YOUR_...>` 格式，避免触发密钥扫描器误报）。
2. **个人资源隔离**：工卡照片、彩蛋壁纸等 RGB565 C 数组放入 `.gitignore` 的 `main/local_assets/`，通过 `main/CMakeLists.txt` 检测存在时自动覆盖，仓库内仅保留通用 1×1 占位图保证开源用户开箱即编译。
3. **干净分支交付**：从上游干净基线切出单一 squash 分支推送公开仓库，避免把早期调试提交里曾出现过的密钥或个人信息带入公开 Git 历史；提交前固定做全仓库关键词 grep 审计。
