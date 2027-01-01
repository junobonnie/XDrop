package com.xdrop.downloader.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.xdrop.downloader.R
import com.xdrop.downloader.core.MediaStoreSaver
import com.xdrop.downloader.core.ThumbnailLoader
import com.xdrop.downloader.databinding.ItemGalleryAlbumBinding

class GalleryAlbumAdapter(
    private val albums: List<MediaStoreSaver.GalleryAlbum>,
    private val selectedPath: String,
    private val onSelect: (MediaStoreSaver.GalleryAlbum) -> Unit
) : RecyclerView.Adapter<GalleryAlbumAdapter.VH>() {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemGalleryAlbumBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun getItemCount(): Int = albums.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(albums[position])
    }

    inner class VH(private val b: ItemGalleryAlbumBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(album: MediaStoreSaver.GalleryAlbum) {
            val ctx = b.root.context
            b.tvAlbumName.text = album.name
            b.tvAlbumMeta.text = "${album.count} · ${album.relativePath}"

            val isSelected = selectedPath.isNotBlank() &&
                album.relativePath.equals(selectedPath, ignoreCase = true)
            b.albumCard.strokeColor = ContextCompat.getColor(
                ctx,
                if (isSelected) R.color.accent_blue else R.color.border_subtle
            )
            b.albumCard.strokeWidth = (if (isSelected) 2 else 1) *
                ctx.resources.displayMetrics.density.toInt().coerceAtLeast(1)

            b.ivVideoBadge.visibility = if (album.coverIsVideo) View.VISIBLE else View.GONE

            if (!album.coverUri.isNullOrBlank()) {
                b.ivAlbumCover.setPadding(0, 0, 0, 0)
                b.ivAlbumCover.setImageResource(
                    if (album.coverIsVideo) R.drawable.ic_video else R.drawable.ic_image
                )
                ThumbnailLoader.load(
                    context = ctx,
                    imageView = b.ivAlbumCover,
                    savedUri = album.coverUri,
                    remoteUrl = null,
                    isVideo = album.coverIsVideo,
                    sizePx = 360
                )
            } else {
                val pad = (28 * ctx.resources.displayMetrics.density).toInt()
                b.ivAlbumCover.setPadding(pad, pad, pad, pad)
                b.ivAlbumCover.setImageResource(R.drawable.ic_image)
            }

            b.albumCard.setOnClickListener { onSelect(album) }
        }
    }
}
