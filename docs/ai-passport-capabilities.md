# AI Passport 智能工卡能力全景手册

> **硬件平台**：FoloToy AI Passport（ESP32-C3 rev v1.1 · 8MB Flash · 无 PSRAM · 240×320 ST7789P3 彩屏 · ES8311 全双工音频 · CW2017 电量计 · NTAG213 无源 NFC）  
> **系统闭环**：ESP32-C3 工卡固件 ↔ Android 极简伴侣 App ↔ 飞书生态（妙记 / 群机器人 / 派派单聊 / 日历） ↔ Mac `ai-passport` 后台守护进程（Codex + 本地固化工作流）

---

## 一、整体架构

```mermaid
flowchart LR
    subgraph Device["ESP32-C3 AI 工卡"]
        BTN["三键交互<br/>UP / OK / DOWN"]
        MIC["ES8311 麦克风<br/>16kHz IMA-ADPCM"]
        SPK["ES8311 扬声器<br/>32帧预缓冲播报"]
        LCD["240×320 彩屏<br/>工卡/弹窗/15s息屏"]
        NFC["NTAG213 NFC<br/>个人主页名片"]
    end

    subgraph Phone["Android 伴侣 App"]
        BLE["BLE 前台服务<br/>LE Secure Connections"]
        ASR["飞书 ASR 语音转文字"]
        MIN["飞书云盘 + 妙记上传"]
        WIFI["Wi-Fi 监听 (目标 SSID)"]
        MUYU["木鱼每日统计 &<br/>周一 10:00 定时彩蛋"]
    end

    subgraph Cloud["飞书云端"]
        GRP["「工牌闪念」群<br/>Webhook"]
        P2P["「派派」单聊<br/>回传文本 + 语音文件"]
        CAL["飞书日历 & 会议室"]
        MINUTES["飞书妙记"]
    end

    subgraph Mac["Mac 常驻守护进程 (ai-passport)"]
        BR["bridge.py<br/>LaunchAgent 保活"]
        WF["固化工作流<br/>book_room.py (零模型)"]
        CDX["本机 Codex CLI<br/>bypass 免沙箱"]
        TTS["edge-tts 晓晓音色<br/>→ 208B ADPCM"]
    end

    MIC -- "6e400004 Audio TX" --> BLE
    BTN -- "6e400003 Control TX" --> BLE
    BLE -- "6e400002 Control RX" --> LCD
    BLE -- "6e400005 Audio RX" --> SPK

    BLE --> MIN --> MINUTES
    BLE --> ASR --> GRP --> BR
    BR -- "⚡ WORKFLOW" --> WF --> CAL
    BR -- "🎙️ 工牌闪念" --> CDX
    WF --> TTS --> P2P
    CDX --> TTS --> P2P
    P2P -- "文本摘要 + 语音流" --> BLE
    WIFI -- "cheer/trigger" --> BLE
    MUYU -- "muyu/weekly" --> BLE
```

---

## 二、物理按键交互总表

| 按键 | 手势 | 待机状态（工卡首页） | 会议录音 / 暂停中 | 语音闪念中 |
| :--- | :--- | :--- | :--- | :--- |
| **OK（中键）** | **长按** | 开始**会议录音**（自动转存 WAV + 上传飞书妙记） | — | — |
| **OK（中键）** | **单击** | 唤醒屏幕 / 返回电子工卡首页 | **停止录音**并返回工卡首页 | **停止并发送**并返回工卡首页 |
| **DOWN（下键）** | **长按** | 开始**语音闪念 / 口袋 Codex 对讲** | — | — |
| **DOWN（下键）** | **单击** | 切换「电子工卡」与「录音参数面板」 | 录音打点（`Bookmark`） | **停止并发送**并返回工卡首页 |
| **UP（上键）** | **单击** | 敲**电子木鱼**（动画 + 音效 + 按天累计） | 暂停 / 继续录音 | — |
| **UP（上键）** | **双击** | **一键预定指定楼层当前空闲会议室**（固化工作流，不走模型） | — | — |
| **UP（上键）** | **长按** | 打开 / 取消**蓝牙解绑确认**（单击 OK 确认解绑） | — | — |

> **自动息屏省电**：开机或无操作 **15 秒**后自动关闭背光并暂停 LVGL 刷新；按任意键立即亮屏并直接执行对应操作；录音、蓝牙配对、木鱼动画、彩蛋推送、Codex 回复卡片以及扬声器播报期间自动保持亮屏，结束后恢复息屏。

---

## 三、核心能力详解

### 1. 电子工卡与 NFC 名片
- **高清字节电子工卡待机页**：240×320 RGB565 全屏展示，右上角半透明状态胶囊实时显示蓝牙连接状态灯与 CW2017 电池电量。
- **NFC 一碰展示**：内置 NTAG213 无源标签，已写入个人 People 主页链接；手机 App 顶部支持随时重写自定义 NFC URL。

### 2. 会议实时录音笔 & 飞书妙记闭环
- **零 Flash 空间焦虑**：ESP32-C3 边录边以 16kHz / 16-bit / 单声道 **IMA-ADPCM（8 KB/s）** 实时通过蓝牙推送给手机，手机端流式解码写入标准 `.wav` 文件，导出至系统 `Recordings/AIPassport/` 目录。
- **飞书妙记全自动上传**：内置 WebView 完成飞书 OAuth 授权后，录音一停止即自动上传至飞书云盘并生成**飞书妙记**；支持 App 内回放、重试与一键打开妙记链接。

