# AI Passport 0.2.0 任务桥接验证记录

本次基于 `feat/ai-passport-clean` 分支 `4859e02` 的工作区。操作说明见[手机配对与群配置](../../packages/ai-passport-cli/README.md)。

## 验证结果

| 入口 | 结果 | 覆盖范围 |
| --- | --- | --- |
| `python3 -B -m unittest discover -s tools/feishu_codex_bridge` | PASS 52/52 | 系统和 Homebrew Python 各跑一次。模拟飞书、Codex 进程、登录失败、签名、防重、回执、工作流权限与 CLI 生命周期 |
| `python3 -B -m unittest discover -s tools/ble_recorder_receiver` | PASS 15/15 | 接收程序原有协议回归 |
| Android `testDebugUnitTest testShareUnitTest assembleShare` | PASS 45/45 + 45/45 | 两个构建变体，包含 AP1 消息和无应用凭据派发。体验 APK v2 签名通过，独立包名，非 debuggable，使用测试签名 |
| Kotlin → Python → Kotlin | PASS 3/3 | 临时 JVM 运行实际 Kotlin 请求生成与回执验证，Python 验签并生成回执。多行中文、Emoji、换行归一化、工作流失败、4096/16384 字节边界、错误 ID 和正文篡改 |
| 进程间防重复 | PASS | 8 个本地进程竞争同一 ID，只有 1 个领取成功。领取后不自动重跑 |
| 发行包安装 | PASS | 用临时用户目录离线 npm 安装，验证 `self-test`、`init`、`doctor` 和 `pair`。导出私有三行配置，权限 0600 |
| 安装包与本机 Codex | PASS | 模拟飞书输入和回传，用随机测试密钥、空临时目录、固定文本、真实只读 Codex 执行，返回匹配 ID、约定文本和 DEVICE 摘要。重复投递无第二条回执 |
| 真实飞书群 | 只读 PASS | `run --check-ready` 通过。Mac 升级并重载已有 LaunchAgent 后，确认跳过历史消息，未发送真实任务和回执 |
| 固件主机测试和全新构建 | PASS 19/19 | ESP-IDF 5.5.3，ESP32-C3，应用 1,346,000 B，分区剩余 190,000 B，静态 DRAM 212,390 B。Kconfig 首次配置重试成功，有 CMake ExternalProject 策略提示，未见项目源码编译告警 |

## 安装包核验

分享包只包含 APK、CLI tarball、使用说明和 SHA256SUMS。解包扫描未命中本机已知的 9 个私密配置值。安装的 CLI 文件与归档 18 个文件逐一比对一致。每位用户应独立生成配对文件。

| 文件 | SHA-256 |
| --- | --- |
| AI-Passport-0.2.0.zip | `02f196969751c1d51376b870b810839f365021d1f0013f6bf86330680a7bfe41` |
| app-share.apk | `5a9f139c92c3a2ec075d9557b1833f5ad147f53bead98f103c2fe376779f07b0` |
| byted-ai-passport-0.2.0.tgz | `6de232e2d1f93c29d53619b696e5d91c49cc1d0ced4a389340417a8a95883c31` |

## 真机边界

本次桥接阶段 ADB 可用设备数为 0，未发现 USB 工牌串口。工牌使用此前已写入的默认静音固件，启动记录的 ELF 前缀为 `f78c4aa63`，状态含 `voice=0`。新增派发链路沿用现有录音与 `workflow/trigger`，本次全新构建仅验证编译，未再次烧录。

**NOT RUN**　新版手机安装和蓝牙配对、工牌按键与录音实发、飞书 Webhook 写入及权限验证、真实群和单聊回执、语音文件下载播放、会议室预约、真机静音听测和完整硬件验收。省电实验和电池判断见[独立记录](2026-12-30-recorder-power.md)。

## 16:17 工牌重新接入后的复测

USB 已识别 ESP32-C3。打开串口时观察到一次 USB_UART_CHIP_RESET，此后采样约 132 秒，未再次重启或刷写。启动 ELF 前缀匹配本地静音固件。约 5.6 秒时 ES8311 挂起、I2S 停止，32.6 秒时协议栈开始慢广播。第 63 秒和第 123 秒均为息屏、静音，空闲堆均为 44,980 B。三次状态采样均为 `secure=0 gen=0 status_tx=0`，未观察到手机连接。Mac 没有蓝牙扫描授权，未独立验证空中广播。

USB 供电下电压由 4.118 V 升至 4.142 V，CW2017 的 SOC 仍为无效值 `0xFE`。无法据此推算电芯健康度或离线续航。飞书群只读检查通过，ADB 前后两次均未发现安卓手机，手机安装和端到端实发仍为 NOT RUN。
