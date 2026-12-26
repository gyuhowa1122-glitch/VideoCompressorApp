package com.example.videocompressor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * 自動軽量化の実行中通知にある「中断」ボタンの受け口。
 * 中断フラグを立てるだけにし、実際の終了は Worker がメディアの区切りで行う
 * （処理中のメディアは最後まで終わらせる）。
 */
class AutoCompressStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP) return
        SettingsStore.setAutoStopRequested(context)
        Toast.makeText(
            context,
            "自動軽量化を中断します（処理中のメディアが終わったら終了します）",
            Toast.LENGTH_LONG
        ).show()
    }

    companion object {
        const val ACTION_STOP = "com.example.videocompressor.ACTION_AUTO_COMPRESS_STOP"
    }
}
