package com.example.videocompressor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import java.util.Calendar
import java.util.TimeZone

/**
 * 画像の圧縮(WebP化)を担うエンジン。動画側の VideoCompressionEngine に対応する画像版。
 *
 * 処理の流れ:
 *   1) EXIF(向き・撮影日時・GPSなど)を読み取っておく
 *   2) 長辺が上限以下になるようデコード(サンプリング)+正確なリサイズ
 *   3) 向きをピクセル側に焼き込む(出力のOrientationは「通常」に統一)
 *   4) WebP(高品質)でエンコード
 *   5) EXIFを書き戻す(撮影日時・GPS・メーカー情報など。サムネイルは引き継がない)
 *
 * 「小さくならなかったら元を残す」判定は呼び出し側(Worker等)が行う。
 */
object ImageCompressionEngine {

    sealed class Result {
        data class Success(val outputFile: File, val width: Int, val height: Int) : Result()
        data class Failure(val message: String) : Result()
    }

    /** WebPエンコード品質(0-100)。視覚的な劣化がほぼ分からない高品質側に置く */
    const val DEFAULT_WEBP_QUALITY = 88

    /** 元画像の寸法(表示向き換算)とEXIF撮影日時 */
    data class SourceInfo(
        val displayWidth: Int,
        val displayHeight: Int,
        val exifTakenMs: Long?
    )

