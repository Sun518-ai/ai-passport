package com.folotoy.passportrecorder.feishu

import com.folotoy.passportrecorder.BuildConfig

internal object FeishuDefaults {
    val bundled = FeishuConfig(
        appId = BuildConfig.FEISHU_APP_ID.trim(),
        appSecret = BuildConfig.FEISHU_APP_SECRET.trim(),
        groupWebhook = BuildConfig.FEISHU_GROUP_WEBHOOK.trim(),
        useLarkDomain = BuildConfig.FEISHU_GROUP_WEBHOOK.startsWith("https://open.larksuite.com/"),
        flashGroupChatId = BuildConfig.FEISHU_FLASH_GROUP_CHAT_ID.trim(),
        pairingKey = BuildConfig.BRIDGE_PAIRING_KEY,
        paipaiP2pChatId = BuildConfig.FEISHU_PAIPAI_P2P_CHAT_ID.trim()
    )

    // Pre-AP1 versions saved empty inputs to mean "use the built-in value".
    // Once the AP1 form has been saved, even an empty field is intentional.
    fun resolve(saved: FeishuConfig, savedBridge: Boolean, defaults: FeishuConfig = bundled): FeishuConfig {
        if (savedBridge || saved.useLarkDomain != defaults.useLarkDomain) return saved
        val sameApp = saved.appId.isBlank() || saved.appId == defaults.appId
        val sameGroup = saved.groupWebhook.isBlank() || saved.groupWebhook == defaults.groupWebhook
        if (!sameApp || !sameGroup) return saved
        return saved.copy(
            appId = saved.appId.ifBlank { defaults.appId },
            appSecret = saved.appSecret.ifBlank { defaults.appSecret },
            groupWebhook = saved.groupWebhook.ifBlank { defaults.groupWebhook },
            flashGroupChatId = defaults.flashGroupChatId,
            pairingKey = defaults.pairingKey,
            paipaiP2pChatId = defaults.paipaiP2pChatId
        )
    }

    fun restore(current: FeishuConfig, defaults: FeishuConfig = bundled): FeishuConfig {
        val sameApp = current.useLarkDomain == defaults.useLarkDomain && current.appId == defaults.appId
        return defaults.copy(
            autoUploadEnabled = current.autoUploadEnabled,
            folderToken = if (sameApp) current.folderToken else "",
            manualAccessToken = if (sameApp) current.manualAccessToken else ""
        )
    }
}
