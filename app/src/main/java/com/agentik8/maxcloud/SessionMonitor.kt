package com.agentik8.maxcloud

import android.content.Context
import com.agentik8.maxcloud.max.AuthException
import com.agentik8.maxcloud.max.Http
import com.agentik8.maxcloud.max.MaxClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

object SessionMonitor {
    suspend fun check(context: Context): Boolean = withContext(Dispatchers.IO) {
        val token = Prefs.token ?: return@withContext false
        val client = MaxClient(Http.get(context.applicationContext), Prefs.deviceId)
        try {
            client.connect()
            client.hello()
            client.login(token)
            client.request(1, JSONObject().put("interactive", true), 15_000)
            true
        } catch (e: AuthException) {
            Prefs.token = null
            false
        } catch (e: Exception) {
            val message = (e.message ?: "").lowercase()
            if (listOf("token", "auth", "session", "unauthorized", "forbidden", "invalid").any { message.contains(it) }) {
                Prefs.token = null
                false
            } else throw e
        } finally {
            client.close()
        }
    }
}