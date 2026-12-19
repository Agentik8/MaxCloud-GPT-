package com.agentik8.maxcloud

import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.agentik8.maxcloud.databinding.ActivityCloudFilesBinding
import kotlinx.coroutines.launch
import java.util.Locale

class CloudFilesActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCloudFilesBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCloudFilesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.swipeRefresh.setOnRefreshListener { loadFiles() }
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            binding.filesList.canScrollVertically(-1)
        }
        loadFiles()
    }

    private fun loadFiles() {
        binding.progress.visibility = View.VISIBLE
        binding.emptyText.visibility = View.GONE
        binding.swipeRefresh.isRefreshing = true
        binding.filesList.adapter = null
        lifecycleScope.launch {
            try {
                val files = UploadManager.fetchCloudFiles()
                val rows = files.map { file ->
                    val ext = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val (icon, kind) = when (ext) {
                        "apk" -> "▣" to "ПРИЛОЖЕНИЕ"
                        "png", "jpg", "jpeg", "webp", "gif", "bmp", "heic", "svg" -> "▧" to "ИЗОБРАЖЕНИЕ"
                        "pdf" -> "▤" to "PDF-ДОКУМЕНТ"
                        "doc", "docx", "odt", "rtf" -> "▤" to "ТЕКСТОВЫЙ ДОКУМЕНТ"
                        "xls", "xlsx", "csv", "ods" -> "▦" to "ТАБЛИЦА"
                        "ppt", "pptx", "odp" -> "▧" to "ПРЕЗЕНТАЦИЯ"
                        "zip", "rar", "7z", "tar", "gz" -> "▱" to "АРХИВ"
                        "mp4", "mkv", "avi", "mov", "webm" -> "▶" to "ВИДЕО"
                        "mp3", "wav", "flac", "ogg", "m4a" -> "♫" to "АУДИО"
                        "txt", "md", "log" -> "≡" to "ТЕКСТ"
                        else -> "▤" to (ext.uppercase(Locale.ROOT).ifBlank { "ФАЙЛ" })
                    }
                    val extensionBadge = if (ext.isNotBlank()) "[${ext.uppercase(Locale.ROOT)}]" else "[ФАЙЛ]"
                    "$extensionBadge  $kind · ${file.name} · ${UploadAdapter.formatSize(file.size)}"
                }
                binding.filesList.adapter = ArrayAdapter(this@CloudFilesActivity, android.R.layout.simple_list_item_1, rows)
                val knownSize = files.filter { it.size >= 0L }.sumOf { it.size }
                val unknownSizeCount = files.count { it.size < 0L }
                binding.emptyText.text = if (files.isEmpty()) {
                    "В «Избранном» пока не найдено файлов"
                } else {
                    buildString {
                        append("Файлов: ${files.size} · общий объём: ${UploadAdapter.formatSize(knownSize)}")
                        if (unknownSizeCount > 0) append(" · размер неизвестен для $unknownSizeCount")
                        append("\nТип каждого файла определяется по расширению")
                    }
                }
                binding.emptyText.visibility = View.VISIBLE
            } catch (e: Exception) {
                binding.emptyText.text = "Не удалось загрузить список: ${e.message ?: e.javaClass.simpleName}"
                binding.emptyText.visibility = View.VISIBLE
            } finally {
                binding.progress.visibility = View.GONE
                binding.swipeRefresh.isRefreshing = false
            }
        }
    }
}
