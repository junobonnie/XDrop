package com.xdrop.downloader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xdrop.downloader.R
import com.xdrop.downloader.core.ThumbnailLoader
import com.xdrop.downloader.data.DownloadStatus
import com.xdrop.downloader.data.DownloadTask
import com.xdrop.downloader.data.MediaKind
import com.xdrop.downloader.databinding.ItemDownloadTaskBinding

class TaskAdapter(
    private val onClickItem: (DownloadTask) -> Unit
) : ListAdapter<DownloadTask, TaskAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemDownloadTaskBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val b: ItemDownloadTaskBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(task: DownloadTask) {
            val ctx = b.root.context
            b.tvFileName.text = task.media.fileName
            b.tvMeta.text = "@${task.media.username} · ${task.media.kind.label} · ${task.media.qualityLabel}"

            val statusText = when (task.status) {
                DownloadStatus.DOWNLOADING -> if (task.progress > 0) "${task.progress}%" else "받는 중"
                else -> task.status.label
            }
            val statusColor = when (task.status) {
                DownloadStatus.COMPLETED -> R.color.accent_green
                DownloadStatus.SKIPPED -> R.color.text_secondary
                DownloadStatus.FAILED, DownloadStatus.CANCELLED -> R.color.accent_red
                DownloadStatus.DOWNLOADING, DownloadStatus.RESOLVING -> R.color.accent_blue
                DownloadStatus.QUEUED -> R.color.text_tertiary
            }
            b.tvStatus.text = statusText
            b.tvStatus.setTextColor(ContextCompat.getColor(ctx, statusColor))

            b.itemProgress.visibility =
                if (task.status == DownloadStatus.DOWNLOADING) View.VISIBLE else View.GONE
            if (task.status == DownloadStatus.DOWNLOADING) {
                b.itemProgress.isIndeterminate = task.totalBytes <= 0L
                if (!b.itemProgress.isIndeterminate) b.itemProgress.progress = task.progress
            }

            if (!task.errorMessage.isNullOrBlank() &&
                (task.status == DownloadStatus.FAILED || task.status == DownloadStatus.COMPLETED)
            ) {
                b.tvError.visibility = View.VISIBLE
                b.tvError.text = task.errorMessage
                val isWarning = task.needsLogin || task.status == DownloadStatus.COMPLETED
                b.tvError.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isWarning) R.color.accent_amber else R.color.accent_red
                    )
                )
            } else {
                b.tvError.visibility = View.GONE
            }

            val isVideo = task.media.kind != MediaKind.IMAGE
            b.ivThumb.setPadding(
                (14 * ctx.resources.displayMetrics.density).toInt(),
                (14 * ctx.resources.displayMetrics.density).toInt(),
                (14 * ctx.resources.displayMetrics.density).toInt(),
                (14 * ctx.resources.displayMetrics.density).toInt()
            )
            b.ivThumb.setImageResource(if (isVideo) R.drawable.ic_video else R.drawable.ic_image)

            if (!task.savedUri.isNullOrBlank() || !task.media.thumbnailUrl.isNullOrBlank()) {
                b.ivThumb.setPadding(0, 0, 0, 0)
                ThumbnailLoader.load(
                    context = ctx,
                    imageView = b.ivThumb,
                    savedUri = task.savedUri,
                    remoteUrl = task.media.thumbnailUrl,
                    isVideo = isVideo
                )
            }

            b.root.setOnClickListener { onClickItem(task) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<DownloadTask>() {
            override fun areItemsTheSame(oldItem: DownloadTask, newItem: DownloadTask): Boolean =
                oldItem.id == newItem.id

            override fun areContentsTheSame(oldItem: DownloadTask, newItem: DownloadTask): Boolean =
                oldItem == newItem
        }
    }
}
