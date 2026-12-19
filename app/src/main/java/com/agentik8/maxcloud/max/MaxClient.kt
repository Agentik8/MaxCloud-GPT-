package com.agentik8.maxcloud.max

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import com.agentik8.maxcloud.Diagnostics
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.BufferedSink
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.URLEncoder
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

private const val UPLOAD_CHUNK_SIZE = 1024L * 1024L
private const val MAX_RESUME_ATTEMPTS = 8

/** Ошибка, которую вернул сервер Max. */
class MaxApiException(val code: String, message: String) : Exception(message)

/** Токен не принят сервером — нужен повторный вход. */
class AuthException(message: String) : Exception(message)

data class CloudFile(
    val fileId: Long,
    val messageId: Long,
    val name: String,
    val size: Long,
    /** Время сообщения в мс (0 — неизвестно). */
    val time: Long = 0L,
)

sealed class CodeResult {
    data class Token(val value: String) : CodeResult()
    data class Password(val trackId: String, val hint: String?) : CodeResult()
}

/** The server has expired or removed the resumable upload slot. */
private class UploadSessionExpiredException(val httpCode: Int) :
    IOException("Сессия загрузки больше не существует (HTTP $httpCode)")

/** A resumable upload slot returned by Max; keep it across network retries. */
data class UploadSession(val url: String, val fileId: Long)

/**
 * Минимальный клиент неофициального WebSocket-протокола Max (веб-версия).
 * Официального пользовательского API у Max нет, поэтому протокол может измениться.
 */
