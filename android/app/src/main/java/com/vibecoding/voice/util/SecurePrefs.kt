package com.vibecoding.voice.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import com.vibecoding.voice.model.CenterDeckMode
import com.vibecoding.voice.model.MacTarget
import com.vibecoding.voice.model.ParsedPairingInput
import com.vibecoding.voice.model.TalkMode
import com.vibecoding.voice.net.TailnetSmartDns
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class SecurePrefs(private val context: Context) {

    private val prefs = context.getSharedPreferences("vibe_voice_prefs", Context.MODE_PRIVATE)

    companion object {
        private const val KEYSTORE_ALIAS = "vibe_voice_token_aes_v1"
        private const val KEY_TOKEN_CIPHERTEXT = "token_ct"
        private const val KEY_TOKEN_IV = "token_iv"
        private const val KEY_TARGET_URL = "target_url"
        private const val KEY_TARGETS_JSON = "targets_json"
        private const val KEY_TALK_MODE = "talk_mode_v2"
        private const val KEY_DECK_MODE = "deck_mode_v1"
        private const val KEY_HOST_HINTS_JSON = "host_hints_json"
        private const val KEY_KEEP_AWAKE = "keep_awake"
        private const val KEY_VOLUME_PTT = "volume_ptt"
        private const val KEY_VOL_UP_WORD = "vol_up_word"
        private const val KEY_TERMINAL_MODE = "terminal_mode"
        const val PENDING_PAIR_FILENAME = "pending_pair.json"
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = ks.getEntry(KEYSTORE_ALIAS, null) as? KeyStore.SecretKeyEntry
        if (existing != null) return existing.secretKey

        val keyGen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGen.init(spec)
        return keyGen.generateKey()
    }

    fun getAuthToken(): String {
        val ctB64 = prefs.getString(KEY_TOKEN_CIPHERTEXT, null) ?: return ""
        val ivB64 = prefs.getString(KEY_TOKEN_IV, null) ?: return ""
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val iv = Base64.decode(ivB64, Base64.NO_WRAP)
            val ct = Base64.decode(ctB64, Base64.NO_WRAP)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }

    fun setAuthToken(token: String) {
        val clean = token.trim()
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_TOKEN_CIPHERTEXT).remove(KEY_TOKEN_IV).apply()
            return
        }
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
            val ct = cipher.doFinal(clean.toByteArray(Charsets.UTF_8))
            prefs.edit()
                .putString(KEY_TOKEN_CIPHERTEXT, Base64.encodeToString(ct, Base64.NO_WRAP))
                .putString(KEY_TOKEN_IV, Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
                .apply()
        } catch (_: Exception) {
            // Hardware keystore should always succeed on Android 10+
        }
    }

    /**
     * Imports a one-shot private pairing file from filesDir/pending_pair.json (if pushed via run-as)
     * and securely wipes the file immediately so no plaintext secret lingers on disk or in logcat.
     */
    fun importPendingPairFileIfPresent(): Boolean {
        val file = File(context.filesDir, PENDING_PAIR_FILENAME)
        if (!file.exists()) return false
        return try {
            val raw = file.readText(Charsets.UTF_8)
            // Overwrite before deleting
            file.writeBytes(ByteArray(raw.length))
            file.delete()

            val obj = JSONObject(raw)
            val rawToken = obj.optString("authToken", obj.optString("token", ""))
            val parsed = ParsedPairingInput.parse(rawToken)
            if (parsed != null) {
                setAuthToken(parsed.token)
                val targetUrl = obj.optString("targetUrl", parsed.targetUrl ?: "").trimEnd('/')
                if (targetUrl.startsWith("https://") || targetUrl.startsWith("http://")) {
                    setCurrentTargetUrl(targetUrl)
                }
                val targetsArr = obj.optJSONArray("targets")
                if (targetsArr != null && targetsArr.length() > 0) {
                    val list = mutableListOf<MacTarget>()
                    for (i in 0 until targetsArr.length()) {
                        val item = targetsArr.optJSONObject(i) ?: continue
                        val url = item.optString("url", "").trimEnd('/')
                        if (url.isNotEmpty()) {
                            list.add(
                                MacTarget(
                                    id = item.optString("id", "mac_$i"),
                                    name = item.optString("name", "Mac"),
                                    url = url
                                )
                            )
                        }
                    }
                    if (list.isNotEmpty()) saveTargets(list)
                }
                val hintsObj = obj.optJSONObject("hostHints")
                if (hintsObj != null) {
                    prefs.edit().putString(KEY_HOST_HINTS_JSON, hintsObj.toString()).apply()
                    loadSavedHostHints()
                }
                true
            } else {
                false
            }
        } catch (_: Exception) {
            try { file.delete() } catch (_: Exception) {}
            false
        }
    }

    fun getCurrentTargetUrl(): String {
        return prefs.getString(KEY_TARGET_URL, MacTarget.DEFAULTS.first().url)
            ?: MacTarget.DEFAULTS.first().url
    }

    fun setCurrentTargetUrl(url: String) {
        prefs.edit().putString(KEY_TARGET_URL, url.trimEnd('/')).apply()
    }

    fun getSavedTargets(): List<MacTarget> {
        val raw = prefs.getString(KEY_TARGETS_JSON, null) ?: return MacTarget.DEFAULTS
        return try {
            val arr = JSONArray(raw)
            val out = mutableListOf<MacTarget>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val url = o.optString("url").trimEnd('/')
                if (url.isNotEmpty()) {
                    out.add(
                        MacTarget(
                            id = o.optString("id", "mac_$i"),
                            name = o.optString("name", "Mac"),
                            url = url
                        )
                    )
                }
            }
            if (out.isEmpty()) MacTarget.DEFAULTS else out
        } catch (_: Exception) {
            MacTarget.DEFAULTS
        }
    }

    fun saveTargets(targets: List<MacTarget>) {
        val arr = JSONArray()
        for (t in targets) {
            arr.put(
                JSONObject()
                    .put("id", t.id)
                    .put("name", t.name)
                    .put("url", t.url.trimEnd('/'))
            )
        }
        prefs.edit().putString(KEY_TARGETS_JSON, arr.toString()).apply()
    }

    fun getTalkMode(): TalkMode {
        val raw = prefs.getString(KEY_TALK_MODE, TalkMode.TAP.name)
        return if (raw == TalkMode.HOLD.name) TalkMode.HOLD else TalkMode.TAP
    }

    fun setTalkMode(mode: TalkMode) {
        prefs.edit().putString(KEY_TALK_MODE, mode.name).apply()
    }

    fun getDeckMode(): CenterDeckMode {
        val raw = prefs.getString(KEY_DECK_MODE, CenterDeckMode.TOUCHPAD.name)
        return CenterDeckMode.entries.firstOrNull { it.name == raw } ?: CenterDeckMode.TOUCHPAD
    }

    fun setDeckMode(mode: CenterDeckMode) {
        prefs.edit().putString(KEY_DECK_MODE, mode.name).apply()
    }

    fun loadSavedHostHints() {
        val raw = prefs.getString(KEY_HOST_HINTS_JSON, null) ?: return
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                TailnetSmartDns.registerHostHint(k, obj.optString(k))
            }
        } catch (_: Exception) {}
    }

    fun getKeepScreenAwake(): Boolean = prefs.getBoolean(KEY_KEEP_AWAKE, true)
    fun setKeepScreenAwake(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_KEEP_AWAKE, enabled).apply()
    }

    fun getVolumeKeyPtt(): Boolean = prefs.getBoolean(KEY_VOLUME_PTT, true)
    fun setVolumeKeyPtt(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOLUME_PTT, enabled).apply()
    }

    fun getVolUpSingleDeleteWord(): Boolean = prefs.getBoolean(KEY_VOL_UP_WORD, false)
    fun setVolUpSingleDeleteWord(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOL_UP_WORD, enabled).apply()
    }

    fun getTerminalMode(): Boolean = prefs.getBoolean(KEY_TERMINAL_MODE, false)
    fun setTerminalMode(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_TERMINAL_MODE, enabled).apply()
    }
}
