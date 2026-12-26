package com.example.videocompressor

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Codec
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * 単体圧縮・一括圧縮・自動軽量化(バックグラウンド)のすべてから利用する、
 * Media3 Transformerでの圧縮処理そのものを共通化したヘルパー。
 *
 * Transformerはコールバックを呼び出し元スレッドのLooperで実行するため、
 * (WorkManagerのバックグラウンドスレッドなどLooperを持たないスレッドから
 * 呼ばれた場合でも動作するように) 内部でメインスレッドに切り替えて実行する。
 */
object VideoCompressionEngine {

    sealed class Result {
        data class Success(val outputFile: File) : Result()
        data class Failure(val message: String) : Result()
    }

    /**
     * 元動画の実効解像度(回転メタデータ込み)を読む。
     * 縦持ち動画(METADATA_KEY_VIDEO_ROTATION=90/270)は表示上の幅高さが入れ替わるため、
     * ここを入れ替えないとアスペクト比の計算や目標解像度が壊れる。
     */
    private fun readSourceDimensions(context: Context, inputUri: Uri): Pair<Int, Int>? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, inputUri)
            val width = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH
            )?.toIntOrNull() ?: return null
            val height = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT
            )?.toIntOrNull() ?: return null
            val rotation = retriever.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            if (width <= 0 || height <= 0) return null
            if (rotation == 90 || rotation == 270) height to width else width to height
        } catch (e: Exception) {
            null
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // 無視
            }
        }
    }

    /**
     * 元動画(sizeW x sizeH)を拡大せず、目標ボックス(boxW x boxH)内に収める。
     * 戻り値はエンコーダ要件を満たすよう 2で割り切れるサイズに丸める。
     */
    private fun fitEvenSizeWithin(sizeW: Int, sizeH: Int, boxW: Int, boxH: Int): Pair<Int, Int>? {
        if (sizeW <= 0 || sizeH <= 0 || boxW <= 0 || boxH <= 0) return null
        val scale = minOf(boxW.toFloat() / sizeW, boxH.toFloat() / sizeH, 1f)
        val width = (sizeW * scale).toInt().let { it - (it % 2) }
        val height = (sizeH * scale).toInt().let { it - (it % 2) }
        if (width < 16 || height < 16) return null
        return width to height
    }

    suspend fun compress(
        context: Context,
        inputUri: Uri,
        outputFile: File,
        targetWidthHeight: Pair<Int, Int>?,
        targetBitrateBps: Int,
        trimStartMs: Long = 0L,
        trimEndMs: Long = 0L,
        videoMimeType: String = MimeTypes.VIDEO_H264,
        audioBitrateBps: Int = DEFAULT_AUDIO_BITRATE_BPS,
        removeAudio: Boolean = false,
        strictBitrate: Boolean = false,
        onProgress: ((Int) -> Unit)? = null
    ): Result {
        val firstAttempt = compressOnce(
            context, inputUri, outputFile, targetWidthHeight, targetBitrateBps,
            trimStartMs, trimEndMs, videoMimeType, audioBitrateBps, removeAudio,
            strictBitrate, onProgress
        )
        // [FIX] HEVC指定が端末の非対応やコーデックエラーで失敗した場合は、
        // H.264(互換性最高)で1回だけ自動フォールバックして再試行する。
        // 失敗した出力ファイルは残さないよう破棄してからやり直す。
        if (firstAttempt is Result.Failure && videoMimeType == MimeTypes.VIDEO_H265) {
            try {
                outputFile.delete()
            } catch (e: Exception) {
                // 無視
            }
            return compressOnce(
                context, inputUri, outputFile, targetWidthHeight, targetBitrateBps,
                trimStartMs, trimEndMs, MimeTypes.VIDEO_H264,
                audioBitrateBps, removeAudio, strictBitrate, onProgress
            )
        }
        return firstAttempt
    }

    private suspend fun compressOnce(
        context: Context,
        inputUri: Uri,
        outputFile: File,
        targetWidthHeight: Pair<Int, Int>?,
        targetBitrateBps: Int,
        trimStartMs: Long,
        trimEndMs: Long,
        videoMimeType: String,
        audioBitrateBps: Int,
        removeAudio: Boolean,
        strictBitrate: Boolean,
        onProgress: ((Int) -> Unit)?
    ): Result = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            var progressHandler: Handler? = null
            var progressRunnable: Runnable? = null

            fun stopProgressPolling() {
                progressRunnable?.let { progressHandler?.removeCallbacks(it) }
                progressHandler = null
                progressRunnable = null
            }

            try {
                val mediaItemBuilder = MediaItem.Builder().setUri(inputUri)
                if (trimEndMs > trimStartMs && trimStartMs >= 0L) {
                    mediaItemBuilder.setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(trimStartMs)
                            .setEndPositionMs(trimEndMs)
                            .build()
                    )
                }

                val editedMediaItemBuilder = EditedMediaItem.Builder(mediaItemBuilder.build())
                if (targetWidthHeight != null) {
                    // [FIX] 従来は指定された(幅,高さ)をそのまま出力解像度にしていたため、
                    // 元動画とアスペクト比が違うと(LAYOUT_SCALE_TO_FITにより)左右または
                    // 上下に黒帯(ピラー/レターボックス)が入っていた。
                    // 元動画のアスペクト比を保ったまま、指定サイズ内に収まる
                    // 2で割り切れる出力サイズを計算して使う。
                    val (boxWidth, boxHeight) = targetWidthHeight
                    val sourceSize = readSourceDimensions(context, inputUri)
                    val outputSize = sourceSize?.let { (sw, sh) ->
                        fitEvenSizeWithin(sw, sh, boxWidth, boxHeight)
                    } ?: (boxWidth to boxHeight)

                    val presentation = Presentation.createForWidthAndHeight(
                        outputSize.first, outputSize.second, Presentation.LAYOUT_SCALE_TO_FIT
                    )
                    editedMediaItemBuilder.setEffects(Effects(emptyList(), listOf(presentation)))
                }

                val encoderFactory = createEncoderFactory(
                    context, targetBitrateBps, audioBitrateBps,
                    enableFallback = !strictBitrate
                )

                val transformer = Transformer.Builder(context.applicationContext)
                    .setVideoMimeType(videoMimeType)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .setRemoveAudio(removeAudio)
                    .setEncoderFactory(encoderFactory)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            stopProgressPolling()
                            if (continuation.isActive) continuation.resume(Result.Success(outputFile))
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            stopProgressPolling()
                            if (continuation.isActive) {
                                continuation.resume(Result.Failure(exportException.message ?: "不明なエラー"))
                            }
                        }
                    })
                    .build()

                continuation.invokeOnCancellation {
                    stopProgressPolling()
                    try { transformer.cancel() } catch (e: Exception) { /* 無視 */ }
                }

                transformer.start(editedMediaItemBuilder.build(), outputFile.absolutePath)

                // 呼び出し元が進捗を必要とする場合(自動軽量化の通知更新など)のみポーリングする
                if (onProgress != null) {
                    val progressHolder = ProgressHolder()
                    val handler = Handler(Looper.getMainLooper())
                    val runnable = object : Runnable {
                        override fun run() {
                            val state = transformer.getProgress(progressHolder)
                            if (state != Transformer.PROGRESS_STATE_NOT_STARTED) {
                                onProgress(progressHolder.progress)
                            }
                            handler.postDelayed(this, 500)
                        }
                    }
                    progressHandler = handler
                    progressRunnable = runnable
                    handler.post(runnable)
                }
            } catch (e: Exception) {
                stopProgressPolling()
                if (continuation.isActive) continuation.resume(Result.Failure(e.message ?: "不明なエラー"))
            }
        }
    }

    /** DefaultEncoderFactory の音声ビットレート既定値 (128kbps) */
    const val DEFAULT_AUDIO_BITRATE_BPS = 128_000

    /**
     * 音声ビットレートを上書きするための EncoderFactory ラッパー。
     * DefaultEncoderFactory は「入力フォーマットにビットレートが無い場合のみ 128kbps を付ける」
     * 実装のため、事前にビットレートを設定した Format を渡せば希望値が使われる。
     */
    private class AudioBitrateEncoderFactory(
        private val delegate: Codec.EncoderFactory,
        private val audioBitrateBps: Int
    ) : Codec.EncoderFactory {
        override fun createForAudioEncoding(format: Format): Codec =
            delegate.createForAudioEncoding(
                format.buildUpon().setAverageBitrate(audioBitrateBps).build()
            )

        override fun createForVideoEncoding(format: Format): Codec =
            delegate.createForVideoEncoding(format)
    }

    /**
     * コーデック/音声ビットレート設定を反映したエンコーダファクトリを作る。
     * 単体圧縮・一括圧縮・自動軽量化のすべてから呼ばれる共通処理。
     */
    fun createEncoderFactory(
        context: Context,
        videoBitrateBps: Int,
        audioBitrateBps: Int,
        enableFallback: Boolean = true
    ): Codec.EncoderFactory {
        val videoSettings = VideoEncoderSettings.Builder().apply {
            // 0以下は「元のまま」。ビットレートを指定しないことで、元動画のビットレートが
            // そのまま使われる(DefaultEncoderFactoryの仕様)。
            if (videoBitrateBps > 0) setBitrate(videoBitrateBps)
        }.build()

        // [FIX v1.3] フォールバック有効だと、指定設定でエンコーダ初期化に失敗した際に
        // 「元動画のビットレートのまま」無言で代替され、圧縮したのにほぼ同じサイズに
        // なることがある。strictBitrate時はフォールバックを切り、失敗なら失敗として
        // 呼び出し側に返させる。
        val delegate = DefaultEncoderFactory.Builder(context.applicationContext)
            .setRequestedVideoEncoderSettings(videoSettings)
            .setEnableFallback(enableFallback)
            .build()
        return if (audioBitrateBps > 0) {
            AudioBitrateEncoderFactory(delegate, audioBitrateBps)
        } else {
            delegate
        }
    }

    /** 端末が指定した動画コーデックの「エンコーダ」を持っているかを確認する。
     *  HEVC選択時はこれを先に見て、非対応なら最初からH.264に落として
     *  「失敗→再試行」という無駄を避ける。
     */
    fun isVideoEncoderSupported(videoMimeType: String): Boolean {
        return try {
            val codecInfos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            codecInfos.any { info ->
                info.isEncoder &&
                    info.supportedTypes.any { it.equals(videoMimeType, ignoreCase = true) }
            }
        } catch (e: Exception) {
            false
        }
    }

    /** 「おまかせ」で使うビットレートの下限(bps)。極端に小さくはしない。 */
    const val MIN_AUTO_BITRATE_BPS = 500_000

    /**
     * 「おまかせ」ビットレートの算出。
     *
     * Media3の `experimentalSetEnableHighQualityTargeting`（端末別の推奨ビットレート表）も
     * 検討したが、ソースを確認したところ**表に無い端末は 1.4 bits/pixel/frame に
     * フォールバック**し、1080p30では約87Mbpsリクエストという結果になり、
     * 「圧縮アプリ」として意味のない大きなファイルになる。そのため使わない。
     *
     * 代わりに、圧縮アプリとして妥当な方式を用いる:
     *   1) 出力解像度から「目安の上限」を決める
     *      (1080p以上=8Mbps / 720p以上=4Mbps / 480p以上=1.5Mbps / それ未満=1Mbps)
     *   2) 元動画のビットレートを基準に、画素数の増減だけ反映する
     *   3) 元画像のビットレートより大きくはしない(元が既に低レートなら勝手に上げない)
     *   4) 最後に15%のマージンを取る。ここで使う元ビットレートは音声込みの総ビットレートだが、
     *      計算結果は「映像だけ」の目標値として使われ、音声(128kbps)が別に加わる。
     *      マージン無しだと解像度そのままの場合に総量が元とほぼ同じ〜上回り、
     *      「圧縮効果が無いため元動画を残しました」で大半がスキップされてしまうため。
     *
     * 例) 1080p30・17Mbps の動画 → 解像度そのまま: 8Mbps / 720p: 4Mbps / 480p: 1.5Mbps
     */
    fun resolveAutoBitrateBps(
        sourceBitrateBps: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int?,
        targetHeight: Int?
    ): Int {
        val sourcePixels = sourceWidth.toLong() * sourceHeight.toLong()
        val targetPixels = if (targetWidth != null && targetHeight != null) {
            targetWidth.toLong() * targetHeight.toLong()
        } else {
            sourcePixels
        }
        val cap = capBitrateForPixels(targetPixels)
        // メタ情報が取れない場合は解像度の目安をそのまま使う
        if (sourcePixels <= 0L || sourceBitrateBps <= 0) return cap

        val ratio = targetPixels.toDouble() / sourcePixels.toDouble()
        // 音声分(別途加算される128kbps相当)を差し引くためのマージンとして85%にする
        val scaled = (sourceBitrateBps * ratio).toLong() * 85L / 100L
        return scaled.coerceIn(MIN_AUTO_BITRATE_BPS.toLong(), cap.toLong()).toInt()
    }

    /** 出力画素数に応じた「おまかせ」の上限ビットレート(bps) */
    private fun capBitrateForPixels(pixels: Long): Int {
        return when {
            pixels >= 1920L * 1080L -> 8_000_000
            pixels >= 1280L * 720L -> 4_000_000
            pixels >= 854L * 480L -> 1_500_000
            else -> 1_000_000
        }
    }
}