class MaxClient(
    private val http: OkHttpClient,
    private val deviceId: String,
) {
    companion object {
        // С 19.11.2026 старый JSON-шлюз ws-api.oneme.ru не отвечает, протокол бинарный.
        private val URLS = listOf("wss://api.oneme.ru/websocket")
        private const val ORIGIN = "https://web.max.ru"
        private const val USER_AGENT =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/152.0.0.0 Safari/537.36"

        /** Версия веб-клиента Max. Если сервер откажет как «устаревшей» — обновите. */
        private const val APP_VERSION = "26.11.9"
        
        private const val OP_PING = 1
        private const val OP_SESSION_INIT = 6
        private const val OP_AUTH_REQUEST = 17
        private const val OP_AUTH = 18
        private const val OP_LOGIN = 19
        private const val OP_MSG_SEND = 64
        private const val OP_CHAT_HISTORY = 49
        private const val OP_FILE_UPLOAD = 87
        private const val OP_AUTH_CHECK_PASSWORD = 115
        private const val OP_NOTIF_ATTACH = 136
        private const val OP_CAPTCHA_REQUEST = 224

        /** Чат «Избранное» в Max имеет идентификатор 0. */
        private const val FAVORITES_CHAT_ID = 0L
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val seq = AtomicInteger(0)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    private val fileWaiters = ConcurrentHashMap<Long, CompletableDeferred<Unit>>()
    private val readyFiles: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    private var socket: WebSocket? = null
    private var pingJob: Job? = null
    private var lastCid = 0L
    @Volatile private var activeUploadCall: Call? = null
    @Volatile private var activeUploadWaiter: CompletableDeferred<Unit>? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    // ---------------------------------------------------------------- соединение

    suspend fun connect() {
        var last: Exception? = null
        for (url in URLS) {
            try {
                open(url)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                last = e
            }
        }
        throw last ?: IOException("Не удалось подключиться к Max")
    }

    private suspend fun open(url: String) {
        val opened = CompletableDeferred<Unit>()
        val request = Request.Builder()
            .url(url)
            .header("Origin", ORIGIN)
            .header("User-Agent", USER_AGENT)
            .build()
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                isConnected = true
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                handle(webSocket, bytes.toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                fail(IOException("Соединение закрыто сервером (код $code, причина: ${reason.ifEmpty { "нет" }})"))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                fail(IOException("Соединение закрыто (код $code, причина: ${reason.ifEmpty { "нет" }})"))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                opened.completeExceptionally(t)
                fail(t)
            }
        })
        socket = ws
        try {
            withTimeout(15_000) { opened.await() }
        } catch (e: TimeoutCancellationException) {
            ws.cancel()
            isConnected = false
            throw IOException("Таймаут подключения к Max")
        } catch (e: Exception) {
            ws.cancel()
            isConnected = false
            throw e
        }
    }

    fun close() {
        isConnected = false
        pingJob?.cancel()
        socket?.close(1000, null)
        socket = null
        fail(IOException("Соединение закрыто"))
        scope.cancel()
    }

    private fun fail(t: Throwable) {
        isConnected = false
        pingJob?.cancel()
        val error = if (t is Exception) t else IOException(t.message)
        for (deferred in pending.values) deferred.completeExceptionally(error)
        pending.clear()
        for (waiter in fileWaiters.values) waiter.completeExceptionally(error)
        fileWaiters.clear()
    }

    // ---------------------------------------------------------------- кадры

    private fun handle(webSocket: WebSocket, data: ByteArray) {
        val frame = try {
            Codec.decodeFrame(data)
        } catch (e: Exception) {
            return
        }
        val payload = frame.payload ?: JSONObject()

        // Серверный ping: отвечаем пустым ответом с тем же seq.
        if (frame.opcode == OP_PING && frame.cmd == 0) {
            webSocket.send(Codec.encodeFrame(1, frame.seq, OP_PING, null).toByteString())
            return
        }

        if (frame.cmd == 1 || frame.cmd == 3) {
            val deferred = pending.remove(frame.seq) ?: return
            if (frame.cmd == 3 || !payload.isNull("error")) {
                deferred.completeExceptionally(apiError(payload))
            } else {
                deferred.complete(payload)
            }
            return
        }

        if (frame.opcode == OP_NOTIF_ATTACH && payload.has("fileId")) {
            val fileId = payload.optLong("fileId")
            val waiter = fileWaiters.remove(fileId)
            if (waiter != null) waiter.complete(Unit) else readyFiles.add(fileId)
        }
    }

    private fun apiError(payload: JSONObject): MaxApiException {
        val code = if (payload.isNull("error")) "unknown" else payload.optString("error", "unknown")
        var message = ""
        if (!payload.isNull("localizedMessage")) message = payload.optString("localizedMessage", "")
        if (message.isEmpty() && !payload.isNull("message")) message = payload.optString("message", "")
        if (message.isEmpty()) message = code
        return MaxApiException(code, message)
    }

    suspend fun request(opcode: Int, payload: JSONObject, timeoutMs: Long = 30_000): JSONObject {
        val ws = socket
        if (ws == null || !isConnected) throw IOException("Нет соединения с Max")
        val id = seq.incrementAndGet() and 0x7FFF
        val deferred = CompletableDeferred<JSONObject>()
        pending[id] = deferred
        val frame = Codec.encodeFrame(0, id, opcode, payload).toByteString()
        if (!ws.send(frame)) {
            pending.remove(id)
            throw IOException("Не удалось отправить запрос")
        }
        try {
            return withTimeout(timeoutMs) { deferred.await() }
        } catch (e: TimeoutCancellationException) {
            pending.remove(id)
            throw IOException("Max не ответил вовремя [операция $opcode]")
        } catch (e: IOException) {
            throw IOException("${e.message} [операция $opcode]")
        } catch (e: MaxApiException) {
            throw MaxApiException(e.code, "${e.message} [операция $opcode, код ${e.code}]")
        }
    }

    // ---------------------------------------------------------------- авторизация

    suspend fun hello() {
        val userAgent = JSONObject()
            .put("deviceType", "WEB")
            .put("locale", "ru")
            .put("deviceLocale", "ru")
            .put("osVersion", "Linux")
            .put("deviceName", "Chrome")
            .put("headerUserAgent", USER_AGENT)
            .put("appVersion", APP_VERSION)
            .put("screen", "1920x1080 1.0x")
            .put("timezone", TimeZone.getDefault().id)
            .put("pushDeviceType", "WEBPUSH")
        request(
            OP_SESSION_INIT,
            JSONObject()
                .put("deviceId", deviceId)
                .put("userAgent", userAgent)
                .put("clientSessionId", System.currentTimeMillis()),
        )
    }

    /** Получает официальную ссылку VK ID CAPTCHA для авторизации MAX. */
    suspend fun requestAuthCaptcha(phone: String): String {
        val response = request(
            OP_CAPTCHA_REQUEST,
            JSONObject().put("source", "auth").put("identifier", phone),
        )
        return response.optString("link", "").ifEmpty {
            throw MaxApiException("captcha.no-link", "MAX не вернул ссылку CAPTCHA")
        }
    }

    /** Запрашивает SMS-код. captchaToken передаётся только после прохождения CAPTCHA. */
    suspend fun startAuth(phone: String, captchaToken: String? = null): String {
        val payload = JSONObject()
            .put("phone", phone)
            .put("type", "START_AUTH")
            .put("language", "ru")
        if (!captchaToken.isNullOrBlank()) payload.put("captchaToken", captchaToken.trim())
        val response = request(
            OP_AUTH_REQUEST,
            payload,
        )
        return response.optString("token", "").ifEmpty {
            throw MaxApiException("no.token", "Max не вернул токен подтверждения")
        }
    }

    suspend fun checkCode(authToken: String, code: String): CodeResult {
        val response = request(
            OP_AUTH,
            JSONObject()
                .put("token", authToken)
                .put("verifyCode", code)
                .put("authTokenType", "CHECK_CODE"),
        )
        val attrs = response.optJSONObject("tokenAttrs")
        val login = attrs?.optJSONObject("LOGIN")?.optString("token", "").orEmpty()
        if (login.isNotEmpty()) return CodeResult.Token(login)

        val challenge = response.optJSONObject("passwordChallenge")
        if (challenge != null) {
            val trackId = challenge.optString("trackId", "")
            val hint = if (challenge.isNull("hint")) null else challenge.optString("hint", "")
            return CodeResult.Password(trackId, hint)
        }
        if (attrs?.has("REGISTER") == true) {
            throw MaxApiException("not.registered", "Этот номер не зарегистрирован в Max")
        }
        throw MaxApiException("no.token", "Max не вернул токен входа")
    }

    suspend fun checkPassword(trackId: String, password: String): String {
        val response = request(
            OP_AUTH_CHECK_PASSWORD,
            JSONObject().put("trackId", trackId).put("password", password),
        )
        return response.optJSONObject("tokenAttrs")
            ?.optJSONObject("LOGIN")
            ?.optString("token", "")
            .orEmpty()
            .ifEmpty { throw MaxApiException("no.token", "Неверный пароль") }
    }

    /** Вход по сохранённому токену. */
    /** Проверка, что соединение и сессия живы. */
    suspend fun ping() {
        request(OP_PING, JSONObject().put("interactive", true), 15_000)
    }

    suspend fun login(token: String) {
        try {
            request(
                OP_LOGIN,
                JSONObject()
                    .put("token", token)
                    .put("chatsCount", 40)
                    .put("interactive", true)
                    .put("chatsSync", 0)
                    .put("contactsSync", 0)
                    .put("presenceSync", -1)
                    .put("draftsSync", 0),
                60_000,
            )
        } catch (e: MaxApiException) {
            throw AuthException(e.message ?: "Токен отклонён")
        }
        startPing()
    }

    private fun startPing() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive) {
                delay(30_000)
                try {
                    request(OP_PING, JSONObject().put("interactive", true))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    fail(e)
                    break
                }
            }
        }
    }

    suspend fun fetchFavoritesFiles(): List<CloudFile> {
        val response = request(
            OP_CHAT_HISTORY,
            JSONObject()
                .put("chatId", FAVORITES_CHAT_ID)
                .put("forward", 0)
                .put("backward", 100)
                .put("backwardTime", 0)
                .put("forwardTime", 0)
                .put("from", System.currentTimeMillis())
                .put("itemType", "REGULAR")
                .put("getChat", false)
                .put("getMessages", true)
                .put("interactive", false),
        )
        val messages = response.optJSONArray("messages") ?: return emptyList()
        val files = mutableListOf<CloudFile>()
        for (i in 0 until messages.length()) {
            val wrapper = messages.optJSONObject(i) ?: continue
            val message = wrapper.optJSONObject("message") ?: wrapper
            val messageId = message.optLong("id", wrapper.optLong("id"))
            val time = message.optLong("time", wrapper.optLong("time", 0L))
            val attaches = message.optJSONArray("attaches") ?: continue
            for (j in 0 until attaches.length()) {
                val attach = attaches.optJSONObject(j) ?: continue
                val type = attach.optString("_type", attach.optString("type"))
                if (type.equals("FILE", ignoreCase = true)) {
                    val fileId = attach.optLong("fileId")
                    if (files.isEmpty()) Diagnostics.cloudShape = attachShape(attach)
                    val name = displayName(attach)
                    val size = attach.optLong("size", -1L)
                    if (fileId != 0L) files.add(CloudFile(fileId, messageId, name, size, time))
                }
            }
        }
        return files
    }

    /** Только имена полей вложения (без значений) — для диагностики. */
    private fun attachShape(attach: JSONObject): String {
        val names = ArrayList<String>()
        val keys = attach.keys()
        while (keys.hasNext()) names.add(keys.next())
        return names.joinToString(",")
    }

    /**
     * Имя файла для списка. Если в поле name лежит не имя, а название типа («АРХИВ», «ДОКУМЕНТ»),
     * берём другое поле с настоящим именем (с расширением).
     */
    private fun displayName(attach: JSONObject): String {
        val generic = setOf("АРХИВ", "ДОКУМЕНТ", "ФАЙЛ", "ФОТО", "ВИДЕО", "АУДИО", "FILE", "ARCHIVE", "DOCUMENT")
        val candidates = ArrayList<String>()
        for (key in listOf("name", "fileName", "filename", "title", "originalName")) {
            if (!attach.isNull(key)) {
                val v = attach.optString(key, "").trim()
                if (v.isNotEmpty()) candidates.add(v)
            }
        }
        val real = candidates.firstOrNull { it.uppercase() !in generic && it.contains('.') }
            ?: candidates.firstOrNull { it.uppercase() !in generic }
        return real ?: "Файл без имени"
    }

    @Volatile private var uploadCancelled = false

    fun cancelUpload() {
        uploadCancelled = true
        activeUploadCall?.cancel()
        activeUploadWaiter?.completeExceptionally(IOException("Загрузка отменена"))
    }

    // ---------------------------------------------------------------- загрузка файла

    /**
     * Загружает файл на сервер Max и отправляет его сообщением в «Избранное».
     * Файл уходит как документ, то есть без сжатия и потери качества.
     */
    private data class UploadStatus(val nextOffset: Long)

    /**
     * Uploads a file using Max resumable upload protocol. The same upload URL is kept
     * after network errors; GET on that URL tells us the last byte accepted by the server.
     */
    suspend fun sendFileToFavorites(
        openStream: () -> InputStream,
        name: String,
        size: Long,
        session: UploadSession? = null,
        onSessionCreated: (UploadSession) -> Unit = {},
        onProgress: (Long) -> Unit,
    ) {
        uploadCancelled = false
        var currentSession = session ?: requestUploadSession().also(onSessionCreated)
        var resumeExistingSession = session != null

        if (resumeExistingSession) {
            try {
                queryUploadStatusWithRetry(currentSession.url, size)
            } catch (e: UploadSessionExpiredException) {
                // A 404/410 is definitive: this slot cannot be resumed.
                currentSession = requestUploadSession().also(onSessionCreated)
                resumeExistingSession = false
                onProgress(0L)
            }
        }

        // A slot can expire while querying status after a network interruption.
        // In that case obtain a new slot and restart only because the old one is gone.
        var expiredSlots = 0
        while (true) {
            val fileId = currentSession.fileId
            val waiter = CompletableDeferred<Unit>()
            activeUploadWaiter = waiter
            fileWaiters[fileId] = waiter
            try {
                uploadResumable(
                    currentSession.url,
                    openStream,
                    name,
                    size,
                    resumeExistingSession = resumeExistingSession,
                    onProgress = onProgress,
                )
                if (readyFiles.remove(fileId)) waiter.complete(Unit)
                try {
                    withTimeout(90_000) { waiter.await() }
                } catch (e: TimeoutCancellationException) {
                    // Some server versions omit NOTIF_ATTACH; sendMessage checks readiness.
                }
                sendMessage(fileId)
                return
            } catch (e: UploadSessionExpiredException) {
                if (++expiredSlots > 1) {
                    throw IOException("Max повторно удалил новую сессию загрузки (HTTP ${e.httpCode})", e)
                }
                currentSession = requestUploadSession().also(onSessionCreated)
                resumeExistingSession = false
                onProgress(0L)
            } finally {
                fileWaiters.remove(fileId)
                readyFiles.remove(fileId)
                if (activeUploadWaiter === waiter) activeUploadWaiter = null
            }
        }
    }

    /**
     * Upload in bounded chunks. If a request is interrupted, query the existing upload URL
     * and continue from the server's confirmed offset rather than creating a new upload.
     */
    private suspend fun requestUploadSession(): UploadSession {
        val upload = request(
            OP_FILE_UPLOAD,
            JSONObject().put("count", 1).put("type", 0).put("uploaderType", 0).put("profile", false),
        )
        val info = upload.optJSONArray("info")?.optJSONObject(0)
            ?: throw MaxApiException("no.upload", "Max не выдал адрес загрузки")
        return UploadSession(info.getString("url"), info.getLong("fileId"))
    }

    private suspend fun uploadResumable(
        url: String,
        openStream: () -> InputStream,
        name: String,
        size: Long,
        resumeExistingSession: Boolean,
        onProgress: (Long) -> Unit,
    ) {
        if (size <= 0L) throw IOException("Некорректный размер файла")
        // A retry starts by asking Max for its confirmed offset. Never assume that
        // locally written bytes reached the server before the connection failed.
        var offset = if (resumeExistingSession) queryUploadStatusWithRetry(url, size).nextOffset else 0L
        onProgress(offset)
        var attempts = 0
        while (offset < size) {
            if (uploadCancelled) throw IOException("Загрузка отменена")
            val chunkLength = minOf(UPLOAD_CHUNK_SIZE, size - offset)
            try {
                postRange(url, openStream, name, size, offset, chunkLength, onProgress)
                offset += chunkLength
                onProgress(offset)
                attempts = 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (uploadCancelled) throw IOException("Загрузка отменена", e)
                if (++attempts > MAX_RESUME_ATTEMPTS) {
                    throw IOException("Не удалось продолжить загрузку после $MAX_RESUME_ATTEMPTS попыток: ${e.message}", e)
                }
                // Do not trust local bytes-written: the server may have received more or less.
                // A temporary outage while checking status must not discard the upload slot.
                // Retry the same URL; only an explicit 404/410 means the slot has expired.
                val status = try {
                    queryUploadStatusWithRetry(url, size)
                } catch (statusError: UploadSessionExpiredException) {
                    // Let the caller allocate a fresh slot; the old one is unrecoverable.
                    throw statusError
                } catch (statusError: Exception) {
                    throw IOException("Не удалось получить состояние прерванной загрузки: ${statusError.message}", e)
                }
                if (status.nextOffset !in 0L..size) {
                    throw IOException("Сервер вернул некорректную позицию загрузки: ${status.nextOffset}")
                }
                offset = status.nextOffset
                onProgress(offset)
                delay((attempts * 1_000L).coerceAtMost(8_000L))
            }
        }
    }

    /**
     * Retry transient status-query failures against the SAME upload URL.
     * Creating a new upload slot on a timeout/5xx would silently restart from byte zero.
     */
    private suspend fun queryUploadStatusWithRetry(url: String, expectedSize: Long): UploadStatus {
        var lastError: Exception? = null
        for (attempt in 0 until 6) {
            try {
                return queryUploadStatus(url, expectedSize)
            } catch (e: UploadSessionExpiredException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e
                if (attempt < 5) delay((1_000L shl attempt).coerceAtMost(10_000L))
            }
        }
        throw IOException(
            "Не удалось проверить позицию загрузки после повторных запросов: ${lastError?.message}",
            lastError,
        )
    }

    /** GET upload URL: Max returns the confirmed last uploaded byte / offset. */
    private fun queryUploadStatus(url: String, expectedSize: Long): UploadStatus {
        if (!url.startsWith("https://", ignoreCase = true)) {
            throw IOException("Сервер выдал небезопасный адрес загрузки")
        }
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (response.code == 416 || response.code >= 500) {
                throw IOException("Сервер не может продолжить эту сессию (HTTP ${response.code})")
            }
            if (!response.isSuccessful) {
                if (response.code == 404 || response.code == 410) {
                    throw UploadSessionExpiredException(response.code)
                }
                throw IOException("Не удалось проверить загрузку (HTTP ${response.code})")
            }

            val range = response.header("Range") ?: response.header("Content-Range")
            if (!range.isNullOrBlank()) {
                val match = Regex("(?:bytes[= ]*)?0-(\\d+)", RegexOption.IGNORE_CASE).find(range)
                if (match != null) {
                    val lastByte = match.groupValues[1].toLongOrNull()
                        ?: throw IOException("Некорректный Range от сервера")
                    return UploadStatus((lastByte + 1L).coerceAtMost(expectedSize))
                }
            }

            val raw = response.body?.string().orEmpty().trim()
            if (raw.isBlank()) throw IOException("Сервер не вернул позицию загрузки")
            // Some upload gateways return the last accepted byte as plain text.
            raw.toLongOrNull()?.let { lastByte ->
                if (lastByte < -1L) throw IOException("Некорректная позиция загрузки")
                return UploadStatus((lastByte + 1L).coerceIn(0L, expectedSize))
            }
            val json = try { JSONObject(raw) } catch (e: Exception) {
                // Also accept a textual Range value in the response body.
                val match = Regex("(?:bytes[= ]*)?0-(\\d+)", RegexOption.IGNORE_CASE).find(raw)
                if (match != null) {
                    val lastByte = match.groupValues[1].toLongOrNull()
                        ?: throw IOException("Некорректный Range от сервера")
                    return UploadStatus((lastByte + 1L).coerceAtMost(expectedSize))
                }
                throw IOException("Не удалось разобрать состояние загрузки", e)
            }
            val candidates = listOf(json, json.optJSONObject("data"), json.optJSONObject("result"))
                .filterNotNull()
            for (obj in candidates) {
                val serverSize = listOf("size", "fileSize", "totalSize").firstNotNullOfOrNull { key ->
                    if (obj.has(key) && !obj.isNull(key)) obj.optLong(key, -1L).takeIf { it > 0L } else null
                }
                if (serverSize != null && serverSize != expectedSize) {
                    throw IOException("Размер файла на сервере не совпадает с исходным")
                }
                val countKeys = listOf("uploadedBytes", "bytesUploaded", "uploadedSize", "sizeUploaded", "offset", "position", "nextOffset")
                for (key in countKeys) {
                    if (obj.has(key) && !obj.isNull(key)) {
                        val value = obj.optLong(key, -1L)
                        if (value >= 0L) return UploadStatus(value.coerceAtMost(expectedSize))
                    }
                }
                val lastByteKeys = listOf("lastByte", "lastUploadedByte", "last_uploaded_byte", "byte", "uploaded")
                for (key in lastByteKeys) {
                    if (obj.has(key) && !obj.isNull(key)) {
                        val value = obj.optLong(key, -1L)
                        if (value >= 0L) {
                            val next = if (key == "uploaded") value else value + 1L
                            return UploadStatus(next.coerceAtMost(expectedSize))
                        }
                    }
                }
            }
            throw IOException("В ответе Max не найден последний принятый байт")
        }
    }

    private fun postRange(
        url: String,
        openStream: () -> InputStream,
        name: String,
        size: Long,
        offset: Long,
        length: Long,
        onProgress: (Long) -> Unit,
    ) {
        if (!url.startsWith("https://", ignoreCase = true)) {
            throw IOException("Сервер выдал небезопасный адрес загрузки")
        }
        val encodedName = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val body = object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaType()
            override fun contentLength() = length
            override fun writeTo(sink: BufferedSink) {
                openStream().use { input ->
                    var skip = offset
                    while (skip > 0L) {
                        val skipped = input.skip(skip)
                        if (skipped > 0L) {
                            skip -= skipped
                        } else {
                            if (input.read() < 0) throw IOException("Не удалось перейти к позиции продолжения")
                            skip--
                        }
                    }
                    val buffer = ByteArray(64 * 1024)
                    var written = 0L
                    while (written < length) {
                        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), length - written).toInt())
                        if (n < 0) throw IOException("Исходный файл изменился во время загрузки")
                        sink.write(buffer, 0, n)
                        written += n
                        onProgress(offset + written)
                    }
                }
            }
        }
        val request = Request.Builder()
            .url(url)
            .header("Content-Disposition", "attachment; filename=$encodedName")
            .header("Content-Length", length.toString())
            // Content-Range uses the standard bytes start-end/total syntax.
            .header("Content-Range", "bytes $offset-${offset + length - 1}/$size")
            .post(body)
            .build()
        val call = http.newCall(request)
        activeUploadCall = call
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Сервер загрузки ответил ${response.code}")
                }
            }
        } finally {
            if (activeUploadCall === call) activeUploadCall = null
        }
    }

    private suspend fun sendMessage(fileId: Long) {
        val attach = JSONObject().put("_type", "FILE").put("fileId", fileId)
        val message = JSONObject()
            .put("cid", nextCid())
            .put("elements", JSONArray())
            .put("attaches", JSONArray().put(attach))
        val payload = JSONObject()
            .put("chatId", FAVORITES_CHAT_ID)
            .put("message", message)
            .put("notify", false)

        var attempt = 0
        while (true) {
            try {
                request(OP_MSG_SEND, payload)
                return
            } catch (e: MaxApiException) {
                // Файл ещё обрабатывается на стороне Max — подождём и повторим.
                if (e.code == "attachment.not.ready" && attempt < 10) {
                    attempt++
                    delay(2_000)
                } else {
                    throw e
                }
            }
        }
    }

    @Synchronized
    private fun nextCid(): Long {
        // cid должен помещаться в int32, поэтому не используем время в миллисекундах.
        if (lastCid == 0L) lastCid = (System.currentTimeMillis() / 1000) % 1_000_000_000L
        lastCid += 1
        return lastCid
    }
}
