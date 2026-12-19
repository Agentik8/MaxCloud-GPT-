package com.agentik8.maxcloud

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.agentik8.maxcloud.databinding.ItemCloudFileBinding
import com.agentik8.maxcloud.databinding.ItemCloudHeaderBinding
import com.agentik8.maxcloud.max.CloudFile

sealed class CloudRow {
    data class Header(val title: String) : CloudRow()
    data class Item(val file: CloudFile) : CloudRow()
}

/** Список облака: заголовки по датам («Сегодня», «Вчера», «12 декабря 2026») и строки файлов. */
class CloudAdapter : ListAdapter<CloudRow, RecyclerView.ViewHolder>(Diff) {

    class FileHolder(val binding: ItemCloudFileBinding) : RecyclerView.ViewHolder(binding.root)
    class HeaderHolder(val binding: ItemCloudHeaderBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int): Int =
        if (getItem(position) is CloudRow.Header) TYPE_HEADER else TYPE_FILE

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderHolder(ItemCloudHeaderBinding.inflate(inflater, parent, false))
        } else {
            FileHolder(ItemCloudFileBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is CloudRow.Header -> (holder as HeaderHolder).binding.headerText.text = row.title
            is CloudRow.Item -> {
                val binding = (holder as FileHolder).binding
                binding.nameText.text = row.file.name
                FileBadge.bind(binding.badgeText, row.file.name)
                binding.infoText.text = "✓ В Избранном · ${UploadAdapter.formatSize(row.file.size)}"
            }
        }
    }

    private object Diff : DiffUtil.ItemCallback<CloudRow>() {
        override fun areItemsTheSame(a: CloudRow, b: CloudRow): Boolean = when {
            a is CloudRow.Header && b is CloudRow.Header -> a.title == b.title
            a is CloudRow.Item && b is CloudRow.Item ->
                a.file.fileId == b.file.fileId && a.file.messageId == b.file.messageId
            else -> false
        }

        override fun areContentsTheSame(a: CloudRow, b: CloudRow) = a == b
    }

    private companion object {
        const val TYPE_HEADER = 0
        const val TYPE_FILE = 1
    }
}
