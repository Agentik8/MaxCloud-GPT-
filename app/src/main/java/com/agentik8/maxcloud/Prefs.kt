package com.agentik8.maxcloud

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/** Хранилище в приватной папке приложения: токен Max и идентификатор устройства. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(context: Context) {
        if (!::sp.isInitialized) {
            sp = context.applicationContext.getSharedPreferences("maxcloud", Context.MODE_PRIVATE)
        }
    }

    var token: String?
        get() = sp.getString("token", null)
        set(value) {
            sp.edit().apply { if (value == null) remove("token") else putString("token", value) }.apply()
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
