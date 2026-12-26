package com.example.videocompressor

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.Calendar
import java.util.concurrent.TimeUnit

/**
 * AutoCompressWorkerの定期実行(夜間+充電中)と、
 * 設定画面からの手動一括実行のスケジューリングをまとめて管理する。
 */
object AutoCompressScheduler {

    private const val PERIODIC_WORK_NAME = "auto_compress_periodic_work"
    private const val MANUAL_WORK_NAME = "auto_compress_manual_work"

    // WorkManagerの定期実行はOSのバックグラウンド制限を考慮し、充電中に
    // 定期的(30分間隔)にチェックさせ、時間帯判定自体はWorker内部で行う。
    private const val PERIODIC_INTERVAL_MINUTES = 30L

    /**
     * 現在の設定に基づいて定期実行を(再)登録する。
     * 自動軽量化が無効、またはフォルダ未選択の場合は登録を解除する。
     * アプリ起動時・設定保存時に毎回呼んでよい(軽量な操作)。
     */
    fun reschedule(context: Context) {
        val workManager = WorkManager.getInstance(context)

        if (!SettingsStore.isAutoCompressEnabled(context) ||
            SettingsStore.getAutoCompressFolderUris(context).isEmpty()
        ) {
            workManager.cancelUniqueWork(PERIODIC_WORK_NAME)
            // 無効化した事実は記録しておく(再度有効にしたとき、指紋が変化した扱いになって再登録される)
            SettingsStore.setAutoCompressConfigFingerprint(context, "")
            return
        }

        val wifiOnly = SettingsStore.isAutoCompressWifiOnly(context)
        val requireCharging = SettingsStore.isAutoCompressRequireCharging(context)

        // [FIX] 設定が何も変わっていなければ、WorkManagerへの再登録自体をスキップする。
        // 従来は毎回UPDATEで登録し直していたため、アプリの起動のたびに
        // 実行中/待機中のワークが破棄・再作成され、実行がキャンセルされ得た。
        // (initialDelay(残り分)は時刻で変動するため指紋には含めない)
        val fingerprint = buildString {
            append("wifiOnly=").append(wifiOnly)
            append("|charging=").append(requireCharging)
            append("|start=").append(SettingsStore.getAutoCompressStartMinutes(context))
            append("|end=").append(SettingsStore.getAutoCompressEndMinutes(context))
            append("|folder=").append(
                SettingsStore.getAutoCompressFolderUris(context).joinToString(",")
            )
            append("|quality=").append(SettingsStore.getAutoCompressQuality(context))
            append("|resolution=").append(SettingsStore.getAutoCompressResolution(context))
            append("|minSize=").append(SettingsStore.getAutoCompressMinSizeMb(context))
            append("|suffix=").append(SettingsStore.getCompressedSuffix(context))
            append("|codec=").append(SettingsStore.getAutoCompressCodec(context))
            append("|audioKbps=").append(SettingsStore.getAutoCompressAudioBitrateKbps(context))
            append("|removeAudio=").append(SettingsStore.isAutoCompressRemoveAudio(context))
            append("|exclude=").append(
                SettingsStore.getAutoCompressExcludeKeywords(context).joinToString(",")
            )
            append("|maxPerRun=").append(SettingsStore.getAutoCompressMaxPerRun(context))
            append("|minBattery=").append(
                SettingsStore.getAutoCompressMinBatteryPercent(context)
            )
            append("|folderProfiles=").append(
                SettingsStore.getFolderProfilesJson(context).hashCode()
            )
            append("|images=").append(SettingsStore.isAutoCompressImagesEnabled(context))
            append("|imageMaxEdge=").append(SettingsStore.getAutoCompressImageMaxEdge(context))
        }
        val storedFingerprint = SettingsStore.getAutoCompressConfigFingerprint(context)
        if (storedFingerprint == fingerprint) return

        val constraints = Constraints.Builder()
            .setRequiresCharging(requireCharging)
            .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.NOT_REQUIRED)
            .build()

        // [FIX] setInitialDelayを指定しないと、この periodic work の「最初の1回」は
        // (充電中などConstraintsさえ満たしていれば)登録した直後にほぼ即座に実行されてしまう。
        // 中身(AutoCompressWorker.doWork)側では時間帯を再チェックして実際の圧縮は防いでいるが、
        // 設定した夜間の時間帯とは無関係なタイミングでWorkerがそもそも起動すること自体を避けるため、
        // 次に条件時間帯が始まるまでの分数を計算し、そこまでは起動させないようにする。
        val initialDelayMinutes = minutesUntilNextWindowStart(context)

        val request = PeriodicWorkRequestBuilder<AutoCompressWorker>(
            PERIODIC_INTERVAL_MINUTES, TimeUnit.MINUTES
        )
            .setConstraints(constraints)
            .setInitialDelay(initialDelayMinutes, TimeUnit.MINUTES)
            .build()

        workManager.enqueueUniquePeriodicWork(
            PERIODIC_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request
        )
        // 登録に成功したので、この設定内容を次回から「変化なし」と判定できるよう保存する
        SettingsStore.setAutoCompressConfigFingerprint(context, fingerprint)
    }

    /**
     * 設定画面の「今すぐ一括実行」から呼ばれる。
     * 時間帯・Wi-Fi・充電中といった自動実行の条件を無視して、いつでも1回だけ実行する。
     * 呼び出し側で、対象フォルダが選択済みであることを事前に確認しておくこと。
     *
     * [FIX] 既に手動実行が入っている/走っている場合は重複して積まない(KEEP)。
     * 定期実行と同時に走ってしまうケースは、Worker側のプロセス内ロックで吸収する。
     */
    fun runNow(context: Context) {
        val inputData = Data.Builder()
            .putBoolean(AutoCompressWorker.KEY_MANUAL_RUN, true)
            .build()
        val request = OneTimeWorkRequestBuilder<AutoCompressWorker>()
            .setInputData(inputData)
            .build()
        WorkManager.getInstance(context)
            .enqueueUniqueWork(MANUAL_WORK_NAME, ExistingWorkPolicy.KEEP, request)
    }

    /**
     * 現在時刻から見て、設定されている自動軽量化の時間帯(開始時刻)が始まるまでの分数を返す。
     * 既に時間帯の内側にいる場合は0(＝すぐにチェックを開始してよい)を返す。
     */
    private fun minutesUntilNextWindowStart(context: Context): Long {
        val startMinutes = SettingsStore.getAutoCompressStartMinutes(context)
        val endMinutes = SettingsStore.getAutoCompressEndMinutes(context)
        val calendar = Calendar.getInstance()
        val nowMinutes = calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)

        val isWithinWindow = if (startMinutes <= endMinutes) {
            nowMinutes in startMinutes..endMinutes
        } else {
            // 日をまたぐ時間帯 (例: 23:00〜翌6:00)
            nowMinutes >= startMinutes || nowMinutes <= endMinutes
        }
        if (isWithinWindow) return 0L

        // 時間帯の外にいる場合、次に開始時刻を迎えるまでの分数を計算する
        return if (nowMinutes < startMinutes) {
            (startMinutes - nowMinutes).toLong()
        } else {
            (24 * 60 - nowMinutes + startMinutes).toLong()
        }
    }
}
