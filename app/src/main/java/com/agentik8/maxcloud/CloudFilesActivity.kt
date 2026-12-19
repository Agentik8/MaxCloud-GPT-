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
        binding.refreshButton.setOnClickListener { loadFiles() }
        loadFiles()
    }

    private fun loadFiles() {
        binding.progress.visibility = View.VISIBLE
        binding.emptyText.visibility = View.GONE
        binding.filesList.adapter = null
        lifecycleScope.launch {
            try {
                val files = UploadManager.fetchCloudFiles()
                val rows = files.map { file ->
                    val ext = file.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                    val kind = when (ext) {
                        "apk" -> "▣ APK"
                        "png", "jpg", "jpeg", "webp", "gif", "bmp" -> "▧ IMAGE"
                        "pdf" -> "▤ PDF"
                        "zip", "rar", "7z" -> "▱ ARCHIVE"
                        else -> "▤ FILE"
                    }
                    "$kind   ${file.name} · ${UploadAdapter.formatSize(file.size)}"
                }
                binding.filesList.adapter = ArrayAdapter(
                    this@CloudFilesActivity,
                    android.R.layout.simple_list_item_1,
                    rows,
                )
                binding.emptyText.text = if (files.isEmpty()) {
                    "В «Избранном» пока не найдено файлов"
                } else {
                    "Файлов: ${files.size} · тип файла показан слева"
                }
                binding.emptyText.visibility = View.VISIBLE
            } catch (e: Exception) {
                binding.emptyText.text = "Не удалось загрузить список: ${e.message ?: e.javaClass.simpleName}"
                binding.emptyText.visibility = View.VISIBLE
            } finally {
                binding.progress.visibility = View.GONE
            }
        }
    }
}
