package com.agentik8.maxcloud

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.Toast
import java.util.Locale
import java.util.TimeZone

/** Диагностика без токенов, паролей, SMS-кодов и номера телефона. */
object Diagnostics {
    @Volatile private var lastError: String = "Нет зарегистрированных ошибок"
    @Volatile private var lastOperation: String = "—"

    /** Имена полей вложения из истории «Избранного» (без значений). */
    @Volatile var cloudShape: String = "—"

    fun record(error: Throwable, operation: String = "—") {
        lastOperation = operation
        lastError = buildString {
            append(error::class.java.simpleName)
            append(": ")
            append(error.message ?: "без сообщения")
            if (error.cause != null) {
                append("\nПричина: ")
                append(error.cause!!::class.java.simpleName)
                append(": ")
                append(error.cause!!.message ?: "без сообщения")
            }
        }
    }

    fun copy(context: Context) {
        val report = buildString {
            appendLine("Max Облако — диагностика")
            appendLine("Версия: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Android: ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
            appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Язык: ${Locale.getDefault().toLanguageTag()}")
            appendLine("Часовой пояс: ${TimeZone.getDefault().id}")
            appendLine("Последняя операция: $lastOperation")
            appendLine("Последняя ошибка: $lastError")
            appendLine("Поля вложения в облаке: $cloudShape")
            appendLine()
            appendLine("Секретные данные (токен, пароль, SMS-код, телефон) в отчёт не включаются.")
        }
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Диагностика Max Облако", report))
        Toast.makeText(context, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
    }
}
