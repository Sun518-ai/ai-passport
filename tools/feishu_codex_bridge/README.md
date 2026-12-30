# 工牌与飞书群任务桥接

[首次使用、手机导入、升级和权限说明](../../packages/ai-passport-cli/README.md)与安装包内的说明相同。这里的命令入口和模块链接直接使用 `packages/ai-passport-cli` 的实现。

在仓库根目录即可验证和配置，无需全局安装。

```bash
python3 -B -m unittest discover -s tools/feishu_codex_bridge -v
tools/feishu_codex_bridge/ai-passport self-test
tools/feishu_codex_bridge/ai-passport init
# 编辑 ~/.ai-passport/config.properties，核对机器人 Webhook 和目标群 ID
tools/feishu_codex_bridge/ai-passport doctor
tools/feishu_codex_bridge/ai-passport run --check-ready
tools/feishu_codex_bridge/ai-passport pair
```

交付给其他用户时，使用 `android-companion` 的 `assembleShare` 产物和 `packages/ai-passport-cli` 的 `npm pack` 归档。请勿分享个人 debug APK、配置文件、录音或运行日志。
