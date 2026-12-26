package com.example.videocompressor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * 自動軽量化(バックグラウンド圧縮)に関する通知チャンネル・通知の生成をまとめたヘルパー。
 * - PROGRESS_CHANNEL_ID: 実行中に表示し続けるフォアグラウンドサービス通知
 * - RESULT_CHANNEL_ID: 完了時に一度だけ表示する結果通知
 */
object NotificationHelper {
    const val PROGRESS_CHANNEL_ID = "auto_compress_progress"
    const val RESULT_CHANNEL_ID = "auto_compress_result"
    const val PROGRESS_NOTIFICATION_ID = 1001
    const val RESULT_NOTIFICATION_ID = 1002

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        if (manager.getNotificationChannel(PROGRESS_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    PROGRESS_CHANNEL_ID,
                    "自動軽量化の実行中",
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = "夜間などバックグラウンドで動画を自動圧縮している間に表示されます"
                }
            )
        }
        if (manager.getNotificationChannel(RESULT_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    RESULT_CHANNEL_ID,
                    "自動軽量化の結果",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "自動圧縮が完了したときの結果を通知します"
                }
            )
        }
    }

    fun buildProgressNotification(context: Context, contentText: String): Notification {
        ensureChannels(context)
        return NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setContentTitle("動画を自動で軽量化しています")
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_history)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(0, "中断", stopPendingIntent(context))
            .build()
    }

    /** 自動軽量化の実行中通知に付ける「中断」ボタンの遷移先（フラグを立てるだけのレシーバー） */
    private fun stopPendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, AutoCompressStopReceiver::class.java)
            .setAction(AutoCompressStopReceiver.ACTION_STOP)
        return PendingIntent.getBroadcast(
            context, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /**
     * MainActivity上での単体圧縮・一括圧縮の実行中に表示する進捗通知。
     * アプリを離れたり画面をロックしたりしても、圧縮がどこまで進んでいるか確認できるようにする。
     */
    fun showCompressionProgressNotification(
        context: Context,
        title: String,
        contentText: String,
        progressPercent: Int,
        showStopAction: Boolean = false
    ) {
        ensureChannels(context)
        val clampedPercent = progressPercent.coerceIn(0, 100)
        val textWithPercent = "$contentText - $clampedPercent%"
        val builder = NotificationCompat.Builder(context, PROGRESS_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(textWithPercent)
            .setStyle(NotificationCompat.BigTextStyle().bigText(textWithPercent))
            .setSmallIcon(R.drawable.ic_history)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, clampedPercent, false)
        // 自動軽量化の実行中だけ「中断」ボタンを付ける（手動圧縮の進捗通知には付けない）
        if (showStopAction) {
            builder.addAction(0, "中断", stopPendingIntent(context))
        }
        val notification = builder.build()

        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            manager?.notify(PROGRESS_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS権限が許可されていない場合は通知をスキップする
        }
    }

    /** 単体/一括圧縮の進捗通知を消す（完了・失敗・キャンセル時に呼ぶ）。 */
    fun cancelCompressionProgressNotification(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager?.cancel(PROGRESS_NOTIFICATION_ID)
    }

    fun showResultNotification(context: Context, title: String, message: String) {
        ensureChannels(context)
        val notification = NotificationCompat.Builder(context, RESULT_CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setSmallIcon(R.drawable.ic_history)
            .setAutoCancel(true)
            .build()

        val manager = context.getSystemService(NotificationManager::class.java)
        try {
            manager?.notify(RESULT_NOTIFICATION_ID, notification)
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS権限が許可されていない場合は通知をスキップする
        }
    }
}
