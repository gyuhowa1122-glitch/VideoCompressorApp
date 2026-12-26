package com.example.videocompressor

import android.net.Uri
import java.io.File

enum class BatchStatus { WAITING, COMPRESSING, DONE, FAILED }

/** 一括圧縮キュー内の1件の動画/画像の状態を保持する。 */
data class BatchVideoItem(
    val uri: Uri,
    var displayName: String,
    var originalSizeBytes: Long = 0L,
    var width: Int = 0,
    var height: Int = 0,
    var bitrateBps: Int = 0,
    var status: BatchStatus = BatchStatus.WAITING,
    var progress: Int = 0,
    var compressedSizeBytes: Long = 0L,
    var savedFile: File? = null,
    var errorMessage: String? = null,
    /** 画像の場合はWebP変換経路を使う */
    val isImage: Boolean = false
)
