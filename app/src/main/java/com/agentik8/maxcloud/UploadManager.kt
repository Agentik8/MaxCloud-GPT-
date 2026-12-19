package com.agentik8.maxcloud

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import com.agentik8.maxcloud.max.AuthException
import com.agentik8.maxcloud.max.CloudFile
import com.agentik8.maxcloud.max.Http
import com.agentik8.maxcloud.max.MaxApiException
import com.agentik8.maxcloud.max.MaxClient
import com.agentik8.maxcloud.max.UploadSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicLong

enum class SessionState { OK, AUTH_LOST, OFFLINE }

enum class Status { STAGING, QUEUED, UPLOADING, DONE, ERROR, CANCELLED }

data class UploadItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val size: Long,
    val status: Status,
    val sent: Long = 0,
    val error: String? = null,
    val file: File? = null,
) {
    val isActive: Boolean
        get() = status == Status.STAGING || status == Status.QUEUED || status == Status.UPLOADING
}

/** Очередь загрузок: один файл за раз, одно переиспользуемое соединение с Max. */
object UploadManager {
    private lateinit var appContext: Context
    private var started = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Long>(Channel.UNLIMITED)
    private val nextId = AtomicLong(0)
    private val clientMutex = Mutex()
    private var client: MaxClient? = null
    private val cancelledIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()
    // Keep the server-issued upload slot while this process is alive so Retry resumes it.
    private val uploadSessions = java.util.concurrent.ConcurrentHashMap<Long, UploadSession>()

    private val _items = MutableStateFlow<List<UploadItem>>(emptyList())
    val items: StateFlow<List<UploadItem>> = _items

    /** Становится true, когда токен перестал работать и нужно войти заново. */
    private val _authRequired = MutableStateFlow(false)
    val authRequired: StateFlow<Boolean> = _authRequired

