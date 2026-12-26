package com.example.videocompressor

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.videocompressor.databinding.ActivityHistoryBinding
import java.io.File

/**
 * 過去に「ダウンロード」（共有ストレージへの保存）が完了した圧縮動画の一覧を表示する画面。
 * 各エントリから直接SNS共有したり、履歴から削除したりできる。
 * （履歴を削除しても実ファイル自体は端末に残ったままになる）
 */
class HistoryActivity : AppCompatActivity() {

    private lateinit var binding: ActivityHistoryBinding
    private lateinit var adapter: HistoryAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityHistoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // レイアウトXMLのapp:navigationIcon属性がAAPTリンクで解決できない
        // 環境があったため、同じ設定をコード側で行う
        binding.toolbarHistory.navigationIcon =
            androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
        binding.toolbarHistory.setNavigationOnClickListener { finish() }

        val entries = HistoryStore.loadAll(this).toMutableList()
        adapter = HistoryAdapter(
            entries = entries,
            onShare = { entry -> shareEntry(entry) },
            onDelete = { entry, position ->
                HistoryStore.remove(this, entry)
                adapter.removeAt(position)
                updateEmptyState()
            }
        )
        binding.rvHistory.layoutManager = LinearLayoutManager(this)
        binding.rvHistory.adapter = adapter
        updateEmptyState(entries.size)
    }

    private fun updateEmptyState(count: Int = adapter.itemCount) {
        binding.tvHistoryEmpty.visibility =
            if (count == 0) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun shareEntry(entry: HistoryEntry) {
      try {
        // [FIX] 自動軽量化で作ったファイルは絶対パスを保持できない(スコープドストレージ)ため、
        // Fileで存在チェックすると必ず「ファイルが見つかりません」になっていた。
        // 保存時に得た content:// URI を保持しておいたので、そちらを優先して共有する。
        val savedUri = entry.contentUriString?.let { Uri.parse(it) }
        if (savedUri != null && isUriReadable(savedUri)) {
            shareUri(savedUri, mimeTypeFor(entry))
            return
        }

        val file = File(entry.filePath)
        if (!file.exists()) {
            Toast.makeText(this, "ファイルが見つかりません（削除された可能性があります）", Toast.LENGTH_LONG).show()
            return
        }
        shareUri(
            FileProvider.getUriForFile(
                this,
                "${applicationContext.packageName}.fileprovider",
                file
            ),
            mimeTypeFor(entry)
        )
    }

      } catch (e: Exception) { android.util.Log.e("VideoCompressor","shareEntry failed",e); Toast.makeText(this,"共有に失敗しました",Toast.LENGTH_SHORT).show() }
    }

    private fun shareUri(contentUri: Uri, mimeType: String) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(Intent.createChooser(shareIntent, "共有"))
    }

    private fun mimeTypeFor(entry: HistoryEntry): String =
        if (entry.fileName.substringAfterLast('.', "").equals("zip", ignoreCase = true)) {
            "application/zip"
        } else {
            "video/mp4"
        }

    private fun isUriReadable(uri: Uri): Boolean {
        return try {
            contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
        } catch (e: Exception) {
            false
        }
    }
}
