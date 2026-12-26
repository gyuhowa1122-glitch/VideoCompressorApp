package com.example.videocompressor

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import java.util.Locale

class BatchVideoAdapter(
    private val items: List<BatchVideoItem>,
    private val onShare: (BatchVideoItem) -> Unit
) : RecyclerView.Adapter<BatchVideoAdapter.ViewHolder>() {

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvFileName: TextView = view.findViewById(R.id.tvBatchFileName)
        val tvStatus: TextView = view.findViewById(R.id.tvBatchStatus)
        val progressBar: ProgressBar = view.findViewById(R.id.pbBatchItem)
        val btnShare: MaterialButton = view.findViewById(R.id.btnBatchItemShare)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_batch_video, parent, false)
        return ViewHolder(view)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = items[position]
        holder.tvFileName.text = item.displayName

        holder.tvStatus.text = when (item.status) {
            BatchStatus.WAITING -> "待機中"
            BatchStatus.COMPRESSING -> "圧縮中... ${item.progress}%"
            BatchStatus.DONE -> {
                val savedPercent = if (item.originalSizeBytes > 0) {
                    ((item.originalSizeBytes - item.compressedSizeBytes).toDouble() /
                        item.originalSizeBytes.toDouble() * 100.0)
                } else 0.0
                "完了 ・ ${String.format(Locale.getDefault(), "%.1f", savedPercent)}%カット"
            }
            BatchStatus.FAILED -> "失敗: ${item.errorMessage ?: "不明なエラー"}"
        }

        holder.progressBar.visibility =
            if (item.status == BatchStatus.COMPRESSING) View.VISIBLE else View.GONE
        holder.progressBar.progress = item.progress

        holder.btnShare.visibility =
            if (item.status == BatchStatus.DONE) View.VISIBLE else View.GONE
        holder.btnShare.setOnClickListener { onShare(item) }
    }

    fun updateItem(position: Int) {
        notifyItemChanged(position)
    }
}
