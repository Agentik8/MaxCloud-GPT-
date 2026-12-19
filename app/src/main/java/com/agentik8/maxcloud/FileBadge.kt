package com.agentik8.maxcloud

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.widget.TextView

/** Небольшой цветной квадрат с расширением файла (ZIP, PDF, MP4…) — превью для списков. */
object FileBadge {
    private val archives = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "iso")
    private val words = setOf("doc", "docx", "odt", "rtf", "txt", "md")
    private val sheets = setOf("xls", "xlsx", "ods", "csv")
    private val slides = setOf("ppt", "pptx", "odp", "key")
    private val images = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "bmp", "svg", "tiff", "raw", "dng")
    private val videos = setOf("mp4", "mkv", "avi", "mov", "webm", "3gp", "m4v", "wmv", "flv")
    private val audios = setOf("mp3", "wav", "flac", "ogg", "m4a", "aac", "opus", "wma")

    /** Расширение в верхнем регистре или пустая строка, если его нет. */
    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return ""
        val ext = name.substring(dot + 1).trim()
        if (ext.isEmpty() || ext.length > 5 || ext.any { !it.isLetterOrDigit() }) return ""
        return ext.uppercase()
    }

    private fun colorFor(ext: String): Int {
        val e = ext.lowercase()
        return when {
            e in archives -> Color.parseColor("#D97706")
            e == "pdf" -> Color.parseColor("#DC2626")
            e in words -> Color.parseColor("#2563EB")
            e in sheets -> Color.parseColor("#16A34A")
            e in slides -> Color.parseColor("#EA580C")
            e in images -> Color.parseColor("#0D9488")
            e in videos -> Color.parseColor("#7C3AED")
            e in audios -> Color.parseColor("#DB2777")
            e == "apk" -> Color.parseColor("#059669")
            else -> Color.parseColor("#6B7280")
        }
    }

    fun bind(view: TextView, fileName: String) {
        val ext = extension(fileName)
        val label = if (ext.isEmpty()) "FILE" else ext
        view.text = label
        view.textSize = when {
            label.length <= 3 -> 14f
            label.length == 4 -> 12f
            else -> 10f
        }
        val density = view.resources.displayMetrics.density
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 10f * density
            setColor(colorFor(ext))
        }
    }
}
