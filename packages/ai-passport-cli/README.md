# AI Passport · 工牌任务与本机 Codex

工牌按键或录音 → Android 伴侣 → 飞书群自定义机器人 Webhook → Mac 上的 `lark-cli` 读取新消息 → 本机 Codex 或已授权工作流 → 带原任务 ID 的签名回执。

**选择成员可信的专用群。** 任务和结果会在群里以明文出现，签名用于验证来源。不要发送密码、客户隐私或不宜在群里公开的代码。每位用户使用独立的 Mac 配置和配对密钥。Mac 不需要公网入口。

## 首次使用

1. 准备 macOS、Python 3.9+、Node.js 18+、已登录的 `codex` 和 `lark-cli`。Mac 登录的飞书用户必须在目标群内，并可读取群消息。Android 8.0+ 安装随包提供的 `app-share.apk`。这是独立包名、使用本地测试密钥签名的体验版。正式分发请自行签名 release。
2. 在目标群添加自定义机器人，取该群的 Webhook 和 `oc_` 开头的会话 ID。可用 `lark-cli im +chat-search --query "群名" --as user` 核对 ID。**Webhook 决定发送到哪个群，ID 决定读取哪个群**，两者须对应。手机和 Mac 都需要能访问 Webhook。机器人如启用关键词，可使用请求和回执共有的 `AP1`。暂不支持要求额外飞书签名密钥的 Webhook。
3. 在解压目录执行以下命令。已在源码仓库的开发者也可直接用 `tools/feishu_codex_bridge/ai-passport` 代替下文的 `ai-passport`。

```bash
npm install -g ./byted-ai-passport-0.2.0.tgz --offline --ignore-scripts
ai-passport self-test
ai-passport init
```

4. 编辑 `~/.ai-passport/config.properties`，填写 `feishu.flashGroupChatId` 和 `feishu.groupWebhook`。保留自动生成的 `bridge.pairingKey`。域名支持 `open.feishu.cn`、`open.larkoffice.com` 和 `open.larksuite.com` 的 HTTPS 自定义机器人地址。随后执行下列命令。

```bash
ai-passport doctor
ai-passport run --check-ready
ai-passport pair
```

5. 将本机 `~/.ai-passport/phone.properties` 的三行内容通过私密方式复制到手机 **设置 → 工牌任务与飞书 → 粘贴三行配置 → 填入 → 保存配置**。请勿发到群里、上传仓库或随安装包分发。导入后清理中转文件和剪贴板。重新配对时可通过 `ai-passport pair --output ~/新的配对文件.properties` 另存，命令会拒绝覆盖不同内容。
6. 在准备让 Codex 处理任务的可信项目目录中启动。首次建议选择空目录。Mac 需保持在线。已经运行旧版服务的用户请使用下面的升级步骤。

```bash
ai-passport start --no-studio --workdir "$PWD"
ai-passport status
ai-passport logs -f
```

7. 手机打开 **玩法 → 工作流与语音闪念**，输入简单问题并点 **发送给 Codex**。这一步会实际向目标群发消息。看到群内带相同 ID 的 `AP1 ok` 或 `AP1 error` 即表示收到了终态回执。仅显示 `SENT` 表示机器人已接收任务。

## 功能与权限

| 需求 | 所需配置 |
| --- | --- |
| 文字提问、工牌按键派发、在飞书群看结果 | 三行配对配置即可。手机要先通过蓝牙连接工牌才能接收按键。 |
| 工牌长按 DOWN 录音后派发 | 手机增加飞书应用 App ID、App Secret 和语音识别权限。单击 DOWN 或 OK 停止录音。 |
| 手机读取结果并回显到工牌 | 手机填写应用凭据，应用加入目标群并有读取该会话的权限。默认读群，手机会核验签名和本次 ID。 |
| 可选单聊回执副本 | Mac 增加 `feishu.appId`、`feishu.appSecret` 和该应用下的 `feishu.paipaiUserOpenId`，手机填对应单聊会话 ID。群内仍有文字回执。 |
| 可选结果语音 | 默认关闭。打开手机的语音播报开关，双方需配置同一飞书应用和所需文件权限。启用后 Mac 可使用 edge-tts 或系统语音合成。手机关闭后不下载或播放结果语音，工牌内置「爸爸加油」也静音。 |

