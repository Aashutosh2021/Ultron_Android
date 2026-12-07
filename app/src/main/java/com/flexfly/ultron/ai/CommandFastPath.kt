package com.flexfly.ultron.ai

/**
 * OpenDroid-style deterministic fast path (merge from yashab-cyber/opendroid,
 * Apache-2.0 — pattern from core/agent/AgentLoop.processQueryLocked,
 * AliasResolver.resolve and its CompoundIntentGuard).
 *
 * Purpose: common single-action voice commands execute the instant the user's
 * transcript shows them — WITHOUT waiting for Gemini's reply roundtrip
 * (~0.5-2.5s saved per simple command). The result is always an EXISTING
 * ToolHandler tag, so the normal tool result → speech confirmation flow is
 * untouched.
 *
 * Safety rails (mirrors OpenDroid):
 * - Size anchor: only 2-6 word phrases fire. Longer = compound sentence → model.
 * - Connector guard: aur/and/phir/ya/then... anywhere → reject.
 * - Ambiguity guard: conflicting directions (on AND band together) → reject.
 * - Argument-heavy categories (SMS/WhatsApp/maps/SOS/screens) are NOT here —
 *   they need real parsing and stay on the model path.
 */
object CommandFastPath {

    private val CONNECTOR_TOKENS = setOf(
        "aur", "and", "or", "ya", "phir", "fir", "then", "also", "plus",
        "sath", "saath", "with", "after", "baad", "matlab"
    )

    private val ON_TOKENS = setOf("on", "chalu", "jalao", "jala", "lagao", "start", "open")
    private val OFF_TOKENS = setOf("off", "band", "bujha", "bujhao")

    private val UP_TOKENS = setOf("badha", "badhao", "badta", "up", "tez", "tezz", "zada", "zyada", "increase")
    private val DOWN_TOKENS = setOf("kam", "kum", "down", "dhima", "neeche", "decrease")
    private val MAX_TOKENS = setOf("max", "full", "poora", "pura", "100", "maximum")
    private val MIN_TOKENS = setOf("min", "minimum", "zero")

    private enum class Level { UP, DOWN, MAX, MIN, MUTE }

    /** Whole-utterance match → ToolHandler tag, or null when it must go to the model. */
    fun match(utterance: String): String? {
        val t = normalize(utterance)
        if (t.isEmpty()) return null
        val words = t.split(" ")
        // 1 word = too ambiguous; >6 words = almost surely a compound sentence.
        if (words.size !in 2..6) return null
        if (words.any { it in CONNECTOR_TOKENS }) return null

        return matchModeToggle(t)
            ?: matchTorch(t)
            ?: matchNetwork(t)
            ?: matchVolumeBrightness(t)
            ?: matchMedia(t)
            ?: matchCamera(t)
            ?: matchCalls(t)
            ?: matchInfoReads(t)
            ?: matchHome(t)
    }

    // ---------- rules ----------

    private fun matchModeToggle(t: String): String? {
        val isCommand = endsWithAction(t)
        if (t.contains("vibrate")) return if (isCommand) "vibrate_mode" else null
        if (t.contains("silent")) return if (isCommand) "silent_mode" else null
        if (t.contains("normal") && t.contains("mode")) return if (isCommand) "normal_mode" else null
        return null
    }

    private fun matchTorch(t: String): String? {
        val device = t.contains("torch") || t.contains("flashlight") || t.contains("flash light")
        if (!device) return null
        val dir = direction(t) ?: return null
        return if (dir) "flashlight_on" else "flashlight_off"
    }

    private fun matchNetwork(t: String): String? {
        // Order matters: "flight mode"/"airplane" also contains generic words.
        if (t.contains("airplane") || t.contains("aeroplane") || t.contains("flight mode") ||
            t.contains("plane mode")) {
            return when (directionStrict(t)) {
                true -> "airplane_on"; false -> "airplane_off"; null -> "airplane_toggle"
            }
        }
        if (t.contains("hotspot")) {
            return when (directionStrict(t)) {
                true -> "hotspot_on"; false -> "hotspot_off"; null -> "hotspot_toggle"
            }
        }
        if (t.contains("wifi") || t.contains("wi fi") || t.contains("wai fai")) {
            return when (directionStrict(t)) {
                true -> "wifi_on"; false -> "wifi_off"; null -> "wifi_toggle"
            }
        }
        if (t.contains("bluetooth") || t.contains("bluetooch") || t.contains("blue tooth") || tokenIs(t, "bt")) {
            return when (directionStrict(t)) {
                true -> "bluetooth_on"; false -> "bluetooth_off"; null -> "bluetooth_toggle"
            }
        }
        if (t.contains("data") || t.contains("internet") || tokenIs(t, "net")) {
            return when (directionStrict(t)) {
                true -> "data_on"; false -> "data_off"; null -> null
            }
        }
        return null
    }

    private fun matchVolumeBrightness(t: String): String? {
        val vol = t.contains("volume") || t.contains("awaaz") || t.contains("awaz") || t.contains("sound")
        val bright = t.contains("brightness") || t.contains("roshni") || t.contains("roshan") ||
            t.contains("display")
        if (vol == bright) return null // neither present, or both — ambiguous domain
        val dir = resolveLevel(t) ?: return null
        return if (vol) dir.toVolume() else dir.toBrightness()
    }

