package com.agentik8.maxcloud

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.agentik8.maxcloud.databinding.ItemCloudFileBinding
import com.agentik8.maxcloud.max.CloudFile

/** Строки списка облака выглядят так же, как строки загрузок на главной: имя и строка с размером. */
class CloudAdapter : ListAdapter<CloudFile, CloudAdapter.Holder>(Diff) {

    class Holder(val binding: ItemCloudFileBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemCloudFileBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val file = getItem(position)
        holder.binding.nameText.text = file.name
        FileBadge.bind(holder.binding.badgeText, file.name)
        holder.binding.infoText.text = "✓ В Избранном · ${UploadAdapter.formatSize(file.size)}"
    }

    private object Diff : DiffUtil.ItemCallback<CloudFile>() {
        override fun areItemsTheSame(a: CloudFile, b: CloudFile) =
            a.fileId == b.fileId && a.messageId == b.messageId

        override fun areContentsTheSame(a: CloudFile, b: CloudFile) = a == b
    }
}