    fun init(context: Context) {
        if (started) return
        started = true
        appContext = context.applicationContext
        // Остатки временных копий после прошлого запуска больше никому не нужны.
        scope.launch {
            try {
                File(appContext.cacheDir, "staging").deleteRecursively()
            } catch (ignored: Exception) {
            }
        }
        scope.launch {
            for (id in queue) {
                try {
                    process(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Diagnostics.record(e, "Очередь загрузки")
                    update(id) { it.copy(status = Status.ERROR, error = e.message ?: e.toString()) }
                }
            }
        }
    }

    // ---------------------------------------------------------------- публичное API

    /**
     * @param persist true — файлы выбраны через системный пикер, права на URI можно сохранить;
     * false — файлы пришли из «Поделиться», их копируем во временную папку сразу.
     */
    fun enqueue(uris: List<Uri>, persist: Boolean) {
        for (uri in uris) {
            val id = nextId.incrementAndGet()
            // Принимаем только content://. file:// позволил бы чужому приложению подсунуть путь
            // к приватным файлам этого приложения (например, к настройкам) и загрузить их.
            if (uri.scheme != "content") {
                _items.update {
                    it + UploadItem(id, uri, "Файл", -1, Status.ERROR, error = "Источник файла не поддерживается")
                }
                continue
            }
            val (name, size) = describe(uri)
            if (persist) {
                try {
                    appContext.contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION,
                    )
                } catch (ignored: Exception) {
                }
                _items.update { it + UploadItem(id, uri, name, size, Status.QUEUED) }
                queue.trySend(id)
            } else {
                _items.update { it + UploadItem(id, uri, name, size, Status.STAGING) }
                scope.launch {
                    try {
                        val staged = stage(id, uri, name)
                        if (cancelledIds.remove(id)) {
                            staged.delete()
                            update(id) { it.copy(status = Status.CANCELLED, error = null) }
                            return@launch
                        }
                        update(id) { it.copy(status = Status.QUEUED, file = staged, size = staged.length()) }
                        if (cancelledIds.remove(id)) {
                            staged.delete()
                            update(id) { it.copy(status = Status.CANCELLED, file = null, error = null) }
                            return@launch
                        }
                        queue.trySend(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (cancelledIds.remove(id)) {
                            update(id) { it.copy(status = Status.CANCELLED, error = null) }
                        } else {
                            Diagnostics.record(e, "Подготовка файла")
                            update(id) { it.copy(status = Status.ERROR, error = e.message ?: e.toString()) }
                        }
                    }
                }
            }
        }
    }

    fun retry(id: Long) {
        val item = _items.value.firstOrNull { it.id == id } ?: return
        if (item.status != Status.ERROR) return
        update(id) { it.copy(status = Status.QUEUED, error = null) }
        queue.trySend(id)
    }

    fun cancel(id: Long) {
        val item = _items.value.firstOrNull { it.id == id } ?: return
        if (!item.isActive) return
        if (item.status == Status.UPLOADING || item.status == Status.STAGING) {
            cancelledIds.add(id)
        }
        update(id) { it.copy(status = Status.CANCELLED, error = null) }
        if (item.status == Status.UPLOADING) {
            client?.cancelUpload()
            scope.launch { resetClient() }
        }
        uploadSessions.remove(id)
        item.file?.delete()
    }

    suspend fun fetchCloudFiles(): List<CloudFile> = ensureClient().fetchFavoritesFiles()

    fun consumeAuthRequired() {
        _authRequired.value = false
    }

    /** Убирает из списка завершённые и отменённые загрузки; активные и с ошибкой остаются. */
    fun clearFinished() {
        _items.update { list -> list.filter { it.isActive || it.status == Status.ERROR } }
    }

    fun logout() {
        scope.launch { resetClient() }
        Prefs.token = null
        uploadSessions.clear()
        _items.update { list ->
            list.forEach { it.file?.delete() }
            emptyList()
        }
    }

    @Volatile private var lastSessionCheck = 0L

    /**
     * Проверяет, что сессия аккаунта жива. force = true — полноценный повторный вход по токену
     * (если сейчас нет активной загрузки), иначе — быстрая проверка живого соединения.
     * Если Max отклонил токен, удаляет его и просит войти заново (authRequired).
     */
    suspend fun checkSession(force: Boolean): SessionState {
        val now = System.currentTimeMillis()
        if (!force && now - lastSessionCheck < 15_000) return SessionState.OK
        val uploading = _items.value.any { it.status == Status.UPLOADING }
        return try {
            if (force && !uploading) resetClient()
            val c = ensureClient()
            c.ping()
            lastSessionCheck = System.currentTimeMillis()
            SessionState.OK
        } catch (e: CancellationException) {
            throw e
        } catch (e: AuthException) {
            Prefs.token = null
            _authRequired.value = true
            SessionState.AUTH_LOST
        } catch (e: Exception) {
            Diagnostics.record(e, "Проверка сессии")
            lastSessionCheck = 0L
            // WebSocket ping is independent from the HTTP CDN upload. Reset a stale
            // socket even during upload; the server-issued HTTP upload session remains intact.
            resetClient()
            SessionState.OFFLINE
        }
    }

    suspend fun resetClient() {
        clientMutex.withLock {
            client?.close()
            client = null
        }
    }

    // ---------------------------------------------------------------- внутреннее

    private fun update(id: Long, change: (UploadItem) -> UploadItem) {
        _items.update { list -> list.map { if (it.id == id) change(it) else it } }
    }

    private fun describe(uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        try {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) name = cursor.getString(nameIdx)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        } catch (ignored: Exception) {
        }
        val finalName = (name ?: uri.lastPathSegment ?: "file").substringAfterLast('/').ifBlank { "file" }
        return finalName to size
    }

    private fun stage(id: Long, uri: Uri, name: String): File {
        val dir = File(appContext.cacheDir, "staging").apply { mkdirs() }
        val safe = name.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
        val target = File(dir, "$id-$safe")
        val input = appContext.contentResolver.openInputStream(uri)
            ?: throw IOException("Не удалось открыть файл")
        input.use { source -> target.outputStream().use { out -> source.copyTo(out) } }
        return target
    }

