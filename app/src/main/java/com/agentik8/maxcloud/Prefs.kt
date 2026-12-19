package com.agentik8.maxcloud

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/**
 * Хранилище в приватной папке приложения. Токен Max хранится только в зашифрованном виде
 * (ключ в Android Keystore); старый открытый токен из прежних версий переносится автоматически.
 */
object Prefs {
    private lateinit var sp: SharedPreferences

    /** Запасной вариант, если Keystore недоступен: токен живёт только в памяти и на диск не пишется. */
    @Volatile
    private var memoryToken: String? = null

    fun init(context: Context) {
        if (!::sp.isInitialized) {
            sp = context.applicationContext.getSharedPreferences("maxcloud", Context.MODE_PRIVATE)
            migrateLegacyToken()
        }
    }

    private fun migrateLegacyToken() {
        val legacy = sp.getString("token", null) ?: return
        try {
            sp.edit().putString("token_enc", TokenCipher.encrypt(legacy)).remove("token").apply()
        } catch (e: Exception) {
            // Не смогли зашифровать — не оставляем открытый токен на диске.
            memoryToken = legacy
            sp.edit().remove("token").apply()
        }
    }

    var token: String?
        get() {
            memoryToken?.let { return it }
            val stored = sp.getString("token_enc", null) ?: return null
            val plain = TokenCipher.decrypt(stored)
            if (plain == null) sp.edit().remove("token_enc").apply()
            return plain
        }
        set(value) {
            if (value == null) {
                memoryToken = null
                sp.edit().remove("token_enc").remove("token").apply()
                return
            }
            try {
                sp.edit().putString("token_enc", TokenCipher.encrypt(value)).remove("token").apply()
                memoryToken = null
            } catch (e: Exception) {
                memoryToken = value
                sp.edit().remove("token_enc").remove("token").apply()
            }
        }

    val deviceId: String
        get() {
            val existing = sp.getString("device_id", null)
            if (existing != null) return existing
            val created = UUID.randomUUID().toString()
            sp.edit().putString("device_id", created).apply()
            return created
        }
}