### 3. 口袋 AI 语音对讲机（飞书 → 本机 Codex → 晓晓语音回传）
- **自然语音下发指令**：长按 `DOWN` 键说出任意需求（查年假、查/建/改日程、查本地代码库、录需求等），手机端走飞书 ASR 转文字后通过 Webhook 发送至「工牌闪念」群。
- **本机 Codex 免沙箱执行**：Mac 后台常驻的 `ai-passport` 守护进程秒级捕获新消息，调用本机 `codex exec --dangerously-bypass-approvals-and-sandbox` 执行（直接复用本机已登录的 `lark-cli`、代码仓与内网工具）。
- **工牌小屏卡片 + 晓晓中文语音播报**：执行结果同步发往「工牌闪念」群与「派派」单聊；Mac 端用微软神经网络音色 **`edge-tts`（`zh-CN-XiaoxiaoNeural` 晓晓，离线兜底 macOS `Tingting`）** 合成 16kHz IMA-ADPCM 语音（`-3.7 dB` 防削波），手机拉取后通过蓝牙 **`6e400005`（Audio RX）** 推流到工牌，**工牌屏幕弹出 `CODEX` 摘要卡片并用板载扬声器把完整中文答案念出来**。
- **息屏保活**：手机在等待 Codex 回复期间自动持有有界 `PARTIAL_WAKE_LOCK`（最多 210 秒），避免息屏断网。

### 4. 一键固化工作流（零大模型、秒级重放）
- **双击 UP 键一键抢会议室**：完全跳过大模型，直接触发 Mac 端确定性脚本 [`book_room.py`](../tools/feishu_codex_bridge/book_room.py)：
  1. 自动计算当前时刻起 **30 分钟**时间段；
  2. 调用 `lark-cli calendar +room-find` 查询配置的目标楼宇与楼层（`workflow.building` / `workflow.floor`）当前空闲会议室；
  3. 优先选择本楼层最紧凑的小会议室（4~8 人优先）；
  4. 调用 `lark-cli calendar +create` 直接预定日程（标题「临时讨论」）；
  5. 3 秒内将预定结果弹出到工牌屏幕（`ROOM BOOKED`）并语音播报具体会议室号与时间。
- **可扩展架构**：后续任意高频操作（如一键查当日日程、一键发日报、一键开关脚本）均可按 `⚡ WORKFLOW:<name>` 协议直接挂接到 [`bridge.py`](../tools/feishu_codex_bridge/bridge.py) 实现零延迟重放。

### 5. 电子木鱼 & 周一 10:00 防焦虑彩蛋
- **工牌端**：单击 `UP` 键触发木鱼敲击动画（木鱼下压回弹 + 金色涟漪 + 功德 `+1` 飘字 + ES8311「笃」音效），按自然日累计并写入 NVS 断电不丢；离线敲击会在重连蓝牙后自动补同步给手机。
- **手机端 & 周一彩蛋**：App 首页展示今日木鱼次数与近 7 天柱状走势图；每周一早上 **10:00**（`AlarmManager` + 前台服务双保险）自动推送上周木鱼走势与最高日期的暖心防焦虑彩蛋，同时推送至工牌屏幕展示。

### 6. 目标 Wi-Fi 家庭加油彩蛋
- 手机伴侣 App 后台监听 Wi-Fi 状态，连上配置的目标 Wi-Fi（`wifi.cheerSsid`）或手动点击测试按钮时向工牌发送 `cheer/trigger`：
  - 工牌自动亮屏切换为**宝宝秋千全屏壁纸**；
  - 板载扬声器播报语音 **「爸爸加油！」**；
  - 5 秒后自动恢复正常电子工卡界面。

---

## 四、BLE 双向安全协议速览

- **服务 UUID**：`6e400001-b5a3-f393-e0a9-e50e24dcca9e`（Nordic UART 扩展协议）
- **安全边界**：强制 **LE Secure Connections + 6 位屏幕 Passkey 配对 + 绑定加密**，所有特征读写与通知均要求当前加密会话。

| 特征 UUID | 方向 | 用途 |
| :--- | :--- | :--- |
| `6e400002-...` | Phone → Device | 控制下行（`time/sync`、`rec/ack`、`cheer/trigger`、`muyu/weekly`、`note/ack`） |
| `6e400003-...` | Device → Phone | 控制上行（`rec/start`、`rec/pause`、`rec/resume`、`rec/mark`、`rec/stop`、`device/status`、`muyu/tap`、`workflow/trigger`） |
| `6e400004-...` | Device → Phone | 上行录音音频流（208B IMA-ADPCM 帧，25ms / 帧，40 pkt/s） |
| `6e400005-...` | Phone → Device | 下行扬声器播报音频流（208B IMA-ADPCM 帧，32 帧预缓冲抗抖动） |

---

## 五、Mac 全局守护命令速查（`ai-passport`）

已全局安装至 `/opt/homebrew/bin/ai-passport`，托管为 macOS `LaunchAgent`（`com.folotoy.ai-passport-bridge`），开机自启、断线自恢复、不受终端超时限制：

```bash
ai-passport start       # 安装/启动后台常驻服务
ai-passport status      # 查看运行状态、PID 与最近日志
ai-passport logs -f     # 实时查看日志 (/tmp/ai-passport-bridge.log)
ai-passport restart     # 重启服务
ai-passport stop        # 停止服务
ai-passport run         # 前台调试运行
ai-passport uninstall   # 停止并移除开机自启
```

一键会议室工作流独立命令行调用：
```bash
python3 tools/feishu_codex_bridge/book_room.py --dry-run  # 演练查询 F18 空闲会议室
python3 tools/feishu_codex_bridge/book_room.py            # 真实预定当前时间 30 分钟
```
