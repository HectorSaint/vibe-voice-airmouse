package com.vibecoding.voice.model

data class MacTarget(
    val id: String,
    val name: String,
    val url: String
) {
    companion object {
        val DEFAULTS = listOf(
            MacTarget(
                id = "pro",
                name = "MacBook Pro",
                url = "https://your-mac-pro.example.ts.net:8444"
            ),
            MacTarget(
                id = "air",
                name = "MacBook Air",
                url = "https://your-mac-air.example.ts.net:8444"
            )
        )
    }
}

enum class TalkMode {
    HOLD,
    TAP
}

enum class CenterDeckMode {
    TOUCHPAD,
    AIR_MOUSE,
    VOICE_ORB
}

enum class MouseButtonAction(val wireCode: String) {
    LEFT_CLICK("click"),
    DOUBLE_CLICK("dblclick"),
    RIGHT_CLICK("rclick"),
    LEFT_DOWN("ldown"),
    LEFT_UP("lup")
}

enum class ConnectionState {
    UNPAIRED,
    CONNECTING,
    CONNECTED,
    AUTH_ERROR,
    FORBIDDEN_IP,
    OFFLINE
}

enum class KeyAction(val wireName: String, val label: String) {
    BACKSPACE("backspace", "⌫ 退格"),
    DELETE_WORD("delete_word", "⌥⌫ 删词"),
    DELETE_LINE("delete_line", "⌘⌫ 删行"),
    CLEAR_ALL("clear_all", "⌘A⌫ 全清"),
    UNDO("undo", "⌘Z 撤销"),
    REDO("redo", "⇧⌘Z 重做"),
    CTRL_W("ctrl_w", "⌃W 删词"),
    CTRL_U("ctrl_u", "⌃U 清行"),
    ENTER("enter", "⏎ 发送"),
    ESCAPE("escape", "✕ 取消");

    fun resolveForTerminalMode(terminalMode: Boolean): KeyAction {
        if (!terminalMode) return this
        return when (this) {
            DELETE_WORD -> CTRL_W
            DELETE_LINE -> CTRL_U
            else -> this
        }
    }
}

data class ServerStatus(
    val ok: Boolean,
    val version: String = "1.0.0",
    val capabilities: Set<String> = emptySet(),
    val deviceId: String = "",
    val deviceName: String = "",
    val recording: Boolean = false,
    val audioDevice: String = "",
    val accessibilityTrusted: Boolean = true,
    val udpPort: Int = 0,
    val tailscaleIp: String? = null,
    val targets: List<MacTarget> = emptyList(),
    val rttMs: Long = 0L
)

data class ParsedPairingInput(
    val token: String,
    val targetUrl: String? = null
) {
    companion object {
        private val TOKEN_REGEX = Regex("""token=([A-Za-z0-9_-]{32,128})""")
        private val RAW_TOKEN_REGEX = Regex("""^[A-Za-z0-9_-]{32,128}$""")
        private val ORIGIN_REGEX = Regex("""^(https?://[^/#?\s]+)""")

        fun parse(raw: String): ParsedPairingInput? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null

            val hashMatch = TOKEN_REGEX.find(trimmed)
            if (hashMatch != null) {
                val token = hashMatch.groupValues[1]
                val origin = ORIGIN_REGEX.find(trimmed)?.groupValues?.get(1)?.trimEnd('/')
                return ParsedPairingInput(token = token, targetUrl = origin)
            }

            if (RAW_TOKEN_REGEX.matches(trimmed)) {
                return ParsedPairingInput(token = trimmed, targetUrl = null)
            }
            return null
        }
    }
}
