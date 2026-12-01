package com.omniplay.player

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

class MediaAdapter(
    private val onClick: (Entry, Int) -> Unit,
    private val onLongClick: (Entry) -> Unit,
) : RecyclerView.Adapter<MediaAdapter.Holder>() {

    var entries: List<Entry> = emptyList()
        private set

    /** Grid cards (videos) vs. compact rows (music / folders). */
    var gridMode = true

    /** Locations ticked in selection mode; null when not selecting. */
    var selection: Set<String>? = null

    fun submit(list: List<Entry>, grid: Boolean) {
        entries = list
        gridMode = grid
        @Suppress("NotifyDataSetChanged")
        notifyDataSetChanged()
    }

    override fun getItemCount() = entries.size

    override fun getItemViewType(position: Int) = if (gridMode) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val layout = if (viewType == 0) R.layout.item_video_grid else R.layout.item_row
        return Holder(LayoutInflater.from(parent.context).inflate(layout, parent, false))
    }

    override fun onBindViewHolder(h: Holder, position: Int) {
        val entry = entries[position]
        val ctx = h.itemView.context
        h.itemView.setOnClickListener { onClick(entry, h.bindingAdapterPosition) }
        h.itemView.setOnLongClickListener { onLongClick(entry); true }
        // TV remote: grow the focused card slightly so it's obvious where you are.
        h.itemView.setOnFocusChangeListener { v, focused ->
            val scale = if (focused && gridMode) 1.05f else 1f
            v.animate().scaleX(scale).scaleY(scale).setDuration(120).start()
            v.translationZ = if (focused) 8f else 0f
        }

        when (entry) {
            is Entry.Folder -> {
                h.subtitle.tag = null
                h.title.text = entry.name
                val videos = entry.items.count { it.isVideo }
                val audio = entry.items.size - videos
                h.subtitle.text = listOfNotNull(
                    if (videos > 0) "$videos video${if (videos > 1) "s" else ""}" else null,
                    if (audio > 0) "$audio track${if (audio > 1) "s" else ""}" else null,
                ).joinToString(" · ") + "  ·  " + entry.path
                h.duration.text = formatSize(entry.items.sumOf { it.size })
                h.thumb.setImageDrawable(null)
                h.thumb.tag = null
                h.placeholder.setImageResource(R.drawable.ic_folder)
                h.placeholder.visibility = View.VISIBLE
                h.progress?.visibility = View.GONE
                h.favBadge?.visibility = View.GONE
                h.newBadge?.visibility = View.GONE
                h.check?.visibility = View.GONE
                h.setSelected(false)
            }
            is Entry.Media -> {
                val item = entry.item
                h.favBadge?.visibility = if (Favorites.contains(ctx, item.location)) View.VISIBLE else View.GONE
                val sel = selection
                val checked = sel != null && item.location in sel
                h.check?.let { c ->
                    c.visibility = if (sel != null) View.VISIBLE else View.GONE
                    c.setImageResource(if (checked) R.drawable.ic_check_circle else R.drawable.ic_circle_outline)
                    c.imageTintList = android.content.res.ColorStateList.valueOf(
                        if (checked) ctx.accentColor() else 0xFFFFFFFF.toInt()
                    )
                }
                h.setSelected(checked)
                h.newBadge?.visibility = if (sel == null && NewMedia.isNew(ctx, item)) View.VISIBLE else View.GONE
                h.title.text = item.title
                h.duration.text = if (item.durationMs > 0) formatTime(item.durationMs) else ""
                h.duration.visibility = if (item.durationMs > 0) View.VISIBLE else View.GONE
                h.subtitle.tag = item.location
                h.subtitle.text = if (item.isVideo) {
                    val fps = VideoInfo.cachedFps(ctx, item)
                    if (fps == null) VideoInfo.loadFps(ctx, item) {
                        // Fill in the frame rate when it arrives, if this row still shows the same item.
                        if (h.subtitle.tag == item.location) h.subtitle.text = videoDetails(item, it)
                    }
                    videoDetails(item, fps ?: 0f)
                } else {
                    listOf(item.artist, item.album).filter { it.isNotBlank() }.joinToString(" · ")
                        .ifBlank { item.folderName }
                }
                h.placeholder.setImageResource(if (item.isVideo) R.drawable.ic_movie else R.drawable.ic_music)
                ThumbnailLoader.load(h.thumb, item.location, item.contentUri, item.isVideo, h.placeholder)

                h.progress?.let { bar ->
                    val p = PlaybackStore.progress(ctx, item.location)
                    if (p > 0f) {
                        bar.visibility = View.VISIBLE
                        bar.progress = (p * 1000).toInt()
                    } else bar.visibility = View.GONE
                }
            }
        }
    }

    /** "1080p · 30 fps · 21.8 MB · Folder" */
    private fun videoDetails(item: MediaItem, fps: Float) =
        listOf(
            resolutionLabel(item.width, item.height),
            if (fps > 0f) VideoInfo.format(fps) else "",
            formatSize(item.size),
            item.folderName,
        ).filter { it.isNotBlank() }.joinToString(" · ")

    class Holder(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val placeholder: ImageView = v.findViewById(R.id.placeholder)
        val title: TextView = v.findViewById(R.id.title)
        val subtitle: TextView = v.findViewById(R.id.subtitle)
        val duration: TextView = v.findViewById(R.id.duration)
        val progress: ProgressBar? = v.findViewById(R.id.progress)
        val favBadge: ImageView? = v.findViewById(R.id.fav_badge)
        val newBadge: View? = v.findViewById(R.id.new_badge)
        val check: ImageView? = v.findViewById(R.id.check)
        private val defaultStroke = (v as? com.google.android.material.card.MaterialCardView)?.strokeColorStateList

        /** Selected cards get an accent outline; selected rows a tinted background. */
        fun setSelected(selected: Boolean) {
            val card = itemView as? com.google.android.material.card.MaterialCardView
            if (card != null) {
                if (selected) card.setStrokeColor(android.content.res.ColorStateList.valueOf(itemView.context.accentColor()))
                else defaultStroke?.let { card.setStrokeColor(it) }
            } else {
                itemView.foreground = if (selected) android.graphics.drawable.ColorDrawable(
                    (itemView.context.accentColor() and 0x00FFFFFF) or 0x33000000
                ) else null
            }
        }
    }
}
