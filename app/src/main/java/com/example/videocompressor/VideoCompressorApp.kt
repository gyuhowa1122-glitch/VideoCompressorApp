package com.example.videocompressor

import android.app.Application
import com.google.android.material.color.DynamicColors

/**
 * Android 12 (API 31) 以降では、壁紙から抽出した色（Material You）を
 * アプリのMaterial3テーマに自動で適用する。非対応端末では
 * themes.xml で定義した固定のパープル系カラーにフォールバックする。
 */
class VideoCompressorApp : Application() {
    override fun onCreate() {
        super.onCreate()
        DynamicColors.applyToActivitiesIfAvailable(this)
        // 端末再起動やアプリ更新後も、保存済みの自動軽量化設定と
        // WorkManagerの定期実行登録がずれないように毎起動時に同期する
        AutoCompressScheduler.reschedule(this)
        // 前回の異常終了時などに残った一時ファイルを掃除する(肥大化防止)
        cleanupStaleCache()
    }

    /** 圧縮中に残ったキャッシュファイル(1日以上経過したもの)を削除する */
    private fun cleanupStaleCache() {
        try {
            val cutoff = System.currentTimeMillis() - STALE_CACHE_AGE_MS
            val leftovers = cacheDir.listFiles() ?: return
            for (file in leftovers) {
                val name = file.name
                val isCompressTemp = name.startsWith("transformed_") ||
                    name.startsWith("batch_") || name.startsWith("auto_") ||
                    name.startsWith("compressed_videos_")
                if (isCompressTemp && file.lastModified() < cutoff) {
                    file.delete()
                }
            }
        } catch (e: Exception) {
            // 無視
        }
    }

    companion object {
        private const val STALE_CACHE_AGE_MS = 24L * 60L * 60L * 1000L // 24時間
    }
}