    private fun matchMedia(t: String): String? {
        val music = t.contains("music") || t.contains("gaana") || t.contains("gana") ||
            t.contains("song") || t.contains("spotify") || t.contains("audio")
        if (!music) return null
        return when {
            t.contains("next") || t.contains("agla") || t.contains("agli") -> "spotify_next"
            t.contains("previous") || t.contains("pichla") || t.contains("pichli") -> "spotify_previous"
            t.contains("pause") || t.contains("rok") || t.contains("stop") ||
                OFF_TOKENS.any(t::contains) -> "spotify_pause"
            ON_TOKENS.any(t::contains) || t.contains("play") || t.contains("bajao") -> "spotify_play"
            else -> "spotify_toggle"
        }
    }

    private fun matchCamera(t: String): String? {
        if (t.contains("camera") || t.contains("camara")) {
            if (t.contains("flip") || t.contains("switch")) return "flip_camera"
            if (t.contains("kholo") || t.contains("open") || t.contains("on")) return "open_camera"
        }
        if (t.contains("selfie") && (t.contains("click") || t.contains("khicho") ||
                t.contains("kheench") || t.contains("bhejni"))) {
            return "selfie"
        }
        if (t.contains("photo") && (t.contains("click") || t.contains("khicho") || t.contains("kheench"))) {
            return "take_photo"
        }
        return null
    }

    private fun matchCalls(t: String): String? {
        val isCallish = t.contains("call") || t.contains("phone")
        if (!isCallish) return null
        if (t.contains("mat utha") || t.contains("cut") || t.contains("kat") ||
            t.contains("reject") || t.contains("decline") || t.contains("hang") || t.contains("kaat")) {
            return "call_reject"
        }
        if (t.contains("utha") || t.contains("uthao") || t.contains("answer") ||
            t.contains("accept") || t.contains("receive") || t.contains("pickup")) {
            return "call_accept"
        }
        return null
    }

    private fun matchInfoReads(t: String): String? {
        if (t.contains("time") || t.contains("samay") || t.contains("kitne baje") || t.contains("kitna baj")) {
            return "get_time"
        }
        if (t.contains("date") || t.contains("tareekh")) return "get_date"
        if (tokenIs(t, "din") || (t.contains("kaun") && t.contains("day")) || (t.contains("aaj") && t.contains("day"))) {
            return "get_day"
        }
        if (t.contains("battery") || t.contains("batter") || t.contains("charge") || t.contains("bettry")) {
            return "get_battery"
        }
        if (t.contains("mausam") || t.contains("weather")) return "get_weather"
        if (t.contains("location") || t.contains("kahan hun") || t.contains("kahan hu")) return "get_location"
        return null
    }

    private fun matchHome(t: String): String? =
        if (t == "go home" || t.contains("home screen")) "go_home" else null

    // ---------- helpers ----------

    /**
     * Direction with a tolerant toggle fallback: no direction words but a bare
     * device mention ("wifi toggle jaisa") maps to the ToolHandler's toggle tag.
     */
    private fun directionStrict(t: String): Boolean? {
        val on = ON_TOKENS.any(t::contains)
        val off = OFF_TOKENS.any(t::contains)
        return if (on != off) on else null
    }

    /** Strict: needs exactly one of on/off, rejects both (ambiguity → model). */
    private fun direction(t: String): Boolean? = directionStrict(t)

    private fun Level.toVolume(): String = when (this) {
        Level.UP -> "volume_up"
        Level.DOWN -> "volume_down"
        Level.MAX -> "volume_max"
        Level.MIN, Level.MUTE -> "volume_mute"
    }

    private fun Level.toBrightness(): String = when (this) {
        Level.UP -> "brightness_up"
        Level.DOWN -> "brightness_down"
        Level.MAX -> "brightness_max"
        Level.MIN, Level.MUTE -> "brightness_min"
    }

    /** Exactly one level keyword must win; zero or conflicting levels → model. */
    private fun resolveLevel(t: String): Level? {
        val up = UP_TOKENS.any(t::contains)
        val down = DOWN_TOKENS.any(t::contains)
        val max = MAX_TOKENS.any(t::contains)
        val min = MIN_TOKENS.any(t::contains)
        val mute = t.contains("mute") || t.contains("rok") || OFF_TOKENS.any(t::contains)
        val hits = listOf(up, down, max, min, mute).count { it }
        if (hits != 1) return null
        return when {
            up -> Level.UP
            down -> Level.DOWN
            max -> Level.MAX
            min -> Level.MIN
            mute -> Level.MUTE
            else -> null
        }
    }

    /** Command-y tail ("karo", "do", "de", "on"...) makes mode words actionable. */
    private fun endsWithAction(t: String): Boolean {
        val tail = t.split(" ").takeLast(2)
        return tail.any {
            it == "karo" || it == "kar" || it == "do" || it == "de" || it == "on" ||
                it == "karda" || it == "pe" || it == "par"
        }
    }

    private fun tokenIs(t: String, w: String) = t.split(" ").any { it == w }

    /** lowercase, punctuation → spaces, collapse whitespace. */
    private fun normalize(s: String): String =
        s.lowercase()
            .map { if (it.isLetterOrDigit()) it else ' ' }
            .joinToString("")
            .split(' ')
            .filter { it.isNotBlank() }
            .joinToString(" ")
            .trim()
}