手机的应用私密字段保存在 Android Keystore 保护的本地存储。应用凭据只适合个人受控设备。请勿把组织共用密钥嵌入 APK。若安装了两个伴侣版本，同时只运行其中一个连接工牌。

## 工作流和执行边界

- 默认 `bridge.workflows=today_agenda,my_tasks,daily_brief`。前两项由本机飞书 CLI 查询，第三项交给 Codex。留空会禁用所有远程工作流。可把工牌双击 UP 绑定到已授权工作流，工牌按键名称最多 31 个字符。
- 原有双击 UP 的 `book_room` 会真实创建日历事件，默认未授权。使用前在白名单追加 `book_room`，配置 `workflow.building`、`workflow.floor` 和可选的 `workflow.city`，然后重启桥接。预约逻辑使用 UTC+8。
- 本地定义放在 `~/.ai-passport/workflows.local.json`。远程仅运行已授权的 `builtin` 和 `codex` 类型。内置处理器也要在白名单。Shell 工作流仅供本地 Studio 使用。
- `feishu.allowUserOpenId` 默认空。填入当前飞书 CLI 身份体系下的特定用户 `ou_…` 后，该用户也可在同群手动发 `#codex 问题`。此通道独立于手机签名。配置了旧值的用户可清空它，以仅接受配对手机。另有 `run --mode bot-ws` 用于接收已授权用户的机器人私聊。
- 默认执行 `codex exec --sandbox read-only --ephemeral`，单次超时 180 秒。写权限需在前台显式指定 `run --sandbox workspace-write`。只读沙箱仍能读取文件，Codex 也会使用本机已有的模型和工具配置，请选择恰当的工作目录和账号。
- 手机用 HMAC-SHA256 验证 AP1 的种类、任务 ID、时间、语音开关和正文。Mac 拒绝过期 300 秒、超前 60 秒以上或未签名的手机任务。每次启动跳过已经读到的旧消息，执行前在本机 SQLite 记下任务 ID，保留 7 天。仅限同一数据库内防重。执行中断、回执丢失或超时时，先核实实际结果再决定是否发起新任务。
- `doctor` 仅检查本地配置和命令，`self-test` 离线模拟执行，`run --check-ready` 仅检查群读取。三者都不会发群消息。`run --dry-run` 只观察匹配，不执行、不占用任务 ID、不回复。不要同时运行多个桥接实例。

## 升级与故障排查

新版拒绝旧版未签名的机器人任务。升级 Android 和 Mac 后，执行 `init` 补齐配置，再执行 `doctor`、`pair` 并导入手机。新 CLI 不再自动合并 Android 的 `local.properties`。如果旧版已有后台服务，请在可信工作目录执行 `ai-passport restart --workdir "$PWD"` 应用新版本。仅执行 `start` 会保留已运行服务。切换目标群时同时更新 Webhook 和群 ID，重新导出并导入手机。密钥泄露时请更换 Webhook，清空配置中的配对密钥，重新执行 `init` 生成新密钥并重启服务。

| 现象 | 检查方法 |
| --- | --- |
| 群无任务消息 | 核对机器人 Webhook、安全关键词、服务区域和网络。保存配置不会自动发消息。 |
| 群有任务但无回执 | 检查 `status`、`logs`、`run --check-ready`。核对群 ID、两端时钟、签名密钥、版本、工作流白名单和 Codex 登录。 |
| 群有回执但工牌未显示 | 检查手机应用凭据、读消息权限、应用是否入群、回执会话 ID 和蓝牙连接。 |
| 想暂停或移除 | `ai-passport stop` 关闭桥接，`stop --all` 同时关闭 Studio，`uninstall` 移除 LaunchAgent，保留配置。 |

本地配置默认放在 `~/.ai-passport/`，日志为该目录的 `bridge.log`。可用 `AI_PASSPORT_HOME` 切换独立数据目录，或用 `--config FILE` 选择配置文件。前台调试可运行 `ai-passport run --help`。本地模拟器通过 `ai-passport studio` 打开，工作流试跑可能产生真实操作，语音预览默认关闭。
