package com.agentik8.maxcloud

import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.agentik8.maxcloud.databinding.ActivityCloudFilesBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

class CloudFilesActivity : AppCompatActivity() {
    private lateinit var binding: ActivityCloudFilesBinding
    private val adapter = CloudAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityCloudFilesBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.filesList.layoutManager = LinearLayoutManager(this)
        binding.filesList.adapter = adapter
        binding.swipe.setOnRefreshListener { loadFiles() }
        loadFiles()
    }

    private fun loadFiles() {
        binding.swipe.isRefreshing = true

        lifecycleScope.launch {
            try {
                // Новые файлы сверху: идентификаторы сообщений растут со временем.
                val files = UploadManager.fetchCloudFiles().sortedByDescending { it.messageId }
                adapter.submitList(files)
                binding.emptyText.text = if (files.isEmpty()) {
                    "В «Избранном» пока не найдено файлов"
                } else {
                    // Общий объём: если у части файлов размер неизвестен, показываем «от».
                    val known = files.filter { it.size >= 0 }
                    val total = known.sumOf { it.size }
                    val prefix = if (known.size < files.size) "от " else ""
                    "Файлов: ${files.size} · Общий объём: $prefix${UploadAdapter.formatSize(total)}"
                }
                binding.emptyText.visibility = View.VISIBLE
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Diagnostics.record(e, "Список облака")
                adapter.submitList(emptyList())
                binding.emptyText.text = "Не удалось загрузить список: ${e.message ?: e.javaClass.simpleName}"
                binding.emptyText.visibility = View.VISIBLE
            } finally {
                binding.swipe.isRefreshing = false
            }
        }
    }
}
