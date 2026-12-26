package com.example.videocompressor

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MimeTypes
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.io.File
import java.util.ArrayDeque
import java.util.Calendar
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 指定フォルダを定期的にスキャンし、未圧縮の動画を検出して自動で圧縮・安全に置換する
 * バックグラウンドWorker。「夜間 + 充電中」の利用を主に想定している。
 *
 * 通常の定期実行(WorkManagerのConstraintsで充電中のみ実行される)に加えて、
 * 設定画面の「今すぐ一括実行」からは [KEY_MANUAL_RUN] = true を渡すことで、
 * 時間帯・Wi-Fi条件を無視していつでも1回だけ実行できる。
 */
class AutoCompressWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    private val isManualRun: Boolean get() = inputData.getBoolean(KEY_MANUAL_RUN, false)

    override suspend fun doWork(): Result {
        // [FIX] 定期実行(periodic)と「今すぐ一括実行」(one-time)は別々のユニーク名で
        // 登録されていたため、同じフォルダに対して2つのWorkerが同時に走り得た。
        // 同じ動画を二重圧縮して元を消すなどの競合を防ぐため、プロセス内で1本に絞る。
        // 取れなかった場合は、定期側は今回の実行をスキップ(次回の間隔で再試行)、
        // 手動側はretry(バックオフ後に再試行)とする。
        if (!isRunning.compareAndSet(false, true)) {
            return if (isManualRun) Result.retry() else Result.success()
        }
        try {
            return runCompress()
        } finally {
            isRunning.set(false)
        }
    }

    private suspend fun runCompress(): Result {
        val context = applicationContext

        if (!isManualRun && !SettingsStore.isAutoCompressEnabled(context)) {
            return Result.success()
        }

        // [FIX] 監視対象フォルダを複数選べるようにしたため、一覧を取得して順に処理する
        val folderUriStrings = SettingsStore.getAutoCompressFolderUris(context)
        if (folderUriStrings.isEmpty()) return Result.success()

        if (!isManualRun) {
            // 「中断」ボタンで止められた時間帯は、残りの時間帯いっぱい自動実行しない。
            // （「今すぐ一括実行」は手動実行なので、この記録があっても実行される）
            if (SettingsStore.getAutoSuppressedWindowDate(context) == currentWindowDateKey(context)) {
                return Result.success()
            }
            // [FIX] 時間帯・Wi-Fi・充電中の各条件は、WorkManagerのConstraintsだけに頼らず
            // 実行の瞬間にもう一度ここで確認する。Constraintsは「スケジュール時点の条件」を
            // OS側に伝える宣言的な仕組みでしかなく、端末やAndroidバージョンによっては
            // (バッテリー残量の通知遅延やOEM独自の省電力機能などにより)実際には条件を
            // 満たしていないタイミングでWorkerが起動してしまうことがあるため。
            if (!isWithinTimeWindow(context)) return Result.success()
            if (SettingsStore.isAutoCompressWifiOnly(context) && !isOnUnmeteredWifi(context)) {
                return Result.success()
            }
            if (SettingsStore.isAutoCompressRequireCharging(context) && !isCharging(context)) {
                return Result.success()
            }
            // [FIX] バッテリー残量ガード(0で無効)。残量が乏しい状態での再エンコードは
            // 途中で強制終了されやすく、やり直しになるため実行しない。
            // 残量を取得できない場合も、安全側に倒してスキップする。
            val minBatteryPercent = SettingsStore.getAutoCompressMinBatteryPercent(context)
            if (minBatteryPercent > 0) {
                val currentPercent = currentBatteryPercent(context)
                if (currentPercent < 0 || currentPercent < minBatteryPercent) {
                    return Result.success()
                }
            }
        }

        // 前回の実行で残った中断フラグはここで消す（実行開始後に押された分だけを拾うため）
        SettingsStore.clearAutoStopRequested(context)

        try {
            setForeground(createForegroundInfo("フォルダを確認しています..."))
        } catch (e: Exception) {
            // フォアグラウンド昇格に失敗しても処理自体は継続する
        }

        // 前回の異常終了(プロセス強制終了・端末再起動など)時に残った一時ファイルを削除する
        cleanupStaleTempFiles(context)

        val suffix = SettingsStore.getCompressedSuffix(context)
        val minSizeBytes = SettingsStore.getAutoCompressMinSizeMb(context) * 1024L * 1024L
        val maxPerRun = SettingsStore.getAutoCompressMaxPerRun(context)
        val excludeKeywords = SettingsStore.getAutoCompressExcludeKeywords(context)
        val qualitySetting = SettingsStore.getAutoCompressQuality(context)
        val resolutionSetting = SettingsStore.getAutoCompressResolution(context)
        // コーデック / 音声ビットレート / ミュート設定(設定画面の「自動軽量化」から)
        val codecSetting = SettingsStore.getAutoCompressCodec(context)
        val audioBitrateKbps = SettingsStore.getAutoCompressAudioBitrateKbps(context)
        val removeAudioSetting = SettingsStore.isAutoCompressRemoveAudio(context)

        // 画像の自動圧縮(WebP化)の設定
        val imagesEnabled = SettingsStore.isAutoCompressImagesEnabled(context)
        val imageMaxEdgePx = SettingsStore.getAutoCompressImageMaxEdge(context)

        // ---- 全フォルダを順に処理して結果を合算する ----
        var successCount = 0
        var failCount = 0
        var totalOriginal = 0L
        var totalCompressed = 0L
        var skipCount = 0
        var lastSkipReason: String? = null
        var alreadyProcessedCount = 0
        var stoppedEarly = false
        var inaccessibleFolderCount = 0
        var totalTargetCount = 0
        // 画像分の集計(通知で動画と分けて出す)
        var imageSuccessCount = 0
        var imageSkipCount = 0
        var imageTotalOriginal = 0L
        var imageTotalCompressed = 0L

        for (folderUriString in folderUriStrings) {
            if (stoppedEarly) break

            // フォルダ個別の設定があれば、全体の設定よりそれを優先する
            val profile = SettingsStore.getFolderProfile(context, folderUriString)
            val folderQuality = profile?.quality ?: qualitySetting
            val folderResolution = profile?.resolution ?: resolutionSetting
            val folderCodec = profile?.codec ?: codecSetting
            val folderAudioKbps = profile?.audioBitrateKbps ?: audioBitrateKbps
            val folderRemoveAudio = profile?.removeAudio ?: removeAudioSetting

            val outcome = processFolder(
                context = context,
                folderUri = Uri.parse(folderUriString),
                suffix = suffix,
                minSizeBytes = minSizeBytes,
                maxPerRun = maxPerRun,
                excludeKeywords = excludeKeywords,
                qualitySetting = folderQuality,
                resolutionSetting = folderResolution,
                targetBitrateBps = bitrateBpsFor(folderQuality),
                autoCodecMime = mimeForCodec(folderCodec),
                audioBitrateKbps = folderAudioKbps,
                removeAudioSetting = folderRemoveAudio,
                useAutoBitrate = folderQuality == QUALITY_AUTO
            )

            if (outcome == null && !imagesEnabled) {
                // 権限が失効している等でこのフォルダにアクセスできない場合は、他を続行する
                inaccessibleFolderCount++
                continue
            }

            if (outcome != null) {
                successCount += outcome.successCount
                failCount += outcome.failCount
                skipCount += outcome.skipCount
                totalOriginal += outcome.totalOriginal
                totalCompressed += outcome.totalCompressed
                alreadyProcessedCount += outcome.alreadyProcessedCount
                totalTargetCount += outcome.targetCount
                if (outcome.lastSkipReason != null) lastSkipReason = outcome.lastSkipReason
                if (outcome.stoppedEarly) stoppedEarly = true
            }

            // 同じフォルダ内の画像もWebP化する(動画と同じ置換・日付復元の流儀)
            if (imagesEnabled && !stoppedEarly) {
                val imageOutcome = processFolderImages(
                    context = context,
                    folderUri = Uri.parse(folderUriString),
                    suffix = suffix,
                    excludeKeywords = excludeKeywords,
                    maxLongEdgePx = imageMaxEdgePx
                )
                if (imageOutcome == null) {
                    if (outcome == null) inaccessibleFolderCount++
                } else {
                    imageSuccessCount += imageOutcome.successCount
                    failCount += imageOutcome.failCount
                    imageSkipCount += imageOutcome.skipCount
                    imageTotalOriginal += imageOutcome.totalOriginal
                    imageTotalCompressed += imageOutcome.totalCompressed
                    alreadyProcessedCount += imageOutcome.alreadyProcessedCount
                    totalTargetCount += imageOutcome.targetCount
                    if (imageOutcome.lastSkipReason != null) {
                        lastSkipReason = imageOutcome.lastSkipReason
                    }
                    if (imageOutcome.stoppedEarly) stoppedEarly = true
                }
            }
        }

        // 手動実行で処理対象が1本も無かった場合は、理由(アクセス不可/対象なし)を通知する
        if (isManualRun && totalTargetCount == 0 && !stoppedEarly) {
            val message = if (inaccessibleFolderCount > 0 &&
                inaccessibleFolderCount == folderUriStrings.size
            ) {
                "対象フォルダにアクセスできませんでした。設定画面でフォルダを選び直してください。"
            } else {
                "圧縮対象の未圧縮動画は見つかりませんでした。"
            }
            NotificationHelper.showResultNotification(context, "自動軽量化", message)
        }

        // ユーザーが「中断」を押していたら、この時間帯はもう自動で動かさない。
        // 続きの自動再開（下の scheduleContinuation）もしない。
        val userStopped = SettingsStore.isAutoStopRequested(context)
        if (userStopped) {
            SettingsStore.clearAutoStopRequested(context)
            SettingsStore.setAutoSuppressedWindowDate(context, currentWindowDateKey(context))
        }

        // [FIX] 時間帯終了・1回あたりの処理上限で中断した場合は、続きを自動で再開する。
        // 従来は中断した時点で残りが放置され、時間帯が実質機能していなかった。
        if (stoppedEarly && !userStopped && (successCount > 0 || imageSuccessCount > 0)) {
            scheduleContinuation(context)
        }

        notifyResult(
            context = context,
            successCount = successCount,
            failCount = failCount,
            totalOriginal = totalOriginal,
            totalCompressed = totalCompressed,
            skipCount = skipCount,
            lastSkipReason = lastSkipReason,
            alreadyProcessedCount = alreadyProcessedCount,
            stoppedEarly = stoppedEarly,
            imageSuccessCount = imageSuccessCount,
            imageSkipCount = imageSkipCount,
            imageTotalOriginal = imageTotalOriginal,
            imageTotalCompressed = imageTotalCompressed,
            userStopped = userStopped
        )
        return Result.success()
    }

    /** 1回の実行分の集計値(フォルダごとに集めて合算する) */
    private data class FolderOutcome(
        val successCount: Int,
        val failCount: Int,
        val skipCount: Int,
        val totalOriginal: Long,
        val totalCompressed: Long,
        val alreadyProcessedCount: Int,
        val targetCount: Int,
        val lastSkipReason: String?,
        val stoppedEarly: Boolean
    )

    /**
     * 1つのフォルダを処理する。
     * フォルダ自体にアクセスできない(権限失効など)場合は null を返し、
     * 呼び出し側は他のフォルダの処理を続行する。
     */
    private suspend fun processFolder(
        context: Context,
        folderUri: Uri,
        suffix: String,
        minSizeBytes: Long,
        maxPerRun: Int,
        excludeKeywords: List<String>,
        qualitySetting: String,
        resolutionSetting: String,
        targetBitrateBps: Int,
        autoCodecMime: String,
        audioBitrateKbps: Int,
        removeAudioSetting: Boolean,
        useAutoBitrate: Boolean
    ): FolderOutcome? {

        // 前回のコピーが中断された際に残った「書きかけファイル」を先に掃除する
        cleanupPartialFiles(context, folderUri)

        // [FIX] 書き込み中・編集中の動画を掴まないよう、最終更新から一定時間経過したものだけを
        // 対象にする(カメラの録画直後や編集アプリの保存中に元を削除する危険を防ぐ)
        val scanned = FolderVideoScanner.scanUncompressedVideos(
            context, folderUri, suffix, MIN_AGE_MS, excludeKeywords
        ) ?: return null

        // [FIX] 処理済み台帳(文書URI)に記録済みの動画は除外する。
        // ファイル名サフィックスだけを見ていたころは、サフィックス設定を変更した瞬間に
        // 圧縮済みファイル(元はすでに削除済み)が未圧縮扱いになり再圧縮されていた。
        // 一度スキップした動画(圧縮しても小さくならなかった等)も台帳に記録し、
        // 毎回くり返し圧縮を試してしまう無駄を防ぐため、同様に対象から外す。
        var alreadyProcessedCount = 0
        val targets = scanned.filter { video ->
            when {
                SettingsStore.isAutoCompressProcessed(
                    context, video.documentFile.uri.toString()
                ) -> {
                    alreadyProcessedCount++
                    false
                }
                SettingsStore.isAutoCompressSkipped(
                    context, video.documentFile.uri.toString()
                ) -> {
                    alreadyProcessedCount++
                    false
                }
                else -> video.sizeBytes >= minSizeBytes
            }
        }


        if (targets.isEmpty()) {
            // このフォルダには対象が無かっただけなので、他のフォルダの処理は続ける
            return FolderOutcome(
                successCount = 0,
                failCount = 0,
                skipCount = 0,
                totalOriginal = 0L,
                totalCompressed = 0L,
                alreadyProcessedCount = alreadyProcessedCount,
                targetCount = 0,
                lastSkipReason = null,
                stoppedEarly = false
            )
        }

        var successCount = 0
        var failCount = 0
        var totalOriginal = 0L
        var totalCompressed = 0L
        // [FIX] 効果が無かった/検証できなかったために元動画を残した件数
        var skipCount = 0
        var lastSkipReason: String? = null
        // [FIX] 時間帯終了または1回あたりの処理上限で中断したか
        var stoppedEarly = false

        for ((index, video) in targets.withIndex()) {
            // ユーザーが実行中通知の「中断」を押したら、処理中の動画を最後に終了する
            if (SettingsStore.isAutoStopRequested(context)) {
                stoppedEarly = true
                break
            }
            // [FIX] 時間帯を過ぎたら中断し、後で続行する。従来は開始時に1回しか判定しないため、
            // 夜間に開始した実行が設定した時間帯を過ぎても朝まで走り続けていた。
            if (!isManualRun && !isWithinTimeWindow(context)) {
                stoppedEarly = true
                break
            }
            // [FIX] 本数上限は「0(既定)=無制限」にした。「何本までで止めるか」よりも
            //  「実行中に条件が崩れたら止める」判定の方が意味のある安全装置になる。
            //  WorkManager の Constraints は「起動時の判定」なので、充電が外れたままや
            //  バッテリーが尽きたまま長時間走り続けることを防げない(強制終了の原因になる)。
            if (!isManualRun && shouldStopForResource(context)) {
                stoppedEarly = true
                break
            }
            // 上限を設けた場合のみ本数で止める(0 = 無制限)
            if (maxPerRun > 0 && successCount + failCount >= maxPerRun) {
                stoppedEarly = true
                break
            }

            try {
                setForeground(
                    createForegroundInfo("自動で軽量化しています (${index + 1}/${targets.size}): ${video.name}")
                )
            } catch (e: Exception) {
                // 無視して続行
            }

            val tempOutput = File(context.cacheDir, "auto_${System.currentTimeMillis()}_$index.mp4")

            // 元動画の「撮影日時/追加日時」を、圧縮でファイルを作り直す前に控えておく
            // (そのままだとギャラリーアプリでの表示日付が圧縮した瞬間の日付になってしまうため)
            val originalDates = MediaDateHelper.captureOriginalDates(
                context, video.documentFile.uri, video.documentFile.lastModified(), video.name
            )

            // 動画自体の向き(縦長/横長)を調べ、解像度設定に合わせて縦横を決める
            // （縦長動画に横長の解像度をそのまま当てるとピラーボックス化してしまうため）
            val sourceDimensions = getVideoDimensions(context, video.documentFile.uri)
            val targetWidthHeight = sourceDimensions?.let { (w, h) ->
                computeTargetResolution(resolutionSetting, w, h)
            }

            // [FIX] 「おまかせ」選択時は、元動画のビットレートと画素数から自動で決める。
            // フォルダごとの設定なので、動画ごとに計算する。
            val effectiveBitrateBps = if (useAutoBitrate) {
                VideoCompressionEngine.resolveAutoBitrateBps(
                    readVideoBitrate(context, video.documentFile.uri),
                    sourceDimensions?.first ?: 0,
                    sourceDimensions?.second ?: 0,
                    targetWidthHeight?.first,
                    targetWidthHeight?.second
                )
            } else {
                targetBitrateBps
            }

            val progressCallback: (Int) -> Unit = { progress ->
                NotificationHelper.showCompressionProgressNotification(
                    context,
                    "自動で軽量化しています (${index + 1}/${targets.size})",
                    video.name,
                    progress,
                    showStopAction = true
                )
            }

            var compressionResult = VideoCompressionEngine.compress(
                context = context,
                inputUri = video.documentFile.uri,
                outputFile = tempOutput,
                targetWidthHeight = targetWidthHeight,
                targetBitrateBps = effectiveBitrateBps,
                videoMimeType = autoCodecMime,
                audioBitrateBps = audioBitrateKbps * 1000,
                removeAudio = removeAudioSetting,
                onProgress = progressCallback
            )

            // [FIX v1.3] 端末のエンコーダが指定ビットレートを無言で捨てると
            // (DefaultEncoderFactoryのフォールバックで元ビットレートに落ちる)、
            // 「成功」でも元とほぼ同じサイズになることがある(実例: 中画質4Mbps指定で
            // 622MB→622MB)。ビットレート指定ありで1割も縮んでおらず、元の
            // ビットレートから見て本来もっと縮むはずの動画なら、フォールバック
            // 無効+H.264で1回だけ再試行する。
            var strictRetryFailed = false
            if (compressionResult is VideoCompressionEngine.Result.Success &&
                effectiveBitrateBps > 0 &&
                tempOutput.exists() &&
                tempOutput.length() * 10 >= video.sizeBytes * 9
            ) {
                val sourceBitrateBps = readVideoBitrate(context, video.documentFile.uri)
                val targetTotalBps = effectiveBitrateBps.toLong() + audioBitrateKbps * 1000L
                if (sourceBitrateBps > 0 && sourceBitrateBps * 4L > targetTotalBps * 5L) {
                    tempOutput.delete()
                    val retryResult = VideoCompressionEngine.compress(
                        context = context,
                        inputUri = video.documentFile.uri,
                        outputFile = tempOutput,
                        targetWidthHeight = targetWidthHeight,
                        targetBitrateBps = effectiveBitrateBps,
                        videoMimeType = MimeTypes.VIDEO_H264,
                        audioBitrateBps = audioBitrateKbps * 1000,
                        removeAudio = removeAudioSetting,
                        strictBitrate = true,
                        onProgress = progressCallback
                    )
                    compressionResult = retryResult
                    strictRetryFailed =
                        retryResult is VideoCompressionEngine.Result.Failure
                }
            }

            when (compressionResult) {
                is VideoCompressionEngine.Result.Success -> {
                    // [FIX] 「圧縮が成功したこと」と「元動画を削除してよいこと」は別問題。
                    // 低ビットレート設定では元より大きな出力になることもあり、また
                    // 書き込み途中のファイルでも成功扱いになることがある。
                    // (a) 元より大きくない (b) 再生可能な動画として成立している
                    // の2点を確認できて初めて、元動画に手をつける。
                    // [FIX v1.3] ビットレート指定ありの場合は「1割以上縮んだ」ときだけ
                    // 効果があったとみなす。それ未満は元動画を残し、印も付けない
                    // (少しでも小さければ印が付く従来仕様だと、ほぼ同じサイズの
                    // ファイルに圧縮済みの印が付いてしまっていた)。
                    val noEffectThreshold = if (effectiveBitrateBps > 0) {
                        video.sizeBytes * 9 / 10
                    } else {
                        video.sizeBytes
                    }
                    val skipReason = when {
                        !tempOutput.exists() || tempOutput.length() <= 0L ->
                            "圧縮出力が空でした"
                        tempOutput.length() >= noEffectThreshold ->
                            if (effectiveBitrateBps > 0) {
                                "圧縮効果が小さいため元動画を残しました"
                            } else {
                                "圧縮効果が無いため元動画を残しました"
                            }
                        !isPlayableVideo(tempOutput) ->
                            "圧縮出力を検証できなかったため元動画を残しました"
                        else -> null
                    }

                    if (skipReason != null) {
                        skipCount++
                        lastSkipReason = skipReason
                        // 一度スキップした動画は台帳に記録し、二度と圧縮を試みない
                        // (小さくならない動画を毎晩再圧縮する無駄とバッテリー消費を防ぐ)
                        SettingsStore.markAutoCompressSkipped(
                            context, video.documentFile.uri.toString()
                        )
                        tempOutput.delete()
                    } else {
                        // [FIX] 圧縮後のファイル本体に元の撮影日時を焼き込んでからコピーする。
                        // MP4の埋め込みcreation_timeはバイト列の一部なのでコピー先にも伝わる。
                        MediaDateHelper.stampCompressedOutput(tempOutput, originalDates)

                        val replaceResult = safelyReplaceWithCompressed(
                            context = context,
                            originalDoc = video.documentFile,
                            compressedFile = tempOutput,
                            originalName = video.name,
                            suffix = suffix,
                            originalDates = originalDates
                        )
                        tempOutput.delete()

                        if (replaceResult != null) {
                            val (savedSize, newUri) = replaceResult
                            successCount++
                            totalOriginal += video.sizeBytes
                            totalCompressed += savedSize

                            // [FIX] 以後はこの文書を再圧縮対象にしない(処理済み台帳へ記録)
                            SettingsStore.markAutoCompressProcessed(
                                context, video.documentFile.uri.toString()
                            )

                            // 元動画の日付を、圧縮後の新しいファイルに書き戻す。
                            // (MediaStoreへ直接insertできた場合は、insert時点で正しい日付を
                            //  指定済みなので、この書き戻しは不要 - SAF経由のフォールバック時のみ行う)
                            if (newUri.authority != MediaStore.AUTHORITY) {
                                MediaDateHelper.restoreDatesForDocument(
                                    context, newUri, originalDates,
                                    insertSuffixIntoName(video.name, suffix)
                                )
                            }

                            HistoryStore.add(
                                context,
                                HistoryEntry(
                                    fileName = insertSuffixIntoName(video.name, suffix),
                                    // [FIX] フォルダのツリーURIではなく、保存した実体のURIを残す。
                                    // 履歴画面からそのまま共有できるようにするため。
                                    filePath = newUri.toString(),
                                    contentUriString = newUri.toString(),
                                    originalSizeBytes = video.sizeBytes,
                                    compressedSizeBytes = savedSize,
                                    resolutionLabel = resolutionLabelFor(resolutionSetting),
                                    qualityLabel = "自動軽量化(${qualityLabelFor(qualitySetting)})",
                                    timestampMs = System.currentTimeMillis()
                                )
                            )
                        } else {
                            failCount++
                        }
                    }
                }
                is VideoCompressionEngine.Result.Failure -> {
                    if (strictRetryFailed) {
                        // [FIX v1.3] 通常・厳密の2方式ともダメだった動画は、毎晩
                        // 再試行し続けないようスキップとして台帳に記録する
                        skipCount++
                        lastSkipReason =
                            "指定ビットレートで圧縮できなかったため元動画を残しました"
                        SettingsStore.markAutoCompressSkipped(
                            context, video.documentFile.uri.toString()
                        )
                    } else {
                        failCount++
                    }
                    tempOutput.delete()
                }
            }
        }

        return FolderOutcome(
            successCount = successCount,
            failCount = failCount,
            skipCount = skipCount,
            totalOriginal = totalOriginal,
            totalCompressed = totalCompressed,
            alreadyProcessedCount = alreadyProcessedCount,
            targetCount = targets.size,
            lastSkipReason = lastSkipReason,
            stoppedEarly = stoppedEarly
        )
    }

    /**
     * 1つのフォルダ内の画像をWebP化する。動画側の processFolder と同じ流儀:
     * 圧縮 → 「元より小さい」「デコード可能」の検証 → 安全な置換 → 台帳・履歴への記録。
     * フォルダ自体にアクセスできない場合は null を返す。
     */
    private suspend fun processFolderImages(
        context: Context,
        folderUri: Uri,
        suffix: String,
        excludeKeywords: List<String>,
        maxLongEdgePx: Int
    ): FolderOutcome? {
        val scanned = FolderVideoScanner.scanUncompressedImages(
            context, folderUri, suffix, MIN_AGE_MS, excludeKeywords
        ) ?: return null

        var alreadyProcessedCount = 0
        val targets = scanned.filter { image ->
            val key = image.documentFile.uri.toString()
            when {
                SettingsStore.isAutoCompressProcessed(context, key) -> {
                    alreadyProcessedCount++
                    false
                }
                SettingsStore.isAutoCompressSkipped(context, key) -> {
                    alreadyProcessedCount++
                    false
                }
                else -> true
            }
        }

        if (targets.isEmpty()) {
            return FolderOutcome(
                successCount = 0,
                failCount = 0,
                skipCount = 0,
                totalOriginal = 0L,
                totalCompressed = 0L,
                alreadyProcessedCount = alreadyProcessedCount,
                targetCount = 0,
                lastSkipReason = null,
                stoppedEarly = false
            )
        }

        var successCount = 0
        var failCount = 0
        var skipCount = 0
        var lastSkipReason: String? = null
        var totalOriginal = 0L
        var totalCompressed = 0L
        var stoppedEarly = false

        for ((index, image) in targets.withIndex()) {
            // ユーザーが実行中通知の「中断」を押したら、処理中の画像を最後に終了する
            if (SettingsStore.isAutoStopRequested(context)) {
                stoppedEarly = true
                break
            }
            if (!isManualRun && !isWithinTimeWindow(context)) {
                stoppedEarly = true
                break
            }
            if (!isManualRun && shouldStopForResource(context)) {
                stoppedEarly = true
                break
            }

            try {
                setForeground(
                    createForegroundInfo("画像を自動で軽量化しています (${index + 1}/${targets.size}): ${image.name}")
                )
            } catch (e: Exception) {
                // 無視して続行
            }

            val tempOutput = File(context.cacheDir, "img_${System.currentTimeMillis()}_$index.webp")

            // 日付はEXIFの撮影日時を最優先し、取れない場合は動画と同じ取得経路に任せる
            val sourceInfo = ImageCompressionEngine.readSourceInfo(context, image.documentFile.uri)
            val fallbackDates = MediaDateHelper.captureOriginalDates(
                context, image.documentFile.uri, image.lastModifiedMs, image.name
            )
            val originalDates = if (sourceInfo?.exifTakenMs != null) {
                MediaDateHelper.OriginalDates(
                    lastModifiedMs = fallbackDates.lastModifiedMs,
                    dateTakenMs = sourceInfo.exifTakenMs,
                    dateAddedSec = fallbackDates.dateAddedSec
                )
            } else {
                fallbackDates
            }

            when (val result = ImageCompressionEngine.compressToWebP(
                context, image.documentFile.uri, tempOutput, maxLongEdgePx
            )) {
                is ImageCompressionEngine.Result.Success -> {
                    val skipReason = when {
                        !tempOutput.exists() || tempOutput.length() <= 0L ->
                            "圧縮出力が空でした"
                        tempOutput.length() >= image.sizeBytes ->
                            "圧縮効果が無いため元画像を残しました"
                        !ImageCompressionEngine.isDecodableImage(tempOutput) ->
                            "圧縮出力を検証できなかったため元画像を残しました"
                        else -> null
                    }

                    if (skipReason != null) {
                        skipCount++
                        lastSkipReason = skipReason
                        // 一度スキップした画像は台帳に記録し、二度と変換を試みない
                        SettingsStore.markAutoCompressSkipped(
                            context, image.documentFile.uri.toString()
                        )
                        tempOutput.delete()
                    } else {
                        val replaceResult = safelyReplaceImageWithCompressed(
                            context = context,
                            originalDoc = image.documentFile,
                            compressedFile = tempOutput,
                            originalName = image.name,
                            suffix = suffix,
                            originalDates = originalDates
                        )
                        tempOutput.delete()

                        if (replaceResult != null) {
                            val (savedSize, newUri) = replaceResult
                            successCount++
                            totalOriginal += image.sizeBytes
                            totalCompressed += savedSize

                            SettingsStore.markAutoCompressProcessed(
                                context, image.documentFile.uri.toString()
                            )

                            HistoryStore.add(
                                context,
                                HistoryEntry(
                                    fileName = imageWebpName(image.name, suffix),
                                    filePath = newUri.toString(),
                                    contentUriString = newUri.toString(),
                                    originalSizeBytes = image.sizeBytes,
                                    compressedSizeBytes = savedSize,
                                    resolutionLabel = if (maxLongEdgePx > 0) {
                                        "長辺${maxLongEdgePx}px"
                                    } else {
                                        "元のまま"
                                    },
                                    qualityLabel = "画像(WebP)",
                                    timestampMs = System.currentTimeMillis()
                                )
                            )
                        } else {
                            failCount++
                        }
                    }
                }
                is ImageCompressionEngine.Result.Failure -> {
                    failCount++
                    tempOutput.delete()
                }
            }
        }

        return FolderOutcome(
            successCount = successCount,
            failCount = failCount,
            skipCount = skipCount,
            totalOriginal = totalOriginal,
            totalCompressed = totalCompressed,
            alreadyProcessedCount = alreadyProcessedCount,
            targetCount = targets.size,
            lastSkipReason = lastSkipReason,
            stoppedEarly = stoppedEarly
        )
    }

    /** 画像の変換後ファイル名(元のベース名 + 識別文字列 + .webp) */
    private fun imageWebpName(originalName: String, suffix: String): String {
        val dotIndex = originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        return "$base$suffix.webp"
    }

    /**
     * 変換後のWebPを安全に元画像と置き換える(動画版 safelyReplaceWithCompressed の画像版)。
     * 書き込みとサイズ検証がすべて通って初めて元ファイルを削除する。
     * 成功した場合は (保存後サイズ, 新しいURI) を返す。
     */
    private fun safelyReplaceImageWithCompressed(
        context: Context,
        originalDoc: DocumentFile,
        compressedFile: File,
        originalName: String,
        suffix: String,
        originalDates: MediaDateHelper.OriginalDates
    ): Pair<Long, Uri>? {
        if (!compressedFile.exists() || compressedFile.length() <= 0L) return null

        val parent = originalDoc.parentFile ?: return null
        val newName = imageWebpName(originalName, suffix)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val viaMediaStore = tryInsertImageViaMediaStore(
                context, originalDoc, compressedFile, newName, originalDates
            )
            if (viaMediaStore != null) {
                val (insertedSize, insertedUri) = viaMediaStore
                val sizeLooksTruncated =
                    insertedSize > 0L && insertedSize != compressedFile.length()
                if (!sizeLooksTruncated) {
                    try {
                        originalDoc.delete()
                    } catch (e: Exception) {
                        // 無視
                    }
                    return viaMediaStore
                }
                try {
                    context.contentResolver.delete(insertedUri, null, null)
                } catch (e: Exception) {
                    // 無視
                }
            }
        }

        // SAF経由のフォールバック(書きかけ名で書いてから改名する)
        val partialDoc = try {
            parent.createFile("image/webp", partialNameFor(newName))
        } catch (e: Exception) {
            null
        } ?: return null

        val writeSucceeded = try {
            context.contentResolver.openOutputStream(partialDoc.uri)?.use { out ->
                compressedFile.inputStream().use { input -> input.copyTo(out) }
            } != null
        } catch (e: Exception) {
            false
        }

        if (!writeSucceeded) {
            try { partialDoc.delete() } catch (e: Exception) { /* 無視 */ }
            return null
        }

        val savedLength = partialDoc.length()
        if (!partialDoc.exists() || savedLength <= 0L ||
            (compressedFile.length() > 0L && savedLength != compressedFile.length())
        ) {
            try { partialDoc.delete() } catch (e: Exception) { /* 無視 */ }
            return null
        }

        val newDoc = renameDocument(context, partialDoc.uri, newName)
        if (newDoc == null) {
            try { partialDoc.delete() } catch (e: Exception) { /* 無視 */ }
            return null
        }

        try {
            originalDoc.delete()
        } catch (e: Exception) {
            // 無視
        }

        // SAF経由で作ったファイルはMediaStoreのinsert経路を通らないため、
        // 実ファイルの更新日時を元の日時に寄せて再スキャンし、撮影日時を復元する
        stampImageFileDates(context, newDoc.uri, originalDates)

        return savedLength to newDoc.uri
    }

    /** MediaStore(画像)へ直接insertする形で変換後のWebPを保存する。失敗時はnull */
    private fun tryInsertImageViaMediaStore(
        context: Context,
        originalDoc: DocumentFile,
        compressedFile: File,
        newName: String,
        originalDates: MediaDateHelper.OriginalDates
    ): Pair<Long, Uri>? {
        val relativePath = deriveRelativePath(originalDoc.uri) ?: return null
        val resolver = context.contentResolver

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, newName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/webp")
            put(MediaStore.Images.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Images.Media.IS_PENDING, 1)
            MediaDateHelper.applyToContentValues(this, originalDates)
        }

        val insertedUri = try {
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            null
        } ?: return null

        val writeSucceeded = try {
            resolver.openOutputStream(insertedUri)?.use { out ->
                compressedFile.inputStream().use { input -> input.copyTo(out) }
            } != null
        } catch (e: Exception) {
            false
        }

        if (!writeSucceeded) {
            try {
                resolver.delete(insertedUri, null, null)
            } catch (e: Exception) {
                // 無視
            }
            return null
        }

        try {
            val doneValues = ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }
            resolver.update(insertedUri, doneValues, null, null)
        } catch (e: Exception) {
            // 無視
        }

        // 実ファイルの更新日時を元の日時に寄せて再スキャンする
        // (ギャラリーはWebP内のEXIF撮影日時と併せて日付を判断するため)
        stampImageFileDates(context, insertedUri, originalDates)

        val savedLength = try {
            resolver.openFileDescriptor(insertedUri, "r")?.use { it.statSize }
                ?: compressedFile.length()
        } catch (e: Exception) {
            compressedFile.length()
        }

        return savedLength to insertedUri
    }

    /** 実ファイルのmtimeを元の日時に寄せ、MediaScannerに画像として再スキャンさせる */
    private fun stampImageFileDates(
        context: Context,
        uri: Uri,
        originalDates: MediaDateHelper.OriginalDates
    ) {
        val canonicalMs = originalDates.effectiveTimestampMs() ?: return
        val path = Mp4DateWriter.resolveFilePath(context, uri) ?: return
        val file = File(path)
        if (!file.exists()) return
        Mp4DateWriter.setLastModifiedForFile(file, canonicalMs)
        try {
            android.media.MediaScannerConnection.scanFile(
                context, arrayOf(path), arrayOf("image/webp"), null
            )
        } catch (e: Exception) {
            // 無視
        }
    }

    /**
     * [FIX] 時間帯終了・充電/バッテリー条件の悪化で中断した場合に、続きを自動実行するための
     * 1回限りWorkを登録する。再実行時にもう一度時間帯/充電/バッテリー条件を判定するため、
     * 条件を満たさない場合はそこで止まり、次の定期実行に任される。
     */
    private fun scheduleContinuation(context: Context) {
        try {
            val inputData = Data.Builder()
                .putBoolean(KEY_MANUAL_RUN, isManualRun)
                .build()
            val request = OneTimeWorkRequestBuilder<AutoCompressWorker>()
                .setInputData(inputData)
                .setInitialDelay(CONTINUATION_DELAY_MINUTES, TimeUnit.MINUTES)
                .build()
            // 手動と定期では別名にして、片方の続行がもう一方の続行を上書きしないようにする
            val uniqueName = CONTINUATION_WORK_NAME + if (isManualRun) "_manual" else "_auto"
            WorkManager.getInstance(context)
                .enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request)
        } catch (e: Exception) {
            // 登録に失敗しても今回の結果は通知済み。次回の定期実行で拾われる
        }
    }

    /**
     * [FIX] 前回の異常終了時などに残った一時ファイル(cache/auto_*.mp4)を削除する。
     * 書き込み途切れたまま残るとキャッシュ領域が肥大化し続ける。
     */
    private fun cleanupStaleTempFiles(context: Context) {
        try {
            val cutoff = System.currentTimeMillis() - STALE_TEMP_AGE_MS
            val leftovers = context.cacheDir.listFiles() ?: return
            for (file in leftovers) {
                val isTempVideo = file.name.startsWith("auto_") && file.name.endsWith(".mp4")
                val isTempImage = file.name.startsWith("img_") && file.name.endsWith(".webp")
                if ((isTempVideo || isTempImage) && file.lastModified() < cutoff) {
                    file.delete()
                }
            }
        } catch (e: Exception) {
            // 無視
        }
        cleanupStalePendingMediaStoreEntries(context)
    }

    /**
     * [FIX] 圧縮中にプロセスが強制終了されると、MediaStore上に IS_PENDING=1 のままの
     * 「ギャラリーに出ない孤立ファイル」が残ることがある(容量だけ消費する)。
     * PENDING状態の行は作成したアプリ自身からしか見えないため、ここで見える古いものは
     * 自分の書きかけと判断して削除してよい。
     */
    private fun cleanupStalePendingMediaStoreEntries(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val cutoffSec = (System.currentTimeMillis() - STALE_TEMP_AGE_MS) / 1000L
            val collection =
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val where = "${MediaStore.Video.Media.IS_PENDING} = 1 AND " +
                "${MediaStore.Video.Media.DATE_ADDED} < ?"
            context.contentResolver.delete(collection, where, arrayOf(cutoffSec.toString()))
            // 画像側も同様に掃除する
            val imageCollection =
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val imageWhere = "${MediaStore.Images.Media.IS_PENDING} = 1 AND " +
                "${MediaStore.Images.Media.DATE_ADDED} < ?"
            context.contentResolver.delete(imageCollection, imageWhere, arrayOf(cutoffSec.toString()))
        } catch (e: Exception) {
            // 無視(消せなくても実害は「容量が少し残る」だけ)
        }
    }

    /**
     * [FIX] 圧縮ファイルのコピー中に強制終了されると「書きかけファイル」が残る。
     * 一時名(.__PARTIAL__付き)で書いているので、それを掃除する。
     * 進行中のコピーを消さないよう、1時間以上前のものだけを対象にする。
     */
    private fun cleanupPartialFiles(context: Context, folderUri: Uri) {
        val root = try {
            DocumentFile.fromTreeUri(context, folderUri)
        } catch (e: Exception) {
            null
        } ?: return

        try {
            val cutoff = System.currentTimeMillis() - PARTIAL_CLEANUP_AGE_MS
            val queue = ArrayDeque<Pair<DocumentFile, Int>>()
            queue.add(root to 0)
            while (queue.isNotEmpty()) {
                val (dir, depth) = queue.removeFirst()
                if (depth > MAX_SCAN_DEPTH) continue
                val children = try {
                    dir.listFiles()
                } catch (e: Exception) {
                    continue
                }
                for (child in children) {
                    if (child.isDirectory) {
                        queue.add(child to depth + 1)
                        continue
                    }
                    val name = child.name ?: continue
                    if (!name.contains(PARTIAL_MARKER)) continue
                    val modified = try {
                        child.lastModified()
                    } catch (e: Exception) {
                        0L
                    }
                    if (modified <= 0L || modified < cutoff) {
                        try {
                            child.delete()
                        } catch (e: Exception) {
                            // 無視
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // 無視
        }
    }

    /** 圧縮後のファイル名に「書きかけマーク」を挟んだ一時ファイル名を作る */
    private fun partialNameFor(newName: String): String {
        val dotIndex = newName.lastIndexOf('.')
        return if (dotIndex > 0) {
            newName.substring(0, dotIndex) + PARTIAL_MARKER + newName.substring(dotIndex)
        } else {
            newName + PARTIAL_MARKER
        }
    }

    /** SAF上でファイル名を変更する。失敗した場合はnull(呼び出し側は元動画に触らない) */
    private fun renameDocument(context: Context, uri: Uri, newName: String): DocumentFile? {
        return try {
            val renamed = DocumentsContract.renameDocument(context.contentResolver, uri, newName)
            if (renamed == null) null else DocumentFile.fromSingleUri(context, renamed)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * [FIX] 圧縮出力が「実際に再生できる動画として成立しているか」を確認する。
     * 元動画を削除する前提条件として必ず通す(取得できなければ元を消さない側に倒す)。
     * ※ METADATA_KEY_HAS_VIDEO はAPI29以降しか無いため、幅・高さ・長さで判定する。
     */
    private fun isPlayableVideo(file: File): Boolean {
        if (!file.exists() || file.length() <= 0L) return false
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val width = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val height = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            durationMs > 0L && width > 0 && height > 0
        } catch (e: Exception) {
            false
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // 無視
            }
        }
    }

    /**
     * 圧縮結果を安全に元動画と置き換える。
     *
     * 1) 圧縮ファイルが実際に存在し、サイズが0より大きいことを確認する
     * 2) 同じフォルダに「識別文字列付き」の新規ファイルとして書き込む
     * 3) 書き込んだファイルの存在・サイズを再確認する
     * 4) 3までがすべて確認できて初めて、元ファイルを削除する
     *
     * いずれかの段階で失敗した場合は、元ファイルには一切手を付けない。
     * 成功した場合は保存後のファイルサイズを返す。
     */
    private fun safelyReplaceWithCompressed(
        context: Context,
        originalDoc: DocumentFile,
        compressedFile: File,
        originalName: String,
        suffix: String,
        originalDates: MediaDateHelper.OriginalDates
    ): Pair<Long, Uri>? {
        // 1) 圧縮ファイルの存在・サイズ確認
        if (!compressedFile.exists() || compressedFile.length() <= 0L) return null

        val parent = originalDoc.parentFile ?: return null
        val newName = insertSuffixIntoName(originalName, suffix)

        // [FIX] SAF(DocumentFile.createFile)経由で新規作成すると、そのファイルは
        // MediaStore上で「このアプリが作った」扱いにならず、後からContentResolver.update()で
        // 撮影日時などを書き戻そうとしても更新が拒否される(scoped storageの制限)ことが分かった。
        // そこで、まずMediaStoreへの直接insertを試す。この方法で作成すれば、
        // insert時に指定したDATE_TAKEN等の値がそのまま採用されるため、後から書き換える必要がない。
        // (API 29未満、または対象フォルダがMediaStoreの管理対象外の場所である場合は失敗するので、
        //  その場合は従来通りSAF経由の作成にフォールバックする)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val viaMediaStore = tryInsertViaMediaStore(context, originalDoc, compressedFile, newName, originalDates)
            if (viaMediaStore != null) {
                // [FIX] 書き込んだ実サイズが圧縮ファイルと一致しない(途中で書き切れていない等)
                // 場合は成功扱いにせず、元動画は残す。MediaStore側の不完全なファイルだけ破棄する。
                // (サイズが取得できない場合は「不明」として既存動作を維持する)
                val (insertedSize, insertedUri) = viaMediaStore
                val sizeLooksTruncated =
                    insertedSize > 0L && insertedSize != compressedFile.length()
                if (!sizeLooksTruncated) {
                    try {
                        originalDoc.delete()
                    } catch (e: Exception) {
                        // 無視
                    }
                    return viaMediaStore
                }
                try {
                    context.contentResolver.delete(insertedUri, null, null)
                } catch (e: Exception) {
                    // 無視
                }
            }
        }

        // 2) 識別文字列付きの新規ファイルとして書き込む(フォールバック)
        // [FIX] いきなり本番の名前で書くと、コピー中にプロセスが強制終了された場合に
        // 「圧縮済みの名前の壊れたファイル」が残り、以降サフィックス判定でスキップされ続ける。
        // まず書きかけと分かる名前(.__PARTIAL__付き)で書き、検証を通ってから本来の名前に改名する。
        val partialDoc = try {
            parent.createFile("video/mp4", partialNameFor(newName))
        } catch (e: Exception) {
            null
        } ?: return null

        val writeSucceeded = try {
            context.contentResolver.openOutputStream(partialDoc.uri)?.use { out ->
                compressedFile.inputStream().use { input -> input.copyTo(out) }
            } != null
        } catch (e: Exception) {
            false
        }

        if (!writeSucceeded) {
            try { partialDoc.delete() } catch (e: Exception) { /* 無視 */ }
            return null
        }

        // 3) 書き込んだファイルの存在・サイズを再確認する
        val savedLength = partialDoc.length()
        // [FIX] 途中で書き切れていないか、実サイズが圧縮ファイルと一致するまで確認する。
        // 一致しなければ元動画を残したまま(新規ファイルだけ破棄して)安全側に倒す。
        // (サイズを返さないプロバイダは0/-1のままになるため、その場合は存在確認に委ねる)
        if (!partialDoc.exists() || savedLength <= 0L ||
            (compressedFile.length() > 0L && savedLength != compressedFile.length())
        ) {
            try { partialDoc.delete() } catch (e: Exception) { /* 無視 */ }
            return null
        }

        // 3.5) 検証まで通ったので本来の名前に改名する。改名できない場合は中途半端な成果物を
        //      残さないよう書きかけファイルごと破棄する(元動画には一切手を付けない)。
        val newDoc = renameDocument(context, partialDoc.uri, newName)
        if (newDoc == null) {
            try { partialDoc.delete() } catch (e: Exception) { /* 無視 */ }
            return null
        }

        // 4) ここまで確認できて初めて元ファイルを削除する。
        //    削除自体に失敗しても、圧縮ファイルの保存はすでに成功しているため
        //    処理としては成功扱いにする(元ファイルが残るだけ)。
        try {
            originalDoc.delete()
        } catch (e: Exception) {
            // 無視
        }

        return savedLength to newDoc.uri
    }

    /**
     * MediaStoreへ直接insertする形で圧縮後の動画を保存する。
     * insert時にDATE_TAKEN等を指定できるため、後からの書き戻しが不要になる。
     * 何らかの理由で失敗した場合はnullを返し、呼び出し側でSAF経由の方法にフォールバックする。
     */
    private fun tryInsertViaMediaStore(
        context: Context,
        originalDoc: DocumentFile,
        compressedFile: File,
        newName: String,
        originalDates: MediaDateHelper.OriginalDates
    ): Pair<Long, Uri>? {
        val relativePath = deriveRelativePath(originalDoc.uri) ?: return null
        val resolver = context.contentResolver

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, newName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.IS_PENDING, 1)
            MediaDateHelper.applyToContentValues(this, originalDates)
        }

        val insertedUri = try {
            resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            null
        } ?: return null

        val writeSucceeded = try {
            resolver.openOutputStream(insertedUri)?.use { out ->
                compressedFile.inputStream().use { input -> input.copyTo(out) }
            } != null
        } catch (e: Exception) {
            false
        }

        if (!writeSucceeded) {
            try {
                resolver.delete(insertedUri, null, null)
            } catch (e: Exception) {
                // 無視
            }
            return null
        }

        try {
            val doneValues = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
            resolver.update(insertedUri, doneValues, null, null)
        } catch (e: Exception) {
            // 無視(IS_PENDING解除に失敗しても、ファイル自体は保存されている)
        }

        // [FIX] 中身の書き込みが終わったので、実ファイルのmtimeを元の日時に寄せて再スキャンする。
        // 書き込み直後のmtimeは「今」のままだが、ギャラリーアプリによっては
        // 追加日時(=DATE_MODIFIED)を見にいくため、ここで一致させる。
        MediaDateHelper.stampMediaStoreFile(context, insertedUri, originalDates)

        val savedLength = try {
            resolver.openFileDescriptor(insertedUri, "r")?.use { it.statSize } ?: compressedFile.length()
        } catch (e: Exception) {
            compressedFile.length()
        }

        return savedLength to insertedUri
    }

    /**
     * SAFのドキュメントURIから、MediaStoreのRELATIVE_PATH(例: "DCIM/Camera/")を組み立てる。
     * 内部ストレージ(primary)以外の場合や、解析できない場合はnullを返す。
     */
    private fun deriveRelativePath(documentUri: Uri): String? {
        return try {
            val docId = DocumentsContract.getDocumentId(documentUri)
            val parts = docId.split(":", limit = 2)
            if (parts.size != 2 || parts[0] != "primary") return null
            val fullPath = parts[1] // 例: "DCIM/Camera"
            val lastSlash = fullPath.lastIndexOf('/')
            val dirPath = if (lastSlash >= 0) fullPath.substring(0, lastSlash) else ""
            if (dirPath.isEmpty()) null else "$dirPath/"
        } catch (e: Exception) {
            null
        }
    }

    private fun insertSuffixIntoName(originalName: String, suffix: String): String {
        val dotIndex = originalName.lastIndexOf('.')
        val base = if (dotIndex > 0) {
            originalName.substring(0, dotIndex)
        } else {
            originalName
        }
        // [FIX] Transformerの出力は常にMP4(H.264/AAC)なので、拡張子も.mp4に統一する。
        // .avi / .mkv などの元の拡張子を残したままMP4データを写し込むと、
        // 拡張子を信用するアプリで「再生できないファイル」になるため。
        return "$base$suffix.mp4"
    }

    /** MediaMetadataRetrieverで動画本来の幅・高さを取得する（取得できない場合はnull）。 */
    private fun getVideoDimensions(context: Context, uri: Uri): Pair<Int, Int>? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val width = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull()
            val height = retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull()
            if (width != null && height != null && width > 0 && height > 0) {
                // [FIX] 縦持ち動画は METADATA_KEY_VIDEO_ROTATION が 90/270 で、
                // 表示上の幅と高さが入れ替わる。入れ替えないと縦横判定が逆になり、
                // 縦長動画に横長の解像度が割り当てられて黒帯入りになる。
                val rotation = retriever
                    .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
                if (rotation == 90 || rotation == 270) {
                    height to width
                } else {
                    width to height
                }
            } else {
                null
            }
        } catch (e: Exception) {
            null
        } finally {
            try { retriever.release() } catch (e: Exception) { /* 無視 */ }
        }
    }

    /** 元動画のビットレート(bps)。「おまかせ」の計算に使う。取得できなければ0 */
    private fun readVideoBitrate(context: Context, uri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever
                .extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)
                ?.toIntOrNull() ?: 0
        } catch (e: Exception) {
            0
        } finally {
            try {
                retriever.release()
            } catch (e: Exception) {
                // 無視
            }
        }
    }

    /** 解像度設定の基準サイズ(横長基準)。"original"の場合はnull(解像度を変更しない)。 */
    private fun resolutionBaseFor(resolutionSetting: String): Pair<Int, Int>? {
        return when (resolutionSetting) {
            "1080p" -> 1920 to 1080
            "720p" -> 1280 to 720
            "480p" -> 854 to 480
            else -> null // "original"
        }
    }

    /**
     * 解像度設定と、動画本来の幅・高さ(向き判定用)から、実際にTransformerへ渡す目標解像度を求める。
     * 縦長動画の場合は基準サイズの縦横を入れ替える(ピラーボックス化防止)。
     */
    private fun computeTargetResolution(
        resolutionSetting: String,
        sourceWidth: Int,
        sourceHeight: Int
    ): Pair<Int, Int>? {
        val base = resolutionBaseFor(resolutionSetting) ?: return null
        val isSourcePortrait = sourceHeight > sourceWidth
        return if (isSourcePortrait) base.second to base.first else base
    }

    private fun bitrateBpsFor(qualitySetting: String): Int = when (qualitySetting) {
        "high" -> 8_000_000
        "6mbps" -> 6_000_000
        "low" -> 1_500_000
        // 「元のまま」「おまかせ」はビットレートを指定しない
        QUALITY_ORIGINAL, QUALITY_AUTO -> 0
        else -> 4_000_000 // "medium"(既定)
    }

    /** 設定値を実際の出力MIMEへ変換する(HEVC非対応端末ではH.264に落とす) */
    private fun mimeForCodec(codec: String): String = if (
        codec == "hevc" && VideoCompressionEngine.isVideoEncoderSupported(MimeTypes.VIDEO_H265)
    ) {
        MimeTypes.VIDEO_H265
    } else {
        MimeTypes.VIDEO_H264
    }

    /**
     * 実行中に「実行条件」が壊れたかを判定する(1本ごとに呼ぶ)。
     * WorkManager の Constraints は起動時にしか評価されないため、途中で充電を抜かれたり
     * バッテリーが減少したりしても止まらない。ここでは毎本の前に確認して、
     * 条件を満たさなくなったら中断し、続きは自動再開に任せる。
     */
    private fun shouldStopForResource(context: Context): Boolean {
        return try {
            if (SettingsStore.isAutoCompressRequireCharging(context) && !isCharging(context)) {
                return true
            }
            val minBatteryPercent = SettingsStore.getAutoCompressMinBatteryPercent(context)
            if (minBatteryPercent > 0) {
                val currentPercent = currentBatteryPercent(context)
                // 残量を取得できない場合は安全側に倒して止める(取得できない=判断できない)
                if (currentPercent < 0 || currentPercent < minBatteryPercent) return true
            }
            false
        } catch (e: Exception) {
            // 判定に失敗した場合は止めない(連続停止を避ける)
            false
        }
    }

    /** 現在のバッテリー残量(%)。取得できない場合は -1 */
    private fun currentBatteryPercent(context: Context): Int {
        return try {
            val batteryStatus = context.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            val level = batteryStatus?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = batteryStatus?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            if (level < 0 || scale <= 0) -1 else level * 100 / scale
        } catch (e: Exception) {
            -1
        }
    }

    private fun resolutionLabelFor(resolutionSetting: String): String = when (resolutionSetting) {
        "1080p" -> "1080p"
        "720p" -> "720p"
        "480p" -> "480p"
        else -> "元のまま"
    }

    private fun qualityLabelFor(qualitySetting: String): String = when (qualitySetting) {
        "high" -> "高画質"
        "6mbps" -> "6Mbps"
        "low" -> "低画質"
        QUALITY_ORIGINAL -> "元のまま"
        QUALITY_AUTO -> "おまかせ"
        else -> "中画質"
    }

    /**
     * 現在（または次に来る）実行時間帯を識別する「開始日キー」(yyyy-MM-dd)。
     * 日をまたぐ時間帯（例: 23:00〜翌6:00）の深夜側は、前日に始まった時間帯として扱う。
     * 「中断」された時間帯の記録と突き合わせて、その時間帯の自動実行を止めるために使う。
     */
    private fun currentWindowDateKey(context: Context): String {
        val startMinutes = SettingsStore.getAutoCompressStartMinutes(context)
        val endMinutes = SettingsStore.getAutoCompressEndMinutes(context)
        val calendar = Calendar.getInstance()
        val nowMinutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        val crossesMidnight = startMinutes > endMinutes
        val within = if (crossesMidnight) {
            nowMinutes >= startMinutes || nowMinutes <= endMinutes
        } else {
            nowMinutes in startMinutes..endMinutes
        }
        val startDate = Calendar.getInstance()
        when {
            // 日をまたぐ時間帯の深夜側（0:00〜終了時刻）は前日開始の時間帯
            within && crossesMidnight && nowMinutes < startMinutes ->
                startDate.add(Calendar.DAY_OF_YEAR, -1)
            // 時間帯の外で、今日の開始時刻を過ぎている場合は次の時間帯は明日開始
            !within && nowMinutes >= startMinutes ->
                startDate.add(Calendar.DAY_OF_YEAR, 1)
        }
        return String.format(
            Locale.US, "%04d-%02d-%02d",
            startDate.get(Calendar.YEAR),
            startDate.get(Calendar.MONTH) + 1,
            startDate.get(Calendar.DAY_OF_MONTH)
        )
    }

    private fun isWithinTimeWindow(context: Context): Boolean {
        val startMinutes = SettingsStore.getAutoCompressStartMinutes(context)
        val endMinutes = SettingsStore.getAutoCompressEndMinutes(context)
        val calendar = Calendar.getInstance()
        val nowMinutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        return if (startMinutes <= endMinutes) {
            nowMinutes in startMinutes..endMinutes
        } else {
            // 日をまたぐ時間帯 (例: 23:00〜翌6:00)
            nowMinutes >= startMinutes || nowMinutes <= endMinutes
        }
    }

    /** 端末が現在実際に充電中かどうかを、Constraintsとは別にその場で確認する。 */
    private fun isCharging(context: Context): Boolean {
        return try {
            val batteryStatus = context.registerReceiver(
                null,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            val status = batteryStatus?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        } catch (e: Exception) {
            // [FIX] 確認できなかった場合は「充電中」とみなして進める(Fail-open)と、
            // ユーザーが「充電中のみ実行」を選んだ意図に反してバッテリーを消費し続ける。
            // 判定できない以上は止まる(Fail-closed)ほうが安全。
            false
        }
    }

    private fun isOnUnmeteredWifi(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun createForegroundInfo(contentText: String): ForegroundInfo {
        val notification = NotificationHelper.buildProgressNotification(applicationContext, contentText)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(
                NotificationHelper.PROGRESS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            ForegroundInfo(NotificationHelper.PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    private fun notifyResult(
        context: Context,
        successCount: Int,
        failCount: Int,
        totalOriginal: Long,
        totalCompressed: Long,
        skipCount: Int,
        lastSkipReason: String?,
        alreadyProcessedCount: Int,
        stoppedEarly: Boolean,
        userStopped: Boolean = false,
        imageSuccessCount: Int,
        imageSkipCount: Int,
        imageTotalOriginal: Long,
        imageTotalCompressed: Long
    ) {
        // スキップ/中断が起きたときは、成功・失敗が0件でも必ず通知する
        // (「元を残した」理由をユーザーが確認できないため)
        if (successCount == 0 && failCount == 0 && skipCount == 0 && !stoppedEarly &&
            !userStopped && imageSuccessCount == 0 && imageSkipCount == 0
        ) return

        val savedBytes = (totalOriginal - totalCompressed).coerceAtLeast(0)
        val title = if (userStopped) "🌙 自動圧縮を中断しました" else "🌙 自動圧縮完了"
        val message = buildString {
            append("${successCount}本の動画を処理しました。\n")
            if (successCount > 0) {
                append("${formatSize(totalOriginal)} → ${formatSize(totalCompressed)}\n")
                append("${formatSize(savedBytes)}節約\n")
            }
            if (imageSuccessCount > 0) {
                val imageSaved = (imageTotalOriginal - imageTotalCompressed).coerceAtLeast(0)
                append("画像：${imageSuccessCount}枚（${formatSize(imageTotalOriginal)} → ${formatSize(imageTotalCompressed)}、${formatSize(imageSaved)}節約）\n")
            }
            if (skipCount > 0) {
                append("スキップ：${skipCount}本")
                if (lastSkipReason != null) append("（${lastSkipReason}）")
                append("\n")
            }
            if (imageSkipCount > 0) {
                append("画像スキップ：${imageSkipCount}枚\n")
            }
            if (alreadyProcessedCount > 0) append("処理済み：${alreadyProcessedCount}本\n")
            if (userStopped) append("中断されました。今日はもう自動で動きません\n")
            else if (stoppedEarly) append("時間帯やバッテリー条件のため中断。自動で続きを実行します\n")
            append("失敗：${failCount}本")
        }
        NotificationHelper.showResultNotification(context, title, message)
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / 1024.0 / 1024.0
        return if (mb >= 1024.0) {
            String.format(Locale.getDefault(), "%.2f GB", mb / 1024.0)
        } else {
            String.format(Locale.getDefault(), "%.2f MB", mb)
        }
    }

    companion object {
        const val KEY_MANUAL_RUN = "manual_run"

        /**
         * [FIX] 書き込み中・編集中の可能性が高い動画を対象にしない。
         * 最終更新からこの時間以内のファイルはスキップする。
         */
        private const val MIN_AGE_MS = 30L * 60L * 1000L // 30分

        /** 画質の選択肢: 元のビットレート維持 / 端末・解像度に応じた推奨値(Media3推奨表) */
        private const val QUALITY_ORIGINAL = "original"
        private const val QUALITY_AUTO = "auto"

        /** 中断した場合に続きを再開するまでの待ち時間 */
        private const val CONTINUATION_DELAY_MINUTES = 15L
        private const val CONTINUATION_WORK_NAME = "auto_compress_continuation_work"

        /** 一時ファイルの掃除対象とする経過時間 */
        private const val STALE_TEMP_AGE_MS = 6L * 60L * 60L * 1000L // 6時間

        /** 圧縮ファイルのコピー中に強制終了した場合の「書きかけ」マーク */
        private const val PARTIAL_MARKER = ".__PARTIAL__"

        /** 書きかけファイルを掃除するまでの経過時間 */
        private const val PARTIAL_CLEANUP_AGE_MS = 60L * 60L * 1000L // 1時間

        /** 書きかけファイルの探索深さ(スキャナと同じ上限) */
        private const val MAX_SCAN_DEPTH = 6

        /** プロセス内で同時に走るWorkerを1本に絞るためのロック */
        private val isRunning = AtomicBoolean(false)
    }
}