    private suspend fun ensureClient(): MaxClient = clientMutex.withLock {
        client?.takeIf { it.isConnected }?.let { return@withLock it }
        client?.close()
        client = null

        val token = Prefs.token ?: throw AuthException("Нужно войти в Max")
        val created = MaxClient(Http.get(appContext), Prefs.deviceId)
        try {
            created.connect()
            created.hello()
            created.login(token)
        } catch (e: Exception) {
            created.close()
            throw e
        }
        client = created
        created
    }

    private fun openStream(item: UploadItem): InputStream {
        item.file?.let { return it.inputStream() }
        return appContext.contentResolver.openInputStream(item.uri)
            ?: throw IOException("Не удалось открыть файл")
    }

    private suspend fun process(id: Long) {
        var item = _items.value.firstOrNull { it.id == id } ?: return
        if (item.status != Status.QUEUED || cancelledIds.contains(id)) return

        // Если размер неизвестен — копируем во временный файл, чтобы узнать его.
        if (item.size <= 0 && item.file == null) {
            update(id) { it.copy(status = Status.STAGING) }
            val staged = try {
                stage(id, item.uri, item.name)
            } catch (e: Exception) {
                if (cancelledIds.remove(id)) {
                    update(id) { it.copy(status = Status.CANCELLED, error = null) }
                } else {
                    update(id) { it.copy(status = Status.ERROR, error = e.message ?: "Не удалось прочитать файл") }
                }
                return
            }
            if (cancelledIds.remove(id)) {
                staged.delete()
                update(id) { it.copy(status = Status.CANCELLED, error = null) }
                return
            }
            update(id) { it.copy(file = staged, size = staged.length()) }
            item = _items.value.firstOrNull { it.id == id } ?: return
        }
        if (item.size <= 0) {
            update(id) { it.copy(status = Status.ERROR, error = "Файл пустой") }
            return
        }

        update(id) { it.copy(status = Status.UPLOADING, sent = if (uploadSessions.containsKey(id)) it.sent else 0, error = null) }

        var attempt = 0
        while (true) {
            attempt++
            try {
                val c = ensureClient()
                var lastEmit = 0L
                c.sendFileToFavorites(
                    openStream = { openStream(item) },
                    name = item.name,
                    size = item.size,
                    session = uploadSessions[id],
                    onSessionCreated = { uploadSessions[id] = it },
                    onProgress = { sent ->
                        val now = System.currentTimeMillis()
                        if (now - lastEmit > 250 || sent >= item.size) {
                            lastEmit = now
                            update(id) { it.copy(sent = sent) }
                        }
                    },
                )
                if (cancelledIds.remove(id)) {
                    item.file?.delete()
                    update(id) { it.copy(status = Status.CANCELLED, file = null, error = null) }
                    return
                }
                uploadSessions.remove(id)
                item.file?.delete()
                update(id) { it.copy(status = Status.DONE, sent = it.size, file = null, error = null) }
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: AuthException) {
                if (cancelledIds.remove(id)) return
                Prefs.token = null
                update(id) { it.copy(status = Status.ERROR, error = "Нужно войти в Max заново") }
                _authRequired.value = true
                return
            } catch (e: MaxApiException) {
                if (cancelledIds.remove(id)) return
                Diagnostics.record(e, "API Max")
                update(id) { it.copy(status = Status.ERROR, error = e.message ?: e.code) }
                return
            } catch (e: Exception) {
                if (cancelledIds.remove(id)) {
                    item.file?.delete()
                    update(id) { it.copy(status = Status.CANCELLED, error = null) }
                    return
                }
                // WebSocket and CDN upload are separate transports. Recreate the socket,
                // but keep the same HTTP upload slot so the next attempt can query its offset.
                resetClient()
                if (attempt >= 8) {
                    Diagnostics.record(e, "Загрузка файла")
                    update(id) { it.copy(status = Status.ERROR, error = e.message ?: e.toString()) }
                    return
                }
                // Back off during DNS/network outages instead of failing after one quick retry.
                delay((2_000L shl (attempt - 1).coerceAtMost(4)).coerceAtMost(30_000L))
            }
        }
    }
}
