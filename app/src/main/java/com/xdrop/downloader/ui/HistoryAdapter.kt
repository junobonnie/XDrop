package com.xdrop.downloader.ui

import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xdrop.downloader.R
import com.xdrop.downloader.core.ThumbnailLoader
import com.xdrop.downloader.data.HistoryEntry
import com.xdrop.downloader.data.MediaKind
import com.xdrop.downloader.databinding.ItemHistoryBinding
import java.util.Locale

class HistoryAdapter(
    private val onClickItem: (HistoryEntry) -> Unit
) : ListAdapter<HistoryEntry, HistoryAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemHistoryBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val b: ItemHistoryBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(entry: HistoryEntry) {
            val ctx = b.root.context
            b.tvHistName.text = entry.fileName
            val sizeStr = formatSize(entry.sizeBytes)
            b.tvHistMeta.text = listOfNotNull(
                "@${entry.username}",
                entry.qualityLabel,
                sizeStr.ifBlank { null }
            ).joinToString(" · ")

            b.tvHistTime.text = DateUtils.getRelativeTimeSpanString(
                entry.timestamp,
                System.currentTimeMillis(),
                DateUtils.MINUTE_IN_MILLIS
            )
            b.tvHistKind.text = entry.kind.label

            val isVideo = entry.kind != MediaKind.IMAGE
            b.ivHistThumb.setImageResource(if (isVideo) R.drawable.ic_video else R.drawable.ic_image)
            b.ivHistThumb.setPadding(0, 0, 0, 0)
            ThumbnailLoader.load(
                context = ctx,
                imageView = b.ivHistThumb,
                savedUri = entry.savedUri,
                remoteUrl = entry.thumbnailUrl,
                isVideo = isVideo
            )

            b.root.setOnClickListener { onClickItem(entry) }
        }

        private fun formatSize(bytes: Long): String {
            if (bytes <= 0L) return ""
            return when {
                bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
                bytes >= 1024 -> String.format(Locale.US, "%.0fKB", bytes / 1024.0)
                else -> "${bytes}B"
            }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<HistoryEntry>() {
            override fun areItemsTheSame(oldItem: HistoryEntry, newItem: HistoryEntry): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: HistoryEntry, newItem: HistoryEntry): Boolean =
                oldItem == newItem
        }
    }
}
