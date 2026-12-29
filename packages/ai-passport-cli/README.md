# @byted/ai-passport

Local CLI, Feishu ↔ Codex background bridge daemon, declarative workflow engine, and built-in **AI Passport Studio** hardware simulator for FoloToy AI Passport.

## Install

```bash
npm install -g @byted/ai-passport --registry=https://bnpm.byted.org
```

## Quick Start

```bash
# 1. Initialize user config (~/.ai-passport/config.properties)
ai-passport init

# 2. Start background bridge daemon + built-in Studio web console
ai-passport start

# 3. Open the built-in Studio hardware simulator & keymap workbench
ai-passport studio
```

## Commands

| Command | Description |
| --- | --- |
| `ai-passport init` | Create `~/.ai-passport/config.properties` template |
| `ai-passport start` | Start Bridge daemon + built-in Studio console (`http://127.0.0.1:8765`) |
| `ai-passport stop [--all]` | Stop Bridge daemon (pass `--all` to also stop Studio) |
| `ai-passport restart` | Restart Bridge daemon |
| `ai-passport status` | Show Bridge + Studio status, PIDs, and recent logs |
| `ai-passport logs [-f]` | View or follow `/tmp/ai-passport-bridge.log` |
| `ai-passport studio` | Ensure Studio is running and open `http://127.0.0.1:8765` |
| `ai-passport run [args]` | Run `bridge.py` in foreground |
| `ai-passport uninstall` | Stop and remove LaunchAgents |
