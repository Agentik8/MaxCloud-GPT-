package com.agentik8.maxcloud

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.agentik8.maxcloud.databinding.ItemUploadBinding
import java.util.Locale

class UploadAdapter(
    private val onClick: (UploadItem) -> Unit,
    private val onCancel: (UploadItem) -> Unit,
) : ListAdapter<UploadItem, UploadAdapter.Holder>(Diff) {
    private val rates = mutableMapOf<Long, Pair<Long, Long>>()

    class Holder(val binding: ItemUploadBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemUploadBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = getItem(position)
        val b = holder.binding
        b.nameText.text = item.name
        val ext = item.name.substringAfterLast('.', "").lowercase(Locale.ROOT)
        b.previewText.visibility = View.VISIBLE
        b.previewImage.visibility = View.GONE
        if (ext in setOf("png", "jpg", "jpeg", "webp", "gif", "bmp")) {
            val bitmap = try {
                if (item.file != null) BitmapFactory.decodeFile(item.file.absolutePath)
                else holder.itemView.context.contentResolver.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it) }
            } catch (_: Exception) { null }
            if (bitmap != null) {
                b.previewImage.setImageBitmap(bitmap)
                b.previewImage.visibility = View.VISIBLE
                b.previewText.visibility = View.GONE
            } else b.previewText.text = "IMAGE"
        } else {
            b.previewText.text = when (ext) {
                "apk" -> "APK"
                "pdf" -> "PDF"
                "zip", "rar", "7z" -> "ZIP"
                else -> ext.uppercase(Locale.ROOT).ifBlank { "FILE" }
            }
        }

        val speed = if (item.status == Status.UPLOADING) {
            val now = SystemClock.elapsedRealtime()
            val previous = rates[item.id]
            val mbPerSecond = if (previous == null || now <= previous.second || item.sent < previous.first) 0.0
                else (item.sent - previous.first) / ((now - previous.second) / 1000.0) / (1024.0 * 1024.0)
            rates[item.id] = item.sent to now
            mbPerSecond
        } else {
            rates.remove(item.id)
            0.0
        }

        b.infoText.text = when (item.status) {
            Status.STAGING -> "Подготовка…"
            Status.QUEUED -> "В очереди · ${formatSize(item.size)}"
            Status.UPLOADING -> {
                val percent = if (item.size > 0) (item.sent * 100 / item.size).toInt() else 0
                "Загрузка $percent%% · ${formatSize(item.sent)} из ${formatSize(item.size)} · %.2f МБ/с".format(Locale.getDefault(), speed)
            }
            Status.DONE -> "✓ В Избранном · ${formatSize(item.size)}"
            Status.ERROR -> "Ошибка: ${item.error ?: "неизвестная"} · нажмите, чтобы повторить"
            Status.CANCELLED -> "Загрузка отменена"
        }
        val showBar = item.status == Status.UPLOADING || item.status == Status.STAGING
        b.bar.visibility = if (showBar) View.VISIBLE else View.GONE
        b.bar.isIndeterminate = item.status == Status.STAGING
        if (item.status == Status.UPLOADING && item.size > 0) b.bar.progress = (item.sent * 1000 / item.size).toInt()
        b.cancelButton.visibility = if (item.isActive) View.VISIBLE else View.GONE
        b.cancelButton.setOnClickListener { onCancel(item) }
        holder.itemView.setOnClickListener { if (item.status == Status.ERROR) onClick(item) }
    }

    private object Diff : DiffUtil.ItemCallback<UploadItem>() {
        override fun areItemsTheSame(a: UploadItem, b: UploadItem) = a.id == b.id
        override fun areContentsTheSame(a: UploadItem, b: UploadItem) = a == b
    }

    companion object {
        fun formatSize(bytes: Long): String {
            if (bytes < 0) return "?"
            val kb = 1024.0
            val mb = kb * 1024
            val gb = mb * 1024
            return when {
                bytes >= gb -> String.format(Locale.getDefault(), "%.2f ГБ", bytes / gb)
                bytes >= mb -> String.format(Locale.getDefault(), "%.1f МБ", bytes / mb)
                bytes >= kb -> String.format(Locale.getDefault(), "%.0f КБ", bytes / kb)
                else -> "$bytes Б"
            }
        }
    }
}
