package com.example.videocompressor

import android.Manifest
import android.app.RecoverableSecurityException
import android.content.ContentValues
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.effect.Presentation
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import androidx.recyclerview.widget.LinearLayoutManager
import com.example.videocompressor.databinding.ActivityMainBinding
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    // ---- 選択された動画に関する状態（単体モード） ----
    private var selectedVideoUri: Uri? = null
    private var selectedFileName: String = "video"
    private var originalFileSizeBytes: Long = 0L
    private var originalWidth: Int = 0
    private var originalHeight: Int = 0
    private var originalBitrateBps: Int = 0

    // ---- トリミングに関する状態（単体モードのみ） ----
    private var videoDurationMs: Long = 0L
    private var trimStartMs: Long = 0L
    private var trimEndMs: Long = 0L

    // ---- 選択された動画の全URI（1本なら単体モード、2本以上なら一括圧縮モード） ----
    private var selectedVideoUris: List<Uri> = emptyList()
    private val isBatchMode: Boolean get() = selectedVideoUris.size > 1

    // ---- 一括圧縮キューに関する状態 ----
    private val batchItems: MutableList<BatchVideoItem> = mutableListOf()
    private lateinit var batchAdapter: BatchVideoAdapter
    private var currentBatchIndex: Int = -1

    // ---- 圧縮処理に関する状態 ----
    private var transformer: Transformer? = null
    private var outputFile: File? = null
    private var compressionStartTimeMs: Long = 0L
    private val progressHandler = Handler(Looper.getMainLooper())
    private var progressPollRunnable: Runnable? = null

    // ---- 圧縮結果（プレビュー / ダウンロード）に関する状態（単体モード） ----
    // 圧縮直後はキャッシュ内のファイルを指す。「ダウンロード」タップ後は
    // 共有ストレージ用にコピーされたファイルに差し替わる。
    private var previewFile: File? = null
    private var lastSavedFile: File? = null
    private var exoPlayer: ExoPlayer? = null
    private var isPreviewFullscreen: Boolean = false

    // setupPreviewPlayer() が複数回呼ばれても(再圧縮のたびに)同じPlayerに
    // リスナーが重複登録されないよう、単一のインスタンスを使い回す
    private val previewPlayerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            applyPreviewCardAspectRatio(videoSize.width, videoSize.height)
        }
    }

    companion object {
        private const val OUTPUT_SUB_DIR = "CompressedVideos"

        /** 目標サイズ指定から逆算するビットレートの下限/上限(bps) */
        private const val MIN_TARGET_BITRATE_BPS = 100_000L
        private const val MAX_TARGET_BITRATE_BPS = 60_000_000L
    }

    // 動画選択（Photo Picker / ドキュメントピッカー経由でURIを取得。複数選択も可能）
    private val pickVideoLauncher =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
            if (uris.isNotEmpty()) onVideosSelected(uris)
        }

    // 元動画の削除にはAndroid 10+のスコープドストレージ下でユーザーの同意が
    // 必要になる場合がある（RecoverableSecurityException）。その同意ダイアログ用。
    private var pendingDeleteContinuation: kotlin.coroutines.Continuation<Unit>? = null
    private val deleteConsentLauncher =
        registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) {
            // ユーザーが許可/拒否のどちらを選んでも処理は継続する
            // （拒否された場合は元動画が残るだけで、圧縮結果の保存自体はすでに完了している）
            pendingDeleteContinuation?.resume(Unit)
            pendingDeleteContinuation = null
        }

    // 圧縮中の進捗通知を表示するための権限リクエスト（Android 13+）。
    // 拒否された場合も圧縮処理自体は通常どおり続行し、通知だけが表示されなくなる。
    private val requestNotificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* 結果は問わない */ }

    /** 圧縮開始前に通知権限を確認し、未許可なら(Android 13+のみ)リクエストする。 */
    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestNotificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets()

        binding.btnSelectVideo.setOnClickListener {
            pickVideoLauncher.launch("*/*")
        }

        binding.btnCompress.setOnClickListener {
            if (isBatchMode) startBatchCompression() else startCompression()
        }

        binding.btnDownload.setOnClickListener {
            downloadCompressedVideo()
        }

        binding.btnShare.setOnClickListener {
            shareCompressedVideo()
        }

        binding.btnBatchDownloadZip.setOnClickListener {
            downloadBatchResultsAsZip()
        }

        binding.btnHistory.setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }

        binding.btnSettings.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        // レイアウトXMLのapp:icon/app:iconGravity属性がAAPTリンクで解決できない
        // 環境があったため、同じ設定をコード側で行う
        binding.btnHistory.icon = androidx.core.content.ContextCompat.getDrawable(this, R.drawable.ic_history)
        binding.btnHistory.iconGravity = com.google.android.material.button.MaterialButton.ICON_GRAVITY_TEXT_START

        binding.rangeSliderTrim.stepSize = 1f
        binding.rangeSliderTrim.addOnChangeListener { slider, _, _ ->
            val values = slider.values
            if (values.size == 2) {
                trimStartMs = (values[0] * 1000L).toLong()
                trimEndMs = (values[1] * 1000L).toLong()
                updateTrimLabel()
            }
        }

        batchAdapter = BatchVideoAdapter(batchItems) { item -> shareBatchItem(item) }
        binding.rvBatchQueue.layoutManager = LinearLayoutManager(this)
        binding.rvBatchQueue.adapter = batchAdapter

        // 全画面プレビュー中に戻るボタン/ジェスチャーが押されたら、
        // アプリを閉じずに通常表示へ戻す
        onBackPressedDispatcher.addCallback(this) {
            if (isPreviewFullscreen) {
                exitFullscreenPreview()
            } else {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
            }
        }
    }

    /**
     * targetSdk 35 (Android 15) 以降は edge-to-edge 表示が標準になり、
     * コンテンツがステータスバー/ナビゲーションバーの裏まで描画される。
     * そのままだとタイトルなどがステータスバーに隠れてしまうため、
     * ルートのコンテンツ領域に System Bars 分のパディングを追加する。
     */
    private fun applyEdgeToEdgeInsets() {
        val contentView = binding.contentContainer
        val initialLeft = contentView.paddingLeft
        val initialTop = contentView.paddingTop
        val initialRight = contentView.paddingRight
        val initialBottom = contentView.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(contentView) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(
                initialLeft + systemBars.left,
                initialTop + systemBars.top,
                initialRight + systemBars.right,
                initialBottom + systemBars.bottom
            )
            insets
        }
    }

    // =====================================================================
    // 1. 動画・画像選択 & ファイルサイズ / 解像度表示
    //    複数選択された場合は一括圧縮モードに切り替わる
    // =====================================================================

    /** URIのMIMEタイプ。プロバイダから取れない場合はファイル名の拡張子から推定する */
    private fun mimeTypeOf(uri: Uri): String? {
        val type = try {
            contentResolver.getType(uri)
        } catch (e: Exception) {
            null
        }
        if (type != null) return type
        val ext = queryFileName(uri).substringAfterLast('.', "").lowercase()
        return when (ext) {
            "mp4", "mkv", "webm", "3gp", "mov", "m4v", "avi" -> "video/$ext"
            "jpg", "jpeg", "png", "webp", "heic", "heif" -> "image/$ext"
            else -> null
        }
    }

    private fun isImageUri(uri: Uri): Boolean =
        mimeTypeOf(uri)?.startsWith("image/") == true

    private fun onVideosSelected(uris: List<Uri>) {
        // ピッカーは */* で開くため、動画と画像以外はここで除外する
        val accepted = uris.filter { uri ->
            val type = mimeTypeOf(uri)
            type != null && (type.startsWith("video/") || type.startsWith("image/"))
        }
        if (accepted.isEmpty()) {
            Toast.makeText(this, "動画または画像を選択してください", Toast.LENGTH_LONG).show()
            return
        }
        if (accepted.size != uris.size) {
            Toast.makeText(this, "動画と画像以外は除外しました", Toast.LENGTH_SHORT).show()
        }
        handleSelectedMedia(accepted)
    }

    private fun handleSelectedMedia(uris: List<Uri>) {
        // 新しい動画が選ばれたら、以前の結果表示・プレビュー・キューはリセットする
        exoPlayer?.stop()
        if (isPreviewFullscreen) exitFullscreenPreview()
        binding.layoutResult.visibility = android.view.View.GONE
        binding.layoutProgress.visibility = android.view.View.GONE
        binding.layoutBatchQueue.visibility = android.view.View.GONE
        binding.btnBatchDownloadZip.visibility = android.view.View.GONE
        binding.tvBatchSavePath.visibility = android.view.View.GONE
        binding.layoutTrim.visibility = android.view.View.GONE
        binding.layoutFileInfo.visibility = android.view.View.GONE
        binding.tvBatchInfo.visibility = android.view.View.GONE
        previewFile = null
        lastSavedFile = null
        batchItems.clear()
        batchAdapter.notifyDataSetChanged()
        currentBatchIndex = -1

        selectedVideoUris = uris

        if (uris.size == 1 && !isImageUri(uris[0])) {
            selectedVideoUri = uris[0]
            setupSingleVideo(uris[0])
        } else {
            // 画像は単体モード(プレビュー/トリミング)が無いため、一括モードで扱う
            setupBatchVideos(uris)
        }
    }

    private fun setupSingleVideo(uri: Uri) {
        // 単体圧縮時のみ「目標サイズ」入力を表示する(一括では使わないため隠す)
        binding.layoutTargetSize.visibility = android.view.View.VISIBLE
        val fileName = queryFileName(uri)
        val fileSizeBytes = queryFileSize(uri)

        val (width, height) = queryVideoResolution(uri)
        val bitrateBps = queryVideoBitrate(uri)

        selectedFileName = fileName
        originalFileSizeBytes = fileSizeBytes
        originalWidth = width
        originalHeight = height
        originalBitrateBps = bitrateBps

        binding.layoutFileInfo.visibility = android.view.View.VISIBLE
        binding.tvFileName.text = fileName
        binding.tvFileSize.text = "元のサイズ: ${formatFileSize(fileSizeBytes)}"
        binding.tvFileResolution.text = "元の解像度: ${width}x${height}"

        binding.btnCompress.text = "圧縮開始"
        binding.btnCompress.isEnabled = true

        // 元の解像度・ビットレートより高い設定は選べないように制限する
        applyResolutionAndQualityConstraints(maxOf(width, height), bitrateBps)

        val durationMs = queryVideoDurationMs(uri)
        setupTrimUi(durationMs)
    }

    private fun setupBatchVideos(uris: List<Uri>) {
        // 一括圧縮では目標サイズ指定を使わないため、入力欄を隠す
        binding.layoutTargetSize.visibility = android.view.View.GONE
        binding.tvBatchInfo.visibility = android.view.View.VISIBLE
        binding.tvBatchInfo.text = "${uris.size}件を選択中（一括圧縮モード）"
        binding.btnCompress.text = "一括圧縮開始（${uris.size}件）"
        binding.btnCompress.isEnabled = true

        val newItems = uris.map { uri ->
            val name = queryFileName(uri)
            val size = queryFileSize(uri)
            val isImage = isImageUri(uri)
            val (w, h) = if (isImage) {
                // 画像はメタデータリトリーバではなく、実寸+EXIFの向きから表示寸法を得る
                val info = ImageCompressionEngine.readSourceInfo(this, uri)
                (info?.displayWidth ?: 0) to (info?.displayHeight ?: 0)
            } else {
                queryVideoResolution(uri)
            }
            val bitrateBps = if (isImage) 0 else queryVideoBitrate(uri)
            BatchVideoItem(
                uri = uri,
                displayName = name,
                originalSizeBytes = size,
                width = w,
                height = h,
                bitrateBps = bitrateBps,
                isImage = isImage
            )
        }
        batchItems.addAll(newItems)
        batchAdapter.notifyDataSetChanged()

        binding.layoutBatchQueue.visibility = android.view.View.VISIBLE
        updateBatchProgressLabel()

        // 一括圧縮では全動画に同じ設定が適用されるため、選択中の動画のうち
        // 最も解像度・ビットレートが低いものを基準に、どの動画も拡大(アップスケール)
        // されないように選択肢を制限する
        val validItems = batchItems.filter { it.status != BatchStatus.FAILED }
        val minLongSide = validItems.minOfOrNull { maxOf(it.width, it.height) } ?: 0
        val minBitrate = validItems.mapNotNull { it.bitrateBps.takeIf { bps -> bps > 0 } }.minOrNull() ?: 0
        applyResolutionAndQualityConstraints(minLongSide, minBitrate)
    }

    private fun queryFileName(uri: Uri): String {
        var name = "video_${System.currentTimeMillis()}.mp4"
        val cursor: Cursor? = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            val nameIndex = it.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIndex >= 0 && it.moveToFirst()) {
                name = it.getString(nameIndex) ?: name
            }
        }
        return name
    }

    private fun queryFileSize(uri: Uri): Long {
        var size = 0L
        val cursor: Cursor? = contentResolver.query(uri, null, null, null, null)
        cursor?.use {
            val sizeIndex = it.getColumnIndex(OpenableColumns.SIZE)
            if (sizeIndex >= 0 && it.moveToFirst() && !it.isNull(sizeIndex)) {
                size = it.getLong(sizeIndex)
            }
        }
        if (size <= 0L) {
            // フォールバック: ファイルディスクリプタから取得
            try {
                contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    size = pfd.statSize
                }
            } catch (e: Exception) {
                // 取得できない場合は0のまま
            }
        }
        return size
    }

    private fun queryVideoResolution(uri: Uri): Pair<Int, Int> {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0
            // 90/270度回転している場合は幅と高さを入れ替えて表示上の解像度に合わせる
            if (rotation == 90 || rotation == 270) height to width else width to height
        } catch (e: Exception) {
            0 to 0
        } finally {
            retriever.release()
        }
    }

    /** 元動画のビットレート(bps)を取得する。取得できない場合は0を返す。 */
    private fun queryVideoBitrate(uri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            retriever.release()
        }
    }

    private fun queryVideoDurationMs(uri: Uri): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
        } catch (e: Exception) {
            0L
        } finally {
            retriever.release()
        }
    }

    private fun formatFileSize(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024.0) {
            String.format(Locale.getDefault(), "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.getDefault(), "%.2f MB", mb)
        }
    }

    // =====================================================================
    // 1.5 トリミング（単体動画選択時のみ）
    // =====================================================================

    /** 動画の長さに応じてトリミング用RangeSliderを初期化する。極端に短い動画では非表示にする。 */
    private fun setupTrimUi(durationMs: Long) {
        videoDurationMs = durationMs
        trimStartMs = 0L
        trimEndMs = durationMs

        if (durationMs < 2000L) {
            // 2秒未満はトリミングの意味がほぼ無いため非表示
            binding.layoutTrim.visibility = android.view.View.GONE
            return
        }

        val durationSec = (durationMs / 1000L).toFloat().coerceAtLeast(1f)
        binding.layoutTrim.visibility = android.view.View.VISIBLE
        binding.rangeSliderTrim.valueFrom = 0f
        binding.rangeSliderTrim.valueTo = durationSec
        binding.rangeSliderTrim.values = listOf(0f, durationSec)
        updateTrimLabel()
    }

    private fun updateTrimLabel() {
        binding.tvTrimRange.text =
            "${formatTime(trimStartMs)} 〜 ${formatTime(trimEndMs)}（全体: ${formatTime(videoDurationMs)}）"
    }

    private fun formatTime(ms: Long): String {
        val totalSec = ms / 1000L
        val m = totalSec / 60
        val s = totalSec % 60
        return String.format(Locale.getDefault(), "%02d:%02d", m, s)
    }

    // =====================================================================
    // 2. 圧縮パラメータ選択（解像度 / ビットレート）
    // =====================================================================

    /** 選択中のラジオボタンから基準となる横長の(幅, 高さ)を返す。「元のまま」の場合は null。 */
    private fun resolutionBaseForSelectedRadio(): Pair<Int, Int>? {
        return when (binding.rgResolution.checkedRadioButtonId) {
            R.id.radioRes1080p -> 1920 to 1080
            R.id.radioRes720p -> 1280 to 720
            R.id.radioRes480p -> 854 to 480
            else -> null
        }
    }

    /**
     * 単体モード用: 選択中の解像度設定を、選択済み動画(originalWidth/Height)の
     * 向きに合わせて返す。縦長動画の場合は縦横を入れ替える
     * （元動画が縦長(9:16など)の場合にピラーボックス化するのを防ぐため）。
     */
    private fun getTargetResolution(): Pair<Int, Int>? {
        val base = resolutionBaseForSelectedRadio() ?: return null
        val isSourcePortrait = originalHeight > originalWidth
        return if (isSourcePortrait) base.second to base.first else base
    }

    /** 一括圧縮モード用: 動画ごとの幅・高さを指定して向きを判定するバージョン。 */
    private fun getTargetResolutionFor(width: Int, height: Int): Pair<Int, Int>? {
        val base = resolutionBaseForSelectedRadio() ?: return null
        val isSourcePortrait = height > width
        return if (isSourcePortrait) base.second to base.first else base
    }

    /** 選択中のラジオボタンから目標ビットレート(bps)を返す。「元のまま」は0(=指定しない)。 */
    private fun getTargetBitrate(): Int {
        return when (binding.rgQuality.checkedRadioButtonId) {
            R.id.radioQualityHigh -> 8_000_000   // 高画質: 8 Mbps
            R.id.radioQuality6Mbps -> 6_000_000  // 6 Mbps
            R.id.radioQualityMedium -> 4_000_000 // 中画質: 4 Mbps
            R.id.radioQualityLow -> 1_500_000    // 低画質: 1.5 Mbps
            R.id.radioQualityOriginal -> 0       // 元のまま(元のビットレートを維持)
            R.id.radioQualityAuto -> 0           // おまかせ(Media3の推奨値を使う)
            else -> 4_000_000
        }
    }

    /** 「おまかせ（端末・解像度に応じた推奨ビットレート）」が選ばれているか */
    private fun isAutoBitrateSelected(): Boolean =
        binding.rgQuality.checkedRadioButtonId == R.id.radioQualityAuto && !hasTargetSizeInput()

    /**
     * 「おまかせ」のビットレートを算出する。
     * 解像度から決めた目安を上限に、元画像のビットレートを基準に画素数比だけ反映させる
     * （詳細は VideoCompressionEngine.resolveAutoBitrateBps を参照）。
     */
    private fun autoBitrateFromSource(
        sourceBitrateBps: Int,
        sourceWidth: Int,
        sourceHeight: Int,
        targetResolution: Pair<Int, Int>?
    ): Int = VideoCompressionEngine.resolveAutoBitrateBps(
        sourceBitrateBps,
        sourceWidth,
        sourceHeight,
        targetResolution?.first,
        targetResolution?.second
    )

    /** [FIX] HEVC指定が失敗したとき、H.264で自動再試行するためのフラグ */
    private var pendingH264Retry = false

    /** 画面のコーデック選択を、実際の出力MIMEに変換する(端末非対応ならH.264へ落とす) */
    private fun resolveVideoMimeType(forceH264: Boolean): String {
        if (forceH264) return MimeTypes.VIDEO_H264
        val wantsHevc = binding.rgCodec.checkedRadioButtonId == R.id.radioCodecHevc
        if (!wantsHevc) return MimeTypes.VIDEO_H264
        return if (VideoCompressionEngine.isVideoEncoderSupported(MimeTypes.VIDEO_H265)) {
            MimeTypes.VIDEO_H265
        } else {
            // 端末にHEVCエンコーダが無い場合は最初からH.264にする
            MimeTypes.VIDEO_H264
        }
    }

    /** 画面の音声ビットレート選択(bps)。0は「元のまま」(指定しない) */
    private fun selectedAudioBitrateBps(): Int =
        when (binding.rgAudioBitrate.checkedRadioButtonId) {
            R.id.radioAudio192 -> 192_000
            R.id.radioAudio96 -> 96_000
            R.id.radioAudioOriginal -> 0
            else -> VideoCompressionEngine.DEFAULT_AUDIO_BITRATE_BPS
        }

    /**
     * [FIX] 単体圧縮の目標ビットレート。
     * 目標サイズ(MB)が入力されていれば、尺と音声ビットレートから動画ビットレートを逆算する。
     * 空欄なら従来どおり画質ラジオの値を使う(一括圧縮・自動軽量化では目標サイズは使わない)。
     */
    private fun resolveTargetBitrateBps(): Int {
        val normalBitrate = getTargetBitrate()
        val targetMb = binding.etTargetSizeMb.text?.toString()?.trim()?.toFloatOrNull()
            ?: return normalBitrate
        if (targetMb <= 0f) return normalBitrate

        val durationMs = effectiveDurationMs()
        if (durationMs <= 0L || originalFileSizeBytes <= 0L) return normalBitrate

        // 目標サイズが元動画より大きい場合は圧縮の意味が無いので画質設定に従う
        if (targetMb.toDouble() * 1024.0 * 1024.0 >= originalFileSizeBytes.toDouble()) {
            Toast.makeText(
                this,
                "目標サイズが元動画より大きいため、画質設定で圧縮します",
                Toast.LENGTH_LONG
            ).show()
            return normalBitrate
        }

        // 目標サイズの計算に使う音声ビットレート。
        // 「元のまま」は実レートが不明なので、目標サイズを超えないよう控えめ(192kbps)に確保する。
        val audioBps = when {
            binding.chkRemoveAudio.isChecked -> 0L
            else -> selectedAudioBitrateBps().let { if (it <= 0) 192_000L else it.toLong() }
        }
        val durationSec = (durationMs / 1000.0).coerceAtLeast(1.0)
        val targetBytes = targetMb.toDouble() * 1024.0 * 1024.0
        val videoBps = ((targetBytes * 8.0 / durationSec) - audioBps).toLong()
        return videoBps.coerceIn(MIN_TARGET_BITRATE_BPS, MAX_TARGET_BITRATE_BPS).toInt()
    }

    /** 目標サイズ(MB)が入力されているか */
    private fun hasTargetSizeInput(): Boolean {
        val targetMb = binding.etTargetSizeMb.text?.toString()?.trim()?.toFloatOrNull()
            ?: return false
        return targetMb > 0f
    }

    /** トリミング中はトリミング後の尺、そうでなければ全体の尺(ms)。取得不可は0 */
    private fun effectiveDurationMs(): Long {
        if (videoDurationMs <= 0L) return 0L
        val isTrimmed = trimStartMs > 0L || trimEndMs < videoDurationMs
        return if (isTrimmed) (trimEndMs - trimStartMs).coerceAtLeast(0L) else videoDurationMs
    }

    private fun resolutionLabelForSelectedRadio(): String = when (binding.rgResolution.checkedRadioButtonId) {
        R.id.radioRes1080p -> "1080p"
        R.id.radioRes720p -> "720p"
        R.id.radioRes480p -> "480p"
        else -> "元のまま"
    }

    private fun qualityLabelForSelectedRadio(): String = when (binding.rgQuality.checkedRadioButtonId) {
        R.id.radioQualityHigh -> "高画質"
        R.id.radioQuality6Mbps -> "6Mbps"
        R.id.radioQualityMedium -> "中画質"
        R.id.radioQualityLow -> "低画質"
        R.id.radioQualityOriginal -> "元のまま"
        R.id.radioQualityAuto -> "おまかせ"
        else -> "中画質"
    }

    /**
     * 元動画の解像度・ビットレートより高い設定でアップスケール圧縮に
     * なってしまう選択肢を無効化する。すでに無効な項目が選ばれていた場合は
     * 安全な選択肢（解像度は「元のまま」、ビットレートは選べる中で最も高いもの）に
     * 自動的に切り替える。
     *
     * @param originalLongSide 元動画の長辺(px)。0以下の場合は不明として制限しない
     * @param originalBitrateBpsValue 元動画のビットレート(bps)。0以下の場合は不明として制限しない
     */
    private fun applyResolutionAndQualityConstraints(originalLongSide: Int, originalBitrateBpsValue: Int) {
        val resolutionPresets = listOf(
            binding.radioRes1080p to 1920,
            binding.radioRes720p to 1280,
            binding.radioRes480p to 854
        )
        var needsResolutionFallback = false
        for ((radio, longSide) in resolutionPresets) {
            val allowed = originalLongSide <= 0 || longSide <= originalLongSide
            radio.isEnabled = allowed
            if (!allowed && radio.isChecked) needsResolutionFallback = true
        }
        // 「元のまま」は常に選択可能（アップスケールにならないため）
        if (needsResolutionFallback) {
            binding.radioResOriginal.isChecked = true
        }

        val qualityPresets = listOf(
            binding.radioQualityHigh to 8_000_000,
            binding.radioQuality6Mbps to 6_000_000,
            binding.radioQualityMedium to 4_000_000,
            binding.radioQualityLow to 1_500_000,
            // 「元のまま」「おまかせ」は元のビットレートを使う/推奨値を使うので
            // アップスケールにはならない = 常に選択可能にする
            binding.radioQualityOriginal to 0,
            binding.radioQualityAuto to 0
        )
        var needsQualityFallback = false
        for ((radio, bitrate) in qualityPresets) {
            // 低画質・元のまま・おまかせは常に選択可能にしておく
            // （全項目が無効化されるのを防ぐフォールバック）
            val allowed = radio == binding.radioQualityLow ||
                radio == binding.radioQualityOriginal ||
                radio == binding.radioQualityAuto ||
                originalBitrateBpsValue <= 0 || bitrate <= originalBitrateBpsValue
            radio.isEnabled = allowed
            if (!allowed && radio.isChecked) needsQualityFallback = true
        }
        if (needsQualityFallback) {
            val fallback = qualityPresets.lastOrNull { it.first.isEnabled }?.first ?: binding.radioQualityLow
            fallback.isChecked = true
        }
    }

    // =====================================================================
    // 3. 圧縮実行 & プログレス表示（Media3 Transformer） - 単体モード
    // =====================================================================

    private fun startCompression(forceH264: Boolean = false) {
        val uri = selectedVideoUri
        if (uri == null) {
            Toast.makeText(this, "先に動画を選択してください", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnCompress.isEnabled = false
        binding.btnSelectVideo.isEnabled = false
        binding.layoutResult.visibility = android.view.View.GONE
        binding.layoutProgress.visibility = android.view.View.VISIBLE
        binding.tvStatus.text = "圧縮中..."
        binding.progressBar.progress = 0

        ensureNotificationPermission()
        NotificationHelper.showCompressionProgressNotification(
            this, "動画を圧縮しています", selectedFileName, 0
        )

        val targetResolution = getTargetResolution()
        // [FIX] 目標サイズ(MB)が指定されていれば、尺からビットレートを逆算してそちらを優先する。
        // 「おまかせ」選択時は、元画像のビットレートと画素数から自動計算した値を使う。
        val useAutoBitrate = isAutoBitrateSelected()
        val targetBitrate = if (useAutoBitrate) {
            autoBitrateFromSource(
                originalBitrateBps, originalWidth, originalHeight, targetResolution
            )
        } else {
            resolveTargetBitrateBps()
        }
        val codecMime = resolveVideoMimeType(forceH264)
        pendingH264Retry = codecMime == MimeTypes.VIDEO_H265
        val audioBitrateBps = selectedAudioBitrateBps()
        val removeAudio = binding.chkRemoveAudio.isChecked

        // すべて「元のまま」だと圧縮効果が無いため、その旨だけ知らせる(処理自体は実行する)
        if (targetResolution == null && targetBitrate <= 0 && !hasTargetSizeInput() &&
            audioBitrateBps <= 0 && !removeAudio && !useAutoBitrate &&
            codecMime == MimeTypes.VIDEO_H264
        ) {
            Toast.makeText(
                this,
                "解像度・ビットレート・音声・コーデックがすべて「元のまま」のため、圧縮効果はありません",
                Toast.LENGTH_LONG
            ).show()
        }

        // Transformerの出力先（アプリ専用の一時保存領域）
        val cacheOutputFile = File(cacheDir, "transformed_${System.currentTimeMillis()}.mp4")
        outputFile = cacheOutputFile

        val mediaItemBuilder = MediaItem.Builder().setUri(uri)
        val isTrimmed = videoDurationMs > 0L && (trimStartMs > 0L || trimEndMs < videoDurationMs)
        if (isTrimmed) {
            val safeEnd = if (trimEndMs > trimStartMs) trimEndMs else videoDurationMs
            mediaItemBuilder.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(trimStartMs)
                    .setEndPositionMs(safeEnd)
                    .build()
            )
        }

        val editedMediaItemBuilder = EditedMediaItem.Builder(mediaItemBuilder.build())
        if (targetResolution != null) {
            val (w, h) = targetResolution
            val presentation = Presentation.createForWidthAndHeight(
                w, h, Presentation.LAYOUT_SCALE_TO_FIT
            )
            editedMediaItemBuilder.setEffects(Effects(emptyList(), listOf(presentation)))
        }
        val editedMediaItem = editedMediaItemBuilder.build()

        // コーデック・音声ビットレート設定を反映したエンコーダファクトリ(自動軽量化と共通の実装)
        val encoderFactory = VideoCompressionEngine.createEncoderFactory(
            this, targetBitrate, audioBitrateBps
        )

        val newTransformer = Transformer.Builder(applicationContext)
            .setVideoMimeType(codecMime)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setRemoveAudio(removeAudio)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    onCompressionCompleted()
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    // [FIX] HEVCで失敗した場合は、互換性の高いH.264で1回だけ自動再試行する
                    if (pendingH264Retry) {
                        pendingH264Retry = false
                        NotificationHelper.cancelCompressionProgressNotification(this@MainActivity)
                        binding.tvStatus.text = "HEVCに失敗したためH.264で再試行中..."
                        startCompression(forceH264 = true)
                        return
                    }
                    onCompressionFailed(exportException.message ?: "不明なエラー")
                }
            })
            .build()

        transformer = newTransformer
        compressionStartTimeMs = System.currentTimeMillis()

        newTransformer.start(editedMediaItem, cacheOutputFile.absolutePath)
        startProgressPolling { progress ->
            binding.progressBar.progress = progress
            NotificationHelper.showCompressionProgressNotification(
                this, "動画を圧縮しています", selectedFileName, progress
            )
        }
    }

    private fun startProgressPolling(onProgress: (Int) -> Unit) {
        val progressHolder = ProgressHolder()
        progressPollRunnable = object : Runnable {
            override fun run() {
                val currentTransformer = transformer ?: return
                val state = currentTransformer.getProgress(progressHolder)
                if (state != Transformer.PROGRESS_STATE_NOT_STARTED) {
                    onProgress(progressHolder.progress)
                }
                progressHandler.postDelayed(this, 500)
            }
        }
        progressPollRunnable?.let { progressHandler.post(it) }
    }

    private fun stopProgressPolling() {
        progressPollRunnable?.let { progressHandler.removeCallbacks(it) }
        progressPollRunnable = null
    }

    private fun onCompressionFailed(message: String) {
        stopProgressPolling()
        NotificationHelper.cancelCompressionProgressNotification(this)
        binding.layoutProgress.visibility = android.view.View.GONE
        binding.btnCompress.isEnabled = true
        binding.btnSelectVideo.isEnabled = true
        Toast.makeText(this, "圧縮に失敗しました: $message", Toast.LENGTH_LONG).show()
    }

    // =====================================================================
    // 4. 圧縮結果の表示 + 5. 保存処理（共有ストレージ） - 単体モード
    // =====================================================================

    private fun onCompressionCompleted() {
        stopProgressPolling()
        NotificationHelper.cancelCompressionProgressNotification(this)
        val elapsedMs = System.currentTimeMillis() - compressionStartTimeMs
        val tempOutput = outputFile

        if (tempOutput == null || !tempOutput.exists()) {
            onCompressionFailed("出力ファイルが見つかりません")
            return
        }

        // 自動保存はせず、キャッシュ内のファイルをそのままプレビュー再生する。
        // 共有ストレージへの保存は「ダウンロード」ボタンが押されたときのみ行う。
        binding.btnSelectVideo.isEnabled = true
        binding.layoutProgress.visibility = android.view.View.GONE

        previewFile = tempOutput
        lastSavedFile = null
        showResultReport(elapsedMs = elapsedMs, compressedFile = tempOutput)
    }

    /**
     * 圧縮済み動画を
     *  1) 共有ストレージ (MediaStore経由 / Movies フォルダ) へ保存し、
     *  2) FileProviderで共有できるアプリ専用ディレクトリにもコピーする。
     * 戻り値: (FileProvider共有用のFile, 表示用ファイル名) or null(失敗時)
     */
    /**
     * 元動画の名前を引き継いだ「圧縮後のファイル名」を作る。
     * [FIX] 従来は compressed_<圧縮した時刻>.mp4 としていたため、
     *   - ファイル名から日時を推定するギャラリーアプリでは必ず「今日」表示になる
     *   - VID_20240111_142011 のような元の日付情報がファイル名から消える
     * という問題があった。元名 + サフィックス .mp4 に統一する(不正な文字は除去)。
     */
    private fun buildCompressedOutputName(originalName: String, suffix: String): String {
        val invalidChars = Regex("[\\\\/:*?\"<>|]")
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val base = originalName.substringBeforeLast('.')
            .replace(invalidChars, "_")
            .trim()
            .ifEmpty { "compressed_$timestamp" }
        val safeSuffix = suffix.replace(invalidChars, "_").trim()
        return "$base$safeSuffix.mp4"
    }

    /** 元動画(選択URI)の最終更新時刻[ms]。取得できなければ0を返す */
    private fun queryLastModifiedMs(uri: Uri): Long {
        return try {
            // ※ ParcelFileDescriptorには最終更新時刻を返すAPIが無い(android.jar上に存在しない)ため、
            // MediaStore/ドキュメントプロバイダの DATE_MODIFIED(秒)から取得する。
            contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATE_MODIFIED),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use 0L
                val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED)
                if (idx < 0) 0L else cursor.getLong(idx).coerceAtLeast(0L) * 1000L
            } ?: 0L
        } catch (e: Exception) {
            0L
        }
    }

    private fun saveToSharedStorageAndAppStorage(source: File): Pair<File, String>? {
        return try {
            val suffix = SettingsStore.getCompressedSuffix(this)
            val outputName = buildCompressedOutputName(selectedFileName, suffix)

            // 元動画の「撮影日時/追加日時」を、圧縮でファイルを作り直す前に控えておく
            // (そのままだとギャラリーアプリでの表示日付が保存した瞬間の日付になってしまうため)
            // [FIX] 第3引数に渡していたのは「圧縮後の一時ファイル」のlastModified(=今日)だった。
            // フォールバック先として元動画の最終更新時刻を渡し、ファイル名も渡して
            // 日時を復元できる情報源を最大限にしておく。
            val originalDates = selectedVideoUri?.let {
                MediaDateHelper.captureOriginalDates(
                    context = this,
                    sourceUri = it,
                    fallbackLastModifiedMs = queryLastModifiedMs(it),
                    displayName = selectedFileName
                )
            }

            // [FIX] 圧縮後のファイル「本体」に元の日付を焼き込んでからコピーする。
            // こうすると MediaStore へコピーした先の実ファイルにも埋め込み日時/mtimeが
            // 伝わり、DATE_TAKENの書き戻しが効かない端末でもギャラリーが元の日付を出す。
            if (originalDates != null) {
                MediaDateHelper.stampCompressedOutput(source, originalDates)
            }

            // --- 1) MediaStore経由で共有ストレージ(Movies)へ保存 ---
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outputName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Video.Media.RELATIVE_PATH,
                        Environment.DIRECTORY_MOVIES + "/" + OUTPUT_SUB_DIR
                    )
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                if (originalDates != null) {
                    MediaDateHelper.applyToContentValues(this, originalDates)
                }
            }

            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            }

            val mediaStoreUri = contentResolver.insert(collection, values)
            if (mediaStoreUri != null) {
                contentResolver.openOutputStream(mediaStoreUri)?.use { out ->
                    source.inputStream().use { input -> input.copyTo(out) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Video.Media.IS_PENDING, 0)
                    contentResolver.update(mediaStoreUri, values, null, null)
                }
                // [FIX] 中身を書き終えた後、実ファイルのmtimeを元の日時に寄せて再スキャンする。
                // openOutputStreamが最後に走るとmtimeは「今」になってしまうため、ここで修正する
                // (MediaStoreのDATE_MODIFIEDは実ファイルのmtimeから算出されるので追随する)。
                if (originalDates != null) {
                    MediaDateHelper.stampMediaStoreFile(this, mediaStoreUri, originalDates)
                }
            }

            // --- 2) FileProviderで安全に共有するため、アプリ専用ディレクトリにもコピー ---
            val appMoviesDir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(filesDir, "Movies"), OUTPUT_SUB_DIR)
            if (!appMoviesDir.exists()) appMoviesDir.mkdirs()
            val shareableFile = File(appMoviesDir, outputName)
            FileOutputStream(shareableFile).use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
            }
            // アプリ専用コピーにも日付復元（埋め込み日時+mtime）
            if (originalDates != null) {
                MediaDateHelper.stampCompressedOutput(shareableFile, originalDates)
            }

            // 一時ファイルは不要になったので削除
            source.delete()

            shareableFile to outputName
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 一括圧縮モード用: 圧縮結果を共有ストレージへは自動保存せず、
     * アプリ専用ディレクトリにのみ保存する（共有ボタンでの送信には使える）。
     * 端末の共有ストレージへ実際に書き出すのは「ZIPでまとめてダウンロード」を
     * 押したときだけにするための、自動保存を伴わないバージョン。
     */
    private fun saveToAppPrivateStorage(source: File, displayName: String): File? {
        return try {
            val appMoviesDir = File(getExternalFilesDir(Environment.DIRECTORY_MOVIES) ?: File(filesDir, "Movies"), OUTPUT_SUB_DIR)
            if (!appMoviesDir.exists()) appMoviesDir.mkdirs()
            val destFile = File(appMoviesDir, displayName)
            FileOutputStream(destFile).use { out ->
                source.inputStream().use { input -> input.copyTo(out) }
            }
            source.delete()
            destFile
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 設定「保存時に元動画を自動削除する」が有効な場合、元動画(content:// URI)を
     * 削除する。呼び出し側は、圧縮ファイルの保存に成功したことを確認した後にのみ
     * これを呼ぶこと（安全のため、削除前に保存成功を確認する設計）。
     *
     * Android 10 (API 29)以降のスコープドストレージ下では、アプリが作成していない
     * メディアファイルの削除にユーザーの同意が必要な場合があり、その場合は
     * RecoverableSecurityException が投げられるので、同意ダイアログを表示して待つ。
     */
    private suspend fun deleteOriginalIfEnabled(uri: Uri?) {
        if (uri == null || !SettingsStore.isDeleteOriginalEnabled(this)) return

        val recoverableIntentSender = withContext(Dispatchers.IO) {
            try {
                contentResolver.delete(uri, null, null)
                null
            } catch (securityException: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                    securityException is RecoverableSecurityException
                ) {
                    securityException.userAction.actionIntent.intentSender
                } else {
                    // 削除に失敗しても、圧縮ファイルの保存自体はすでに成功しているため
                    // ここでは何もせず処理を続行する（元動画が残るだけ）
                    null
                }
            } catch (e: Exception) {
                null
            }
        }

        if (recoverableIntentSender != null) {
            requestDeleteConsent(recoverableIntentSender)
        }
    }

    /** RecoverableSecurityException から得たIntentSenderでユーザーに削除の同意を求め、結果を待つ。 */
    private suspend fun requestDeleteConsent(intentSender: IntentSender) =
        suspendCancellableCoroutine<Unit> { continuation ->
            pendingDeleteContinuation = continuation
            try {
                deleteConsentLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
            } catch (e: Exception) {
                pendingDeleteContinuation = null
                if (continuation.isActive) continuation.resume(Unit)
            }
        }

    private fun showResultReport(elapsedMs: Long, compressedFile: File) {
        setupPreviewPlayer(compressedFile)

        val compressedSizeBytes = compressedFile.length()
        val originalSizeStr = formatFileSize(originalFileSizeBytes)
        val compressedSizeStr = formatFileSize(compressedSizeBytes)
        val savedBytes = (originalFileSizeBytes - compressedSizeBytes).coerceAtLeast(0)
        val savedPercent = if (originalFileSizeBytes > 0) {
            (savedBytes.toDouble() / originalFileSizeBytes.toDouble() * 100.0)
        } else 0.0

        binding.tvSizeReduction.text =
            "$originalSizeStr ➔ $compressedSizeStr（${formatFileSize(savedBytes)}削減 / " +
                "${String.format(Locale.getDefault(), "%.1f", savedPercent)}%カット）"

        val elapsedSec = elapsedMs / 1000.0
        binding.tvProcessingTime.text =
            "処理時間: ${String.format(Locale.getDefault(), "%.1f", elapsedSec)}秒"

        // まだ共有ストレージには保存していないので、保存先表示は隠しておく
        binding.tvSavePath.visibility = android.view.View.GONE
        binding.btnDownload.isEnabled = true
        binding.btnDownload.text = "ダウンロード"

        binding.layoutResult.visibility = android.view.View.VISIBLE
        binding.btnCompress.isEnabled = true

        Toast.makeText(this, "圧縮が完了しました。プレビューを確認してダウンロードしてください", Toast.LENGTH_SHORT).show()
    }

    /** 圧縮後の動画をMedia3 PlayerViewでプレビュー再生できるようにセットアップする。 */
    private fun setupPreviewPlayer(file: File) {
      try {
        val uri: Uri = FileProvider.getUriForFile(
            this,
            "${applicationContext.packageName}.fileprovider",
            file
        )

        val player = exoPlayer ?: ExoPlayer.Builder(this).build().also { exoPlayer = it }
        val playerView = binding.videoPreview
        playerView.player = player
        // レイアウトXMLのカスタム属性(resize_mode等)がAAPTリンクで解決できない
        // 環境があったため、同じ設定をコード側で行う
        playerView.useController = true
        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        playerView.setShowBuffering(PlayerView.SHOW_BUFFERING_WHEN_PLAYING)

        // 全画面ボタンは setFullscreenButtonClickListener を設定すると自動で表示される
        playerView.setFullscreenButtonClickListener {
            if (isPreviewFullscreen) exitFullscreenPreview() else enterFullscreenPreview()
        }

        // 動画本来の縦横比が分かり次第、プレビューカードの高さをそれに合わせて
        // 可変にする。カードの縦横比と動画の縦横比を一致させることで、
        // RESIZE_MODE_FIT でも左右（縦動画の場合）に黒帯が出ないようにする
        player.removeListener(previewPlayerListener)
        player.addListener(previewPlayerListener)

        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.playWhenReady = false
      } catch (e: Exception) {
        android.util.Log.e("VideoCompressor", "preview failed", e)
      }
    }

    /**
     * プレビューカード（非全画面時）の高さを、動画の縦横比に合わせて調整する。
     * 縦長動画で幅いっぱいの高さにすると画面をはみ出すため、最大高さでクランプする
     * （その場合のみ、わずかに上下（またはクランプの都合で左右）の余白が残る）。
     */
    private fun applyPreviewCardAspectRatio(videoWidth: Int, videoHeight: Int) {
        if (videoWidth <= 0 || videoHeight <= 0) return
        val card = binding.videoPreviewCard
        card.post {
            val containerWidth = card.width
            if (containerWidth <= 0) return@post
            val density = resources.displayMetrics.density
            val minHeightPx = (160 * density).toInt()
            val maxHeightPx = (480 * density).toInt()
            val aspectRatio = videoHeight.toFloat() / videoWidth.toFloat()
            val targetHeight = (containerWidth * aspectRatio).toInt().coerceIn(minHeightPx, maxHeightPx)
            val params = card.layoutParams
            if (params.height != targetHeight) {
                params.height = targetHeight
                card.layoutParams = params
            }
        }
    }

    /** プレビューを画面いっぱいに表示する（YouTubeライクな全画面再生）。 */
    private fun enterFullscreenPreview() {
        val playerView = binding.videoPreview
        (playerView.parent as? ViewGroup)?.removeView(playerView)
        binding.fullscreenContainer.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        binding.fullscreenContainer.visibility = android.view.View.VISIBLE
        isPreviewFullscreen = true

        // 縦長(9:16など)動画は縦向きのまま全画面に、横長動画は横向きで全画面にする
        val videoSize = exoPlayer?.videoSize
        val isPortraitVideo = when {
            videoSize != null && videoSize.width > 0 && videoSize.height > 0 ->
                videoSize.height > videoSize.width
            else -> originalHeight > originalWidth
        }
        requestedOrientation = if (isPortraitVideo) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    /** 全画面プレビューを終了し、通常のカード内表示に戻す。 */
    private fun exitFullscreenPreview() {
        val playerView = binding.videoPreview
        (playerView.parent as? ViewGroup)?.removeView(playerView)
        binding.videoPreviewCard.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        binding.fullscreenContainer.visibility = android.view.View.GONE
        isPreviewFullscreen = false

        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        WindowInsetsControllerCompat(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    /**
     * 「ダウンロード」ボタン押下時に、プレビュー中のファイルを
     * 共有ストレージ (Movies/CompressedVideos) へ実際に保存する。
     * 保存に成功したら圧縮履歴にも記録する。
     */
    private fun downloadCompressedVideo() {
        val source = previewFile
        if (source == null || !source.exists()) {
            Toast.makeText(this, "ダウンロードできる動画がありません", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnDownload.isEnabled = false
        binding.btnDownload.text = "保存中..."

        lifecycleScope.launch {
          try {
            val result = withContext(Dispatchers.IO) {
                saveToSharedStorageAndAppStorage(source)
            }

            if (result == null) {
                binding.btnDownload.isEnabled = true
                binding.btnDownload.text = "ダウンロード"
                Toast.makeText(this@MainActivity, "動画の保存に失敗しました", Toast.LENGTH_LONG).show()
                return@launch
            }

            val (shareableFile, displayName) = result
            // コピー元のキャッシュファイルは saveToSharedStorageAndAppStorage 内で
            // 削除済みのため、プレビューの参照先を保存後のファイルに差し替える
            previewFile = shareableFile
            lastSavedFile = shareableFile
            setupPreviewPlayer(shareableFile)

            val relativePath = "Movies/$OUTPUT_SUB_DIR/"
            binding.tvSavePath.text = "保存先: $relativePath$displayName"
            binding.tvSavePath.visibility = android.view.View.VISIBLE
            binding.btnDownload.text = "保存済み ✓"

            // 圧縮ファイルの保存(存在・サイズ確認済み)ができた後にのみ、
            // 設定が有効な場合は元動画を削除する
            if (shareableFile.exists() && shareableFile.length() > 0L) {
                deleteOriginalIfEnabled(selectedVideoUri)
            }

            withContext(Dispatchers.IO) {
                HistoryStore.add(
                    this@MainActivity,
                    HistoryEntry(
                        fileName = displayName,
                        filePath = shareableFile.absolutePath,
                        originalSizeBytes = originalFileSizeBytes,
                        compressedSizeBytes = shareableFile.length(),
                        resolutionLabel = resolutionLabelForSelectedRadio(),
                        qualityLabel = qualityLabelForSelectedRadio(),
                        timestampMs = System.currentTimeMillis()
                    )
                )
            }

            Toast.makeText(this@MainActivity, "動画を保存しました", Toast.LENGTH_SHORT).show()
          } catch (e: Exception) {
            android.util.Log.e("VideoCompressor", "download failed", e)
            binding.btnDownload.isEnabled = true
            binding.btnDownload.text = "ダウンロード"
            Toast.makeText(this@MainActivity, "動画の保存に失敗しました: ${e.message}", Toast.LENGTH_LONG).show()
          }
        }
    }

    // =====================================================================
    // 5. SNS共有（FileProvider + Intent.ACTION_SEND） - 単体モード
    // =====================================================================

    private fun shareCompressedVideo() {
        // ダウンロード前でもキャッシュ内のファイルから直接共有できる
        val file = previewFile
        if (file == null || !file.exists()) {
            Toast.makeText(this, "共有できる動画がありません", Toast.LENGTH_SHORT).show()
            return
        }
        shareFile(file)
    }

    private fun shareBatchItem(item: BatchVideoItem) {
        val file = item.savedFile
        if (file == null || !file.exists()) {
            Toast.makeText(this, "共有できる動画がありません", Toast.LENGTH_SHORT).show()
            return
        }
        shareFile(file)
    }

    private fun shareFile(file: File) {
      try {
        val contentUri: Uri = FileProvider.getUriForFile(
            this,
            "${applicationContext.packageName}.fileprovider",
            file
        )

        val shareType = when (file.extension.lowercase()) {
            "webp" -> "image/webp"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            else -> "video/mp4"
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = shareType
            putExtra(Intent.EXTRA_STREAM, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        startActivity(Intent.createChooser(shareIntent, "動画を共有"))
      } catch (e: Exception) {
        android.util.Log.e("VideoCompressor", "share failed", e)
        Toast.makeText(this, "共有に失敗しました", Toast.LENGTH_SHORT).show()
      }
    }

    // =====================================================================
    // 6. 一括圧縮モード: 複数動画を順番に圧縮し、都度共有ストレージへ保存する
    // =====================================================================

    private fun startBatchCompression() {
        if (batchItems.isEmpty()) return

        binding.btnCompress.isEnabled = false
        binding.btnSelectVideo.isEnabled = false
        binding.layoutBatchQueue.visibility = android.view.View.VISIBLE
        ensureNotificationPermission()
        currentBatchIndex = 0
        processNextBatchItem()
    }

    private fun processNextBatchItem() {
        if (currentBatchIndex < 0 || currentBatchIndex >= batchItems.size) {
            onBatchCompressionFinished()
            return
        }

        val item = batchItems[currentBatchIndex]

        // すでに失敗扱いになっている項目はスキップする
        if (item.status == BatchStatus.FAILED) {
            currentBatchIndex++
            processNextBatchItem()
            return
        }

        item.status = BatchStatus.COMPRESSING
        item.progress = 0
        batchAdapter.updateItem(currentBatchIndex)
        updateBatchProgressLabel()

        // 画像はTransformerではなくWebP変換経路で処理する
        if (item.isImage) {
            processImageBatchItem(item)
            return
        }

        val targetResolution = getTargetResolutionFor(item.width, item.height)
        // 一括圧縮では目標サイズ指定は使わず、画質ラジオの値を使う
        // （「おまかせ」の場合は項目ごとのメタデータから自動計算する）
        val targetBitrate = if (isAutoBitrateSelected()) {
            autoBitrateFromSource(item.bitrateBps, item.width, item.height, targetResolution)
        } else {
            getTargetBitrate()
        }
        val batchCodecMime = resolveVideoMimeType(forceH264 = false)
        val batchAudioBitrateBps = selectedAudioBitrateBps()
        val batchRemoveAudio = binding.chkRemoveAudio.isChecked

        val cacheOutputFile = File(cacheDir, "batch_${System.currentTimeMillis()}_$currentBatchIndex.mp4")

        val editedMediaItemBuilder = EditedMediaItem.Builder(MediaItem.fromUri(item.uri))
        if (targetResolution != null) {
            val (w, h) = targetResolution
            val presentation = Presentation.createForWidthAndHeight(
                w, h, Presentation.LAYOUT_SCALE_TO_FIT
            )
            editedMediaItemBuilder.setEffects(Effects(emptyList(), listOf(presentation)))
        }
        val editedMediaItem = editedMediaItemBuilder.build()

        val encoderFactory = VideoCompressionEngine.createEncoderFactory(
            this, targetBitrate, batchAudioBitrateBps
        )

        val batchTransformer = Transformer.Builder(applicationContext)
            .setVideoMimeType(batchCodecMime)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .setRemoveAudio(batchRemoveAudio)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    onBatchItemCompleted(cacheOutputFile)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    onBatchItemFailed(exportException.message ?: "不明なエラー")
                }
            })
            .build()

        transformer = batchTransformer
        batchTransformer.start(editedMediaItem, cacheOutputFile.absolutePath)
        startProgressPolling { progress ->
            val currentItem = batchItems.getOrNull(currentBatchIndex) ?: return@startProgressPolling
            currentItem.progress = progress
            batchAdapter.updateItem(currentBatchIndex)
            NotificationHelper.showCompressionProgressNotification(
                this,
                "一括圧縮しています (${currentBatchIndex + 1}/${batchItems.size})",
                currentItem.displayName,
                progress
            )
        }
    }

    /** 一括キュー内の画像1件をWebP化する(動画のTransformer経路の代わり) */
    private fun processImageBatchItem(item: BatchVideoItem) {
        val index = currentBatchIndex
        NotificationHelper.showCompressionProgressNotification(
            this, "一括圧縮しています (${index + 1}/${batchItems.size})", item.displayName, 0
        )
        lifecycleScope.launch {
            val tempOutput = File(cacheDir, "batch_img_${System.currentTimeMillis()}_$index.webp")
            val maxEdge = SettingsStore.getAutoCompressImageMaxEdge(this@MainActivity)
            val result = withContext(Dispatchers.Default) {
                ImageCompressionEngine.compressToWebP(
                    this@MainActivity, item.uri, tempOutput, maxEdge
                )
            }
            when (result) {
                is ImageCompressionEngine.Result.Success -> {
                    val suffix = SettingsStore.getCompressedSuffix(this@MainActivity)
                    val savedFile = withContext(Dispatchers.IO) {
                        saveToAppPrivateStorage(tempOutput, imageWebpName(item.displayName, suffix))
                    }
                    if (savedFile == null) {
                        item.status = BatchStatus.FAILED
                        item.errorMessage = "保存に失敗しました"
                    } else {
                        item.status = BatchStatus.DONE
                        item.compressedSizeBytes = savedFile.length()
                        item.savedFile = savedFile
                        // 保存が確認できて初めて、設定が有効な場合は元画像を削除する
                        if (savedFile.exists() && savedFile.length() > 0L) {
                            deleteOriginalIfEnabled(item.uri)
                        }
                    }
                }
                is ImageCompressionEngine.Result.Failure -> {
                    item.status = BatchStatus.FAILED
                    item.errorMessage = result.message
                }
            }
            batchAdapter.updateItem(index)
            updateBatchProgressLabel()
            currentBatchIndex++
            processNextBatchItem()
        }
    }

    /** 画像の変換後ファイル名(元のベース名 + 識別文字列 + .webp) */
    private fun imageWebpName(originalName: String, suffix: String): String {
        val dotIndex = originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        return "$base$suffix.webp"
    }

    private fun onBatchItemCompleted(cacheOutputFile: File) {
        stopProgressPolling()
        val index = currentBatchIndex
        val item = batchItems.getOrNull(index)
        if (item == null) {
            currentBatchIndex++
            processNextBatchItem()
            return
        }

        lifecycleScope.launch {
            val suffix = SettingsStore.getCompressedSuffix(this@MainActivity)
            val displayName = buildCompressedOutputName(item.displayName, suffix)

            // 一括圧縮モードでは、ここでは共有ストレージへ自動保存しない。
            // アプリ専用領域に置くだけにして、実際の保存(共有ストレージへの書き出し)は
            // 「ZIPでまとめてダウンロード」を押したタイミングでまとめて行う
            val savedFile = withContext(Dispatchers.IO) {
                // 普通の圧縮（一括）にも日付復元: 元動画の日付を本体へ焼き込んでから保存
                val originalDates = MediaDateHelper.captureOriginalDates(
                    context = this@MainActivity,
                    sourceUri = item.uri,
                    fallbackLastModifiedMs = queryLastModifiedMs(item.uri),
                    displayName = item.displayName
                )
                MediaDateHelper.stampCompressedOutput(cacheOutputFile, originalDates)
                saveToAppPrivateStorage(cacheOutputFile, displayName)?.also { saved ->
                    MediaDateHelper.stampCompressedOutput(saved, originalDates)
                }
            }

            if (savedFile == null) {
                item.status = BatchStatus.FAILED
                item.errorMessage = "保存に失敗しました"
            } else {
                item.status = BatchStatus.DONE
                item.compressedSizeBytes = savedFile.length()
                item.savedFile = savedFile
                // 圧縮ファイルの保存(存在・サイズ確認済み)ができた後にのみ、
                // 設定が有効な場合は元動画を削除する
                if (savedFile.exists() && savedFile.length() > 0L) {
                    deleteOriginalIfEnabled(item.uri)
                }
            }

            batchAdapter.updateItem(index)
            updateBatchProgressLabel()
            currentBatchIndex++
            processNextBatchItem()
        }
    }

    private fun onBatchItemFailed(message: String) {
        stopProgressPolling()
        val index = currentBatchIndex
        val item = batchItems.getOrNull(index)
        if (item != null) {
            item.status = BatchStatus.FAILED
            item.errorMessage = message
            batchAdapter.updateItem(index)
        }
        updateBatchProgressLabel()
        currentBatchIndex++
        processNextBatchItem()
    }

    private fun onBatchCompressionFinished() {
        NotificationHelper.cancelCompressionProgressNotification(this)
        binding.btnSelectVideo.isEnabled = true
        binding.btnCompress.isEnabled = true
        val doneCount = batchItems.count { it.status == BatchStatus.DONE }
        Toast.makeText(
            this,
            "一括圧縮が完了しました（$doneCount / ${batchItems.size} 件成功）",
            Toast.LENGTH_LONG
        ).show()

        binding.tvBatchSavePath.visibility = android.view.View.GONE
        if (doneCount > 0) {
            binding.btnBatchDownloadZip.visibility = android.view.View.VISIBLE
            binding.btnBatchDownloadZip.isEnabled = true
            binding.btnBatchDownloadZip.text = "ZIPでまとめてダウンロード（$doneCount 件）"
        } else {
            binding.btnBatchDownloadZip.visibility = android.view.View.GONE
        }
    }

    /**
     * 「ZIPでまとめてダウンロード」ボタン押下時の処理。
     * 一括圧縮が完了している動画をすべて1つのZIPにまとめ、共有ストレージ(Download)に保存する。
     * これを押すまでは共有ストレージへは何も書き出さない（自動ダウンロードしない）。
     */
    private fun downloadBatchResultsAsZip() {
        val doneItems = batchItems.filter { it.status == BatchStatus.DONE && it.savedFile?.exists() == true }
        if (doneItems.isEmpty()) {
            Toast.makeText(this, "ダウンロードできる動画がありません", Toast.LENGTH_SHORT).show()
            return
        }

        binding.btnBatchDownloadZip.isEnabled = false
        binding.btnBatchDownloadZip.text = "ZIPを作成中..."

        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val zipFile = try {
                    createZipFromBatchItems(doneItems)
                } catch (e: Exception) {
                    null
                } ?: return@withContext null
                saveZipToDownloads(zipFile)
            }

            if (result == null) {
                binding.btnBatchDownloadZip.isEnabled = true
                binding.btnBatchDownloadZip.text = "ZIPでまとめてダウンロード（${doneItems.size} 件）"
                Toast.makeText(this@MainActivity, "ZIPの保存に失敗しました", Toast.LENGTH_LONG).show()
                return@launch
            }

            val (zipFile, displayName) = result
            binding.btnBatchDownloadZip.text = "保存済み ✓"
            binding.tvBatchSavePath.text = "保存先: Download/$displayName"
            binding.tvBatchSavePath.visibility = android.view.View.VISIBLE

            val totalOriginal = doneItems.sumOf { it.originalSizeBytes }
            val totalCompressed = doneItems.sumOf { it.compressedSizeBytes }
            withContext(Dispatchers.IO) {
                HistoryStore.add(
                    this@MainActivity,
                    HistoryEntry(
                        fileName = displayName,
                        filePath = zipFile.absolutePath,
                        originalSizeBytes = totalOriginal,
                        compressedSizeBytes = totalCompressed,
                        resolutionLabel = resolutionLabelForSelectedRadio(),
                        qualityLabel = qualityLabelForSelectedRadio(),
                        timestampMs = System.currentTimeMillis()
                    )
                )
            }

            Toast.makeText(this@MainActivity, "ZIPを保存しました（${doneItems.size} 本）", Toast.LENGTH_SHORT).show()
        }
    }

    /** 一括圧縮結果のうち完了分を1つのZIPファイル(アプリのキャッシュ内)にまとめる。 */
    private fun createZipFromBatchItems(doneItems: List<BatchVideoItem>): File {
        val sdf = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())
        val zipFile = File(cacheDir, "compressed_videos_${sdf.format(Date())}.zip")
        ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
            val usedNames = mutableSetOf<String>()
            doneItems.forEach { item ->
                val source = item.savedFile ?: return@forEach
                // 同名ファイルがあった場合に備えて連番を振る
                var entryName = source.name
                var suffix = 1
                while (!usedNames.add(entryName)) {
                    entryName = "${source.nameWithoutExtension}_${suffix++}.${source.extension}"
                }
                zos.putNextEntry(ZipEntry(entryName).apply { time = source.lastModified() })
                source.inputStream().use { input -> input.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return zipFile
    }

    /**
     * 作成済みのZIPファイルを共有ストレージ(Download)へ保存する。
     * Android 10 (API 29)未満はDownloadsコレクションが無いため、アプリ専用領域にのみ保存する。
     */
    private fun saveZipToDownloads(zipFile: File): Pair<File, String>? {
        return try {
            val displayName = zipFile.name

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val mediaStoreUri = contentResolver.insert(collection, values)
                if (mediaStoreUri != null) {
                    contentResolver.openOutputStream(mediaStoreUri)?.use { out ->
                        zipFile.inputStream().use { input -> input.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    contentResolver.update(mediaStoreUri, values, null, null)
                }
            }

            // FileProviderで共有・履歴表示できるよう、アプリ専用ディレクトリにもコピーしておく
            val appDownloadsDir = File(getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(filesDir, "Download"), OUTPUT_SUB_DIR)
            if (!appDownloadsDir.exists()) appDownloadsDir.mkdirs()
            val shareableZip = File(appDownloadsDir, displayName)
            FileOutputStream(shareableZip).use { out ->
                zipFile.inputStream().use { input -> input.copyTo(out) }
            }
            zipFile.delete()

            shareableZip to displayName
        } catch (e: Exception) {
            null
        }
    }

    private fun updateBatchProgressLabel() {
        val finishedCount = batchItems.count {
            it.status == BatchStatus.DONE || it.status == BatchStatus.FAILED
        }
        binding.tvBatchProgress.text = "$finishedCount / ${batchItems.size} 完了"
    }

    override fun onPause() {
        super.onPause()
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopProgressPolling()
        NotificationHelper.cancelCompressionProgressNotification(this)
        exoPlayer?.release()
        exoPlayer = null
        transformer?.cancel()
        transformer = null
    }
}
