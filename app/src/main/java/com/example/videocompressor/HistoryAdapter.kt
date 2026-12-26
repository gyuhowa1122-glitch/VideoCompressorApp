package com.example.videocompressor

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HistoryAdapter(
    private val entries: MutableList<HistoryEntry>,
    private val onShare: (HistoryEntry) -> Unit,
    private val onDelete: (HistoryEntry, Int) -> Unit
) : RecyclerView.Adapter<HistoryAdapter.ViewHolder>() {

    class ViewHolder(view: android.view.View) : RecyclerView.ViewHolder(view) {
        val tvFileName: android.widget.TextView = view.findViewById(R.id.tvHistoryFileName)
        val tvSize: android.widget.TextView = view.findViewById(R.id.tvHistorySize)
        val tvMeta: android.widget.TextView = view.findViewById(R.id.tvHistoryMeta)
        val btnShare: com.google.android.material.button.MaterialButton =
            view.findViewById(R.id.btnHistoryShare)
        val btnDelete: com.google.android.material.button.MaterialButton =
            view.findViewById(R.id.btnHistoryDelete)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_history, parent, false)
        return ViewHolder(view)
    }

    override fun getItemCount(): Int = entries.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val entry = entries[position]
        holder.tvFileName.text = entry.fileName

        val savedPercent = if (entry.originalSizeBytes > 0) {
            ((entry.originalSizeBytes - entry.compressedSizeBytes).toDouble() /
                entry.originalSizeBytes.toDouble() * 100.0)
        } else 0.0
        holder.tvSize.text = "${formatSize(entry.originalSizeBytes)} ➔ " +
            "${formatSize(entry.compressedSizeBytes)}（" +
            "${String.format(Locale.getDefault(), "%.1f", savedPercent)}%カット）"

        val dateStr = SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.getDefault())
            .format(Date(entry.timestampMs))
        holder.tvMeta.text = "${entry.resolutionLabel} ・ ${entry.qualityLabel} ・ $dateStr"

        holder.btnShare.setOnClickListener { onShare(entry) }
        holder.btnDelete.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                onDelete(entry, pos)
            }
        }
    }

    fun removeAt(position: Int) {
        if (position < 0 || position >= entries.size) return
        entries.removeAt(position)
        notifyItemRemoved(position)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024.0) {
            String.format(Locale.getDefault(), "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.getDefault(), "%.2f MB", mb)
        }
    }
}
