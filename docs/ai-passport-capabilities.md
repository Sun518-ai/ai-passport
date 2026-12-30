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
        GRP["可配置飞书群<br/>Webhook"]
        P2P["「派派」单聊<br/>回传文本 + 语音文件"]
        CAL["飞书日历 & 会议室"]
        MINUTES["飞书妙记"]
    end

    subgraph Mac["Mac 常驻守护进程 (ai-passport)"]
        BR["bridge.py<br/>LaunchAgent 保活"]
        WF["固化工作流<br/>book_room.py (零模型)"]
        CDX["本机 Codex CLI<br/>默认只读沙箱"]
        TTS["edge-tts 晓晓音色<br/>→ 208B ADPCM"]
    end

    MIC -- "6e400004 Audio TX" --> BLE
    BTN -- "6e400003 Control TX" --> BLE
    BLE -- "6e400002 Control RX" --> LCD
    BLE -- "6e400005 Audio RX" --> SPK

    BLE --> MIN --> MINUTES
    BLE --> ASR --> GRP --> BR
    BLE -- "按键工作流" --> GRP
    BR -- "签名工作流" --> WF --> CAL
    BR -- "签名文字或语音任务" --> CDX
    BR -- "签名回执" --> GRP
    GRP -- "应用读取匹配回执" --> BLE
    WF -- "启用播报后" --> TTS --> P2P
    CDX -- "启用播报后" --> TTS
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
| **UP（上键）** | **双击** | 触发 book_room（需 Mac 显式授权，可改绑） | — | — |
| **UP（上键）** | **长按** | 打开 / 取消**蓝牙解绑确认**（单击 OK 确认解绑） | — | — |

> 按键会立即亮屏并执行对应操作。正常亮度为 60%，无操作 10 秒降至 25%，15 秒关闭背光、面板显示和 LVGL 屏幕刷新。录音中保留 12% 亮度显示录音状态，暂停后可以息屏。配对码、解绑确认、动画、推送卡片以及手机语音播报期间保持正常亮度。解绑确认 15 秒后自动取消。

---

## 三、核心能力详解

### 语音播报开关

Android 伴侣的 **设置 → 语音播报** 默认关闭，手机会保存选择。每次工卡开机或重新连接后先保持静音，等手机通过加密连接同步设置。使用旧版伴侣时，新固件也默认静音。

关闭时，Codex 回复、工作流结果和木鱼周报只显示卡片，「爸爸加油」只显示图片。关闭会丢弃排队中的播报，重新开启后不会补播。录音、语音输入和手动敲木鱼不受影响。新版手机静音时不请求语音附件，Mac 跳过语音合成和上传，手机也不下载和传输已有语音。

### 1. 电子工卡与 NFC 名片
- **高清字节电子工卡待机页**采用 240×320 RGB565。右上角显示蓝牙状态和 CW2017 读数。电量百分比不可用时显示电压，电压也不可用时显示 `BAT --`。充电或启动扬声器时电压会变化，不能直接按比例换算剩余电量。
- **NFC 一碰展示**：内置 NTAG213 无源标签，已写入个人 People 主页链接；手机 App 顶部支持随时重写自定义 NFC URL。

### 2. 会议实时录音笔 & 飞书妙记闭环
- **零 Flash 空间焦虑**：ESP32-C3 边录边以 16kHz / 16-bit / 单声道 **IMA-ADPCM（8 KB/s）** 实时通过蓝牙推送给手机，手机端流式解码写入标准 `.wav` 文件，导出至系统 `Recordings/AIPassport/` 目录。
- **飞书妙记全自动上传**：内置 WebView 完成飞书 OAuth 授权后，录音一停止即自动上传至飞书云盘并生成**飞书妙记**；支持 App 内回放、重试与一键打开妙记链接。

### 3. 工牌、手机与本机 Codex

[按步骤配置手机和 Mac](../packages/ai-passport-cli/README.md)。手机可以直接发送文字，或将工牌长按 DOWN 的录音交给飞书识别。手机签名后通过自定义机器人 Webhook 发到指定群。Mac 以飞书用户身份读取新任务，校验签名、时间和任务 ID 后，以只读沙箱调用本机 Codex，再向群内发送签名回执。群成员可看到任务和结果。

