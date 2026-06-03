package com.example.rubycam

import android.content.SharedPreferences

/**
 * User-configurable voice command phrases (exact whole-phrase match after [normalizeUtterance]).
 * Stored in [SharedPreferences]; defaults match the original hardcoded Mandarin commands.
 */
data class VoiceCommandPhrases(
    val photoAliases: Set<String>,
    val startVideoAliases: Set<String>,
    val stopVideoAliases: Set<String>,
) {
    fun photoHint(): String = photoAliases.firstOrNull() ?: DEFAULT_PHOTO

    fun startHint(): String = startVideoAliases.firstOrNull() ?: "开始录像"

    fun stopHint(): String = stopVideoAliases.firstOrNull() ?: "停止录像"

    fun classify(norm: String): Command? =
        when {
            norm in photoAliases -> Command.PHOTO
            norm in startVideoAliases -> Command.START_VIDEO
            norm in stopVideoAliases -> Command.STOP_VIDEO
            else -> null
        }

    enum class Command {
        PHOTO,
        START_VIDEO,
        STOP_VIDEO,
    }

    companion object {
        const val PREF_PHOTO = "voice_cmd_photo"
        const val PREF_START = "voice_cmd_start"
        const val PREF_STOP = "voice_cmd_stop"

        const val DEFAULT_PHOTO = "拍照"
        const val DEFAULT_START = "开始录像,开始录象,开始录相"
        const val DEFAULT_STOP = "停止录像,停止录象,停止录相"

        private const val MAX_ALIAS_LEN = 32
        private const val MAX_ALIASES_PER_FIELD = 12

        fun defaults(): VoiceCommandPhrases = fromRaw(DEFAULT_PHOTO, DEFAULT_START, DEFAULT_STOP)

        fun load(prefs: SharedPreferences): VoiceCommandPhrases =
            fromRaw(
                prefs.getString(PREF_PHOTO, null),
                prefs.getString(PREF_START, null),
                prefs.getString(PREF_STOP, null),
            )

        fun save(prefs: SharedPreferences, phrases: VoiceCommandPhrases) {
            prefs.edit()
                .putString(PREF_PHOTO, joinAliases(phrases.photoAliases))
                .putString(PREF_START, joinAliases(phrases.startVideoAliases))
                .putString(PREF_STOP, joinAliases(phrases.stopVideoAliases))
                .apply()
        }

        /**
         * @return parsed phrases, or null if any field is invalid (empty after parse).
         */
        fun parseAndValidate(
            photoRaw: String,
            startRaw: String,
            stopRaw: String,
        ): VoiceCommandPhrases? {
            val photo = parseAliasField(photoRaw)
            val start = parseAliasField(startRaw)
            val stop = parseAliasField(stopRaw)
            if (photo.isEmpty() || start.isEmpty() || stop.isEmpty()) return null
            return VoiceCommandPhrases(photo, start, stop)
        }

        private fun fromRaw(
            photoRaw: String?,
            startRaw: String?,
            stopRaw: String?,
        ): VoiceCommandPhrases {
            val photo = parseAliasField(photoRaw?.takeIf { it.isNotBlank() } ?: DEFAULT_PHOTO)
            val start = parseAliasField(startRaw?.takeIf { it.isNotBlank() } ?: DEFAULT_START)
            val stop = parseAliasField(stopRaw?.takeIf { it.isNotBlank() } ?: DEFAULT_STOP)
            return VoiceCommandPhrases(
                photo.ifEmpty { setOf(normalizeUtterance(DEFAULT_PHOTO)) },
                start.ifEmpty { parseAliasField(DEFAULT_START) },
                stop.ifEmpty { parseAliasField(DEFAULT_STOP) },
            )
        }

        private fun parseAliasField(raw: String): Set<String> {
            val out = linkedSetOf<String>()
            for (part in raw.split(',', '，', '、')) {
                val norm = normalizeUtterance(part)
                if (norm.isBlank() || norm == "[unk]" || norm.contains("[unk]")) continue
                if (norm.length > MAX_ALIAS_LEN) continue
                out.add(norm)
                if (out.size >= MAX_ALIASES_PER_FIELD) break
            }
            return out
        }

        fun joinAliases(aliases: Set<String>): String = aliases.joinToString(",")

        /** Same normalization as [com.example.rubycam.VoskVoiceHelper] utterance matching. */
        fun normalizeUtterance(s: String): String =
            s.replace(" ", "")
                .replace("\u3000", "")
                .trim()
                .replace(Regex("^[。，、！？.!,?]+"), "")
                .replace(Regex("[。，、！？.!,?]+$"), "")
                .replace(Regex("[吧了啊呢]+$"), "")
    }
}
