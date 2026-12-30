package com.folotoy.passportrecorder.ble

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

enum class KeymapSlot(
    val wireId: String,
    val keyTitle: String,
    val gestureTitle: String
) {
    UP_CLICK("up_click", "上键 UP", "单击"),
    UP_DOUBLE("up_double", "上键 UP", "双击"),
    UP_LONG("up_long", "上键 UP", "长按"),
    DOWN_CLICK("down_click", "下键 DOWN", "单击"),
    DOWN_DOUBLE("down_double", "下键 DOWN", "双击"),
    DOWN_LONG("down_long", "下键 DOWN", "长按"),
    OK_CLICK("ok_click", "确认键 OK", "单击"),
    OK_DOUBLE("ok_double", "确认键 OK", "双击"),
    OK_LONG("ok_long", "确认键 OK", "长按");

    val displayName: String get() = "$keyTitle · $gestureTitle"
}

data class KeymapBinding(
    val kind: String,
    val param: String,
    val label: String,
    val displayTitle: String
)

object KeymapPresets {
    val MUYU = KeymapBinding("local", "muyu", "MUYU", "电子木鱼 +1（离线）")
    val BOOK_ROOM = KeymapBinding("workflow", "book_room", "BOOKING ROOM", "预订空闲会议室（需在电脑端额外授权）")
    val TODAY_AGENDA = KeymapBinding("workflow", "today_agenda", "AGENDA", "查看今日飞书日程（零模型）")
    val MY_TASKS = KeymapBinding("workflow", "my_tasks", "MY TASKS", "查看未完成待办（零模型）")
    val DAILY_BRIEF = KeymapBinding("workflow", "daily_brief", "DAILY BRIEF", "AI 每日简报（Codex）")
    val VOICE_MEETING = KeymapBinding("voice", "meeting", "MEETING REC", "会议录音 → 飞书妙记")
    val VOICE_TASK = KeymapBinding("voice", "task", "VOICE TASK", "语音闪念 → Codex 问答")
    val TOGGLE_INFO = KeymapBinding("local", "toggle_info", "INFO", "切换工卡 / 状态页（离线）")
    val HOME = KeymapBinding("local", "home", "HOME", "返回工卡首页（离线）")
    val UNPAIR = KeymapBinding("local", "unpair", "UNPAIR", "蓝牙解绑确认（离线）")
    val NONE = KeymapBinding("none", "", "", "禁用（无操作）")

    val ALL: List<KeymapBinding> = listOf(
        BOOK_ROOM,
        TODAY_AGENDA,
        MY_TASKS,
        DAILY_BRIEF,
        VOICE_TASK,
        VOICE_MEETING,
        MUYU,
        TOGGLE_INFO,
        HOME,
        UNPAIR,
        NONE
    )

    val DEFAULTS: Map<KeymapSlot, KeymapBinding> = linkedMapOf(
        KeymapSlot.UP_CLICK to MUYU,
        KeymapSlot.UP_DOUBLE to BOOK_ROOM,
        KeymapSlot.UP_LONG to UNPAIR,
        KeymapSlot.DOWN_CLICK to TOGGLE_INFO,
        KeymapSlot.DOWN_DOUBLE to TODAY_AGENDA,
        KeymapSlot.DOWN_LONG to VOICE_TASK,
        KeymapSlot.OK_CLICK to HOME,
        KeymapSlot.OK_DOUBLE to MY_TASKS,
        KeymapSlot.OK_LONG to VOICE_MEETING
    )

    fun resolveDisplayTitle(kind: String, param: String): String {
        ALL.firstOrNull { it.kind == kind && it.param == param }?.let { return it.displayTitle }
        return when (kind) {
            "workflow" -> "自定义工作流：$param"
            "voice" -> "语音路由：$param"
            "local" -> "本地动作：$param"
            else -> "禁用（无操作）"
        }
    }
}

class KeymapStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val _bindings = MutableStateFlow(loadAll())
    val bindings: StateFlow<Map<KeymapSlot, KeymapBinding>> = _bindings.asStateFlow()

    fun current(): Map<KeymapSlot, KeymapBinding> = _bindings.value

    fun updateSlot(slot: KeymapSlot, binding: KeymapBinding) {
        val next = LinkedHashMap(_bindings.value)
        next[slot] = binding
        saveAll(next)
        _bindings.value = next
    }

    fun resetDefaults(): Map<KeymapSlot, KeymapBinding> {
        val defaults = LinkedHashMap(KeymapPresets.DEFAULTS)
        saveAll(defaults)
        _bindings.value = defaults
        return defaults
    }

    private fun loadAll(): Map<KeymapSlot, KeymapBinding> {
        val raw = prefs.getString(KEY_JSON, null) ?: return LinkedHashMap(KeymapPresets.DEFAULTS)
        val result = LinkedHashMap(KeymapPresets.DEFAULTS)
        runCatching {
            val root = JSONObject(raw)
            for (slot in KeymapSlot.values()) {
                val obj = root.optJSONObject(slot.wireId) ?: continue
                val kind = obj.optString("kind", "").trim()
                val param = obj.optString("param", "").trim()
                val label = obj.optString("label", "").trim()
                if (kind in setOf("none", "local", "voice", "workflow")) {
                    result[slot] = KeymapBinding(
                        kind = kind,
                        param = param,
                        label = label,
                        displayTitle = KeymapPresets.resolveDisplayTitle(kind, param)
                    )
                }
            }
        }
        return result
    }

    private fun saveAll(map: Map<KeymapSlot, KeymapBinding>) {
        val root = JSONObject()
        for ((slot, binding) in map) {
            root.put(
                slot.wireId,
                JSONObject().apply {
                    put("kind", binding.kind)
                    put("param", binding.param)
                    put("label", binding.label)
                }
            )
        }
        prefs.edit().putString(KEY_JSON, root.toString()).apply()
    }

    companion object {
        private const val PREFS_NAME = "ai_passport_keymap"
        private const val KEY_JSON = "slots_v1"
    }
}