只导入三行配置即可用文字或按键派发，工牌的 SENT 表示已派发。语音识别和在工牌回显需要在手机配置飞书应用凭据及权限。手机仅接受签名和任务 ID 都匹配的回执，默认读群，也可读单聊副本。开启语音播报并完成文件权限配置后，可将语音传给工牌播放。

### 4. 工牌工作流

默认允许 today_agenda、my_tasks 和 daily_brief。原有双击 UP 会触发 book_room，需先在 Mac 的 bridge.workflows 中授权并配置楼宇与楼层。该工作流会调用飞书日历创建 30 分钟的真实会议室预约。未授权时桥接返回错误，不会执行预约。也可以在手机改绑按键。

远程工作流通过 AP1 单独签名和校验，仅允许白名单内的内置处理器和 Codex 工作流。普通文字不会作为工作流命令解析，Shell 工作流仅供本地 Studio 使用。

### 5. 电子木鱼 & 周一 10:00 防焦虑彩蛋
- **工牌端**：单击 `UP` 键触发木鱼敲击动画（木鱼下压回弹 + 金色涟漪 + 功德 `+1` 飘字 + ES8311「笃」音效），按自然日累计并写入 NVS 断电不丢；离线敲击会在重连蓝牙后自动补同步给手机。
- **手机端 & 周一彩蛋**：App 首页展示今日木鱼次数与近 7 天柱状走势图；每周一早上 **10:00**（`AlarmManager` + 前台服务双保险）自动推送上周木鱼走势与最高日期的暖心防焦虑彩蛋，同时推送至工牌屏幕展示。

### 6. 目标 Wi-Fi 家庭加油彩蛋
- 手机伴侣 App 后台监听 Wi-Fi 状态，连上配置的目标 Wi-Fi（`wifi.cheerSsid`）或手动点击测试按钮时向工牌发送 `cheer/trigger`：
  - 工牌自动亮屏切换为**宝宝秋千全屏壁纸**；
  - 仅在开启语音播报时播放内置的 **「爸爸加油！」**。
  - 5 秒后自动恢复正常电子工卡界面。

---

## 四、BLE 双向安全协议速览

- **服务 UUID**：`6e400001-b5a3-f393-e0a9-e50e24dcca9e`（Nordic UART 扩展协议）
- **安全边界**：强制 **LE Secure Connections + 6 位屏幕 Passkey 配对 + 绑定加密**，所有特征读写与通知均要求当前加密会话。

| 特征 UUID | 方向 | 用途 |
| :--- | :--- | :--- |
| `6e400002-...` | Phone → Device | 控制下行（`voice/set`、`time/sync`、`rec/ack`、`cheer/trigger`、`muyu/weekly`、`note/ack`） |
| `6e400003-...` | Device → Phone | 控制上行（`rec/start`、`rec/pause`、`rec/resume`、`rec/mark`、`rec/stop`、`device/status`、`muyu/tap`、`workflow/trigger`） |
| `6e400004-...` | Device → Phone | 上行录音音频流（208B IMA-ADPCM 帧，25ms / 帧，40 pkt/s） |
| `6e400005-...` | Phone → Device | 下行扬声器播报音频流（208B IMA-ADPCM 帧，32 帧预缓冲抗抖动） |

手机发送以换行结束的 `{"cmd":"voice/set","enabled":false}`。工卡通过 `device/status` 的布尔字段 `voice_enabled` 确认当前设置。遇到无法确认静音的旧固件，新版伴侣会跳过「爸爸加油」以避免出声，旧固件的卡片和周报仍可能有提示音。

---

## 五、Mac 全局守护命令速查（`ai-passport`）

完整流程见[配置和升级指南](../packages/ai-passport-cli/README.md)。App 和 Mac 需要同时升级到支持 AP1 的版本。

```bash
ai-passport init                   # 生成配置或补齐配对密钥
ai-passport self-test              # 离线模拟
ai-passport doctor                 # 检查配置和命令
ai-passport run --check-ready      # 只读检查群访问
ai-passport pair                   # 本地导出手机配对文件
ai-passport start --no-studio      # 启动后台桥接
ai-passport status
ai-passport logs -f
ai-passport restart                # 重新加载已有服务
ai-passport stop
```
