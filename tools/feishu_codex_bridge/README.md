# Feishu → Local Codex Bridge (Scenario A)

Bridges your **AI Passport `DOWN` button → 「工牌闪念」 Feishu group webhook** directly to
your Mac's local `codex exec`, and replies back in the same Feishu chat — with **zero public
server**, **zero Android APK changes**, and **zero web anti-bot hacks**.

## Global CLI & Background Daemon (macOS LaunchAgent)

Installed globally as `ai-passport` (symlinked at `/opt/homebrew/bin/ai-passport`):

```bash
ai-passport start      # Install LaunchAgent & start daemon (survives terminal close / reboot)
ai-passport status     # Check PID, state, and recent logs
ai-passport logs -f    # Tail live logs (/tmp/ai-passport-bridge.log)
ai-passport restart    # Restart daemon after config/code updates
ai-passport stop       # Stop daemon
ai-passport run        # Run in foreground for debugging
```

## Quick Start

### Mode 1: Watch 「工牌闪念」 Group Webhook (Default, Recommended)
Picks up every new `🎙️ 工牌闪念` message pushed from your AI Passport `DOWN` button (and any
`#codex <prompt>` message you send in the group), runs local `codex exec`, and pushes the
result right back through the **same Feishu Group Custom Bot Webhook** (auto-loaded from
`android-companion/local.properties`, zero `send_as_user` permission needed!):

```bash
python3 tools/feishu_codex_bridge/bridge.py --workdir .
```

Or reply via your `lark-cli` bot DM instead of the group webhook:
```bash
python3 tools/feishu_codex_bridge/bridge.py --reply-mode bot-dm --workdir .
```

### Mode 2: Bot WebSocket Long Connection (Direct P2P to `lark-cli` Bot)
Listens via `lark-cli event consume im.message.receive_v1 --as bot` for direct messages from
your configured Feishu account (`feishu.allowUserOpenId` in `android-companion/local.properties`):

```bash
python3 tools/feishu_codex_bridge/bridge.py --mode bot-ws --workdir .
```

## Useful Flags
- `--sandbox bypass|read-only|workspace-write` — defaults to `bypass` (`--dangerously-bypass-approvals-and-sandbox`) so Codex can run local authenticated CLI tools without sandbox restrictions.
- `--poll-interval 3` — polling interval in seconds for `group-poll` mode.
- `--no-ack` — skip the immediate `"🤖 [Codex] 已收到，本机 Codex 正在处理"` ack.
- `--once` — process a single matching message and exit.
- `--dry-run` — run Codex locally and print output without posting to Feishu.
- `--check-ready` — verify group access & seed existing messages, then exit.

## Unit Tests

```bash
python3 -m unittest discover -s tools/feishu_codex_bridge -v
```