    /** 書き戻すEXIFタグ(文字列としてコピーできるもの)。日時・GPS・機種情報を中心に残す */
    private val COPY_TAGS = listOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_DATETIME_DIGITIZED,
        ExifInterface.TAG_OFFSET_TIME,
        ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        ExifInterface.TAG_OFFSET_TIME_DIGITIZED,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_SOFTWARE,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_WHITE_BALANCE,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_TIMESTAMP,
        ExifInterface.TAG_GPS_ALTITUDE,
        ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_PROCESSING_METHOD
    )

    /** 元画像のEXIFを入力ストリームから読む(読めない場合はnull) */
    private fun readExif(context: Context, uri: Uri): ExifInterface? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                ExifInterface(input)
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 元画像の表示寸法とEXIF撮影日時を取得する。取得できない場合はnull */
    fun readSourceInfo(context: Context, uri: Uri): SourceInfo? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            }
        } catch (e: Exception) {
            return null
        }
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return null

        val exif = readExif(context, uri)
        val orientation = exif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
        ) ?: ExifInterface.ORIENTATION_NORMAL
        val swapped = orientation == ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == ExifInterface.ORIENTATION_TRANSVERSE
        val takenMs = exif?.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?.let { parseExifDateTime(it) }
            ?: exif?.getAttribute(ExifInterface.TAG_DATETIME)?.let { parseExifDateTime(it) }

        return SourceInfo(
            displayWidth = if (swapped) rawH else rawW,
            displayHeight = if (swapped) rawW else rawH,
            exifTakenMs = takenMs
        )
    }

    /** EXIF形式の日時文字列("yyyy:MM:dd HH:mm:ss")をローカル時刻としてミリ秒に変換する */
    fun parseExifDateTime(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        val match = Regex("(\\d{4})\\D(\\d{2})\\D(\\d{2})\\D(\\d{2})\\D(\\d{2})\\D(\\d{2})")
            .find(value.trim()) ?: return null
        return try {
            val calendar = Calendar.getInstance(TimeZone.getDefault())
            calendar.clear()
            calendar.set(
                match.groupValues[1].toInt(),
                match.groupValues[2].toInt() - 1,
                match.groupValues[3].toInt(),
                match.groupValues[4].toInt(),
                match.groupValues[5].toInt(),
                match.groupValues[6].toInt()
            )
            val ms = calendar.timeInMillis
            val minPlausible = Calendar.getInstance().apply {
                clear()
                set(2000, 0, 1)
            }.timeInMillis
            val maxPlausible = System.currentTimeMillis() + 2L * 24 * 60 * 60 * 1000
            if (ms in minPlausible..maxPlausible) ms else null
        } catch (e: Exception) {
            null
        }
    }

    /** EXIFの向きをピクセルへ適用するための変換行列(通常表示ならnull) */
    private fun orientationMatrix(orientation: Int): Matrix? {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            else -> return null
        }
        return matrix
    }

    /**
     * 画像をWebPへ圧縮する。
     * [maxLongEdgePx] が0以下の場合はリサイズせず、元の解像度のまま再エンコードする。
     * この関数はブロッキング処理なので、呼び出し側でバックグラウンドスレッドから呼ぶこと。
     */
    fun compressToWebP(
        context: Context,
        inputUri: Uri,
        outputFile: File,
        maxLongEdgePx: Int,
        quality: Int = DEFAULT_WEBP_QUALITY
    ): Result {
        // 1) EXIFと寸法
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            context.contentResolver.openInputStream(inputUri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            }
        } catch (e: Exception) {
            return Result.Failure("画像の読み取りに失敗しました: ${e.message}")
        }
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) {
            return Result.Failure("画像のサイズを取得できませんでした")
        }

        val exif = readExif(context, inputUri)
        val orientation = exif?.getAttributeInt(
            ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
        ) ?: ExifInterface.ORIENTATION_NORMAL

        // 2) デコード(長辺が目標の2倍未満になる最大のサンプリング)
        val rawLong = maxOf(rawW, rawH)
        val targetLong = if (maxLongEdgePx > 0) minOf(rawLong, maxLongEdgePx) else rawLong
        var sampleSize = 1
        while (rawLong / (sampleSize * 2) >= targetLong && sampleSize < 64) {
            sampleSize *= 2
        }

        var bitmap: Bitmap? = null
        var oriented: Bitmap? = null
        var scaled: Bitmap? = null
        try {
            val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            bitmap = try {
                context.contentResolver.openInputStream(inputUri)?.use { input ->
                    BitmapFactory.decodeStream(input, null, decodeOptions)
                }
            } catch (e: Exception) {
                null
            } ?: return Result.Failure("画像をデコードできませんでした")

            // 3) 向きを焼き込む
            val matrix = orientationMatrix(orientation)
            oriented = if (matrix != null) {
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            } else {
                bitmap
            }

            // 4) 長辺を上限に合わせて正確にリサイズ(拡大はしない)
            val currentLong = maxOf(oriented.width, oriented.height)
            scaled = if (currentLong > targetLong) {
                val scale = targetLong.toFloat() / currentLong.toFloat()
                val newW = (oriented.width * scale).toInt().coerceAtLeast(1)
                val newH = (oriented.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(oriented, newW, newH, true)
            } else {
                oriented
            }

            // 5) WebPでエンコード
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                @Suppress("DEPRECATION")
                Bitmap.CompressFormat.WEBP
            }
            val encoded = try {
                FileOutputStream(outputFile).use { out ->
                    scaled.compress(format, quality.coerceIn(1, 100), out)
                }
            } catch (e: Exception) {
                false
            }
            if (!encoded || !outputFile.exists() || outputFile.length() <= 0L) {
                return Result.Failure("WebPへの変換に失敗しました")
            }

            // 6) EXIFの書き戻し(失敗しても画像本体は有効なので処理は続行する)
            writeBackExif(exif, outputFile, scaled.width, scaled.height)

            return Result.Success(outputFile, scaled.width, scaled.height)
        } catch (e: OutOfMemoryError) {
            return Result.Failure("メモリ不足で画像を処理できませんでした")
        } finally {
            if (scaled != null && scaled !== oriented && scaled !== bitmap) scaled.recycle()
            if (oriented != null && oriented !== bitmap) oriented.recycle()
            bitmap?.recycle()
        }
    }

    /** 元のEXIFから必要なタグだけを出力ファイルへ書き戻す(サムネイルは引き継がない) */
    private fun writeBackExif(source: ExifInterface?, outputFile: File, width: Int, height: Int) {
        try {
            val out = ExifInterface(outputFile.absolutePath)
            if (source != null) {
                for (tag in COPY_TAGS) {
                    val value = source.getAttribute(tag)
                    if (value != null) out.setAttribute(tag, value)
                }
                try {
                    source.getLatLong()?.let { latLong ->
                        out.setLatLong(latLong[0], latLong[1])
                    }
                } catch (e: Exception) {
                    // GPSが書き戻せなくても致命的ではない
                }
            }
            out.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            out.setAttribute(ExifInterface.TAG_PIXEL_X_DIMENSION, width.toString())
            out.setAttribute(ExifInterface.TAG_PIXEL_Y_DIMENSION, height.toString())
            out.saveAttributes()
        } catch (e: Exception) {
            // EXIFを書けなかった場合も、画像自体は有効なWebPとして使える
        }
    }

    /** 出力ファイルが実際にデコード可能な画像かどうか(寸法だけ確認する) */
    fun isDecodableImage(file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            options.outWidth > 0 && options.outHeight > 0
        } catch (e: Exception) {
            false
        }
    }
}
