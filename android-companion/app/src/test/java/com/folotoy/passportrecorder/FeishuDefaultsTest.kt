package com.folotoy.passportrecorder

import com.folotoy.passportrecorder.feishu.FeishuConfig
import com.folotoy.passportrecorder.feishu.FeishuDefaults
import com.folotoy.passportrecorder.feishu.PassportBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeishuDefaultsTest {
    private val defaults = FeishuConfig(
        appId = "app-demo", appSecret = "example-secret",
        groupWebhook = "https://open.feishu.cn/open-apis/bot/v2/hook/test-only",
        flashGroupChatId = "oc_group", paipaiP2pChatId = "oc_direct", pairingKey = "ab".repeat(32)
    )

    @Test
    fun freshAndLegacyInstallsStartPairedWithoutReplacingAccountPreferences() {
        val clean = FeishuDefaults.resolve(FeishuConfig(), false, defaults)
        assertEquals(defaults, clean)
        assertNull(PassportBridge.configError(clean))
        val old = FeishuConfig(appId = defaults.appId, appSecret = "custom", folderToken = "folder",
            autoUploadEnabled = false, manualAccessToken = "local")
        assertEquals(defaults.copy(appSecret = "custom", folderToken = "folder", autoUploadEnabled = false,
            manualAccessToken = "local"), FeishuDefaults.resolve(old, false, defaults))
    }

    @Test
    fun explicitChangesAndClearedFieldsRemainAuthoritative() {
        val saved = defaults.copy(paipaiP2pChatId = "", pairingKey = "00".repeat(32))
        assertEquals(saved, FeishuDefaults.resolve(saved, true, defaults))
        assertEquals(FeishuConfig(), FeishuDefaults.resolve(FeishuConfig(), true, defaults))
    }

    @Test
    fun neverAddAPairingKeyToAnotherGroupAccountOrRegion() {
        for (other in listOf(FeishuConfig(appId = "other"), FeishuConfig(groupWebhook = "other"),
            FeishuConfig(useLarkDomain = true))) {
            assertEquals(other, FeishuDefaults.resolve(other, false, defaults))
        }
    }

    @Test
    fun restoringOnlyKeepsTokensFromTheSameApp() {
        val current = defaults.copy(paipaiP2pChatId = "", folderToken = "folder",
            manualAccessToken = "manual", autoUploadEnabled = false)
        assertEquals(current.copy(paipaiP2pChatId = defaults.paipaiP2pChatId),
            FeishuDefaults.restore(current, defaults))
        assertEquals(defaults.copy(autoUploadEnabled = false),
            FeishuDefaults.restore(current.copy(appId = "other"), defaults))
    }

    @Test
    fun buildDefaultsAreScopedToTheRequestedVariant() {
        val bundled = FeishuDefaults.bundled
        if (BuildConfig.BUILD_TYPE == "personal") {
            assertNull(PassportBridge.configError(bundled))
            assertTrue(bundled.pairingKey.isNotBlank())
        } else {
            assertTrue(bundled.pairingKey.isBlank())
            if (BuildConfig.BUILD_TYPE != "debug") {
                assertEquals(FeishuConfig(), bundled)
                assertTrue(BuildConfig.WIFI_CHEER_SSID.isEmpty() && BuildConfig.BADGE_NFC_URL.isEmpty())
            }
        }
    }
}
