package com.example.videocompressor

import android.content.Context
import org.json.JSONObject

/**
 * アプリ全体の設定値をSharedPreferencesで永続化するシンプルなストア。
 *
 * - compressedSuffix: 圧縮済みファイルに付与する識別文字列（例: "__COMP__"）。
 *   将来、指定フォルダを自動スキャンして圧縮対象/圧縮済みを判定する機能でも
 *   この値を「圧縮済みかどうかの目印」として使う想定。
 * - deleteOriginalAfterSave: 圧縮動画の保存に成功した直後、元動画を自動的に削除するか。
 * - autoCompressStart/EndMinutes: 将来の自動実行（夜間+充電中など）で使う実行時間帯。
 *   今回のバージョンでは値の保存のみ行い、実際のバックグラウンド実行はまだ行わない。
 */
object SettingsStore {

    private const val PREFS_NAME = "video_compressor_settings"

    private const val KEY_COMPRESSED_SUFFIX = "compressed_suffix"
    private const val KEY_DELETE_ORIGINAL = "delete_original_after_save"
    private const val KEY_AUTO_START_MINUTES = "auto_compress_start_minutes"
    private const val KEY_AUTO_END_MINUTES = "auto_compress_end_minutes"

    private const val KEY_AUTO_COMPRESS_ENABLED = "auto_compress_enabled"
    private const val KEY_AUTO_COMPRESS_FOLDER_URI = "auto_compress_folder_uri" // 旧: 単一フォルダ
    private const val KEY_AUTO_COMPRESS_FOLDER_URIS = "auto_compress_folder_uris" // 新: 複数フォルダ
    private const val KEY_AUTO_COMPRESS_WIFI_ONLY = "auto_compress_wifi_only"
    private const val KEY_AUTO_COMPRESS_MIN_SIZE_MB = "auto_compress_min_size_mb"
    private const val KEY_AUTO_COMPRESS_REQUIRE_CHARGING = "auto_compress_require_charging"
    private const val KEY_AUTO_COMPRESS_QUALITY = "auto_compress_quality"
    private const val KEY_AUTO_COMPRESS_RESOLUTION = "auto_compress_resolution"

    private const val KEY_AUTO_PROCESSED_KEYS = "auto_compress_processed_keys"
    private const val KEY_AUTO_SKIPPED_KEYS = "auto_compress_skipped_keys"
    private const val KEY_AUTO_CONFIG_FINGERPRINT = "auto_compress_config_fingerprint"
    private const val MAX_PROCESSED_KEYS = 5000

    private const val KEY_AUTO_COMPRESS_CODEC = "auto_compress_codec"
    private const val KEY_AUTO_COMPRESS_AUDIO_BITRATE = "auto_compress_audio_bitrate_kbps"
    private const val KEY_AUTO_COMPRESS_REMOVE_AUDIO = "auto_compress_remove_audio"

    private const val KEY_AUTO_EXCLUDE_KEYWORDS = "auto_compress_exclude_keywords"
    private const val KEY_AUTO_MAX_PER_RUN = "auto_compress_max_per_run"
    private const val KEY_AUTO_MIN_BATTERY = "auto_compress_min_battery_percent"
    private const val KEY_AUTO_FOLDER_PROFILES = "auto_compress_folder_profiles"

    /**
     * 1回の自動実行で処理する本数の既定値。
     * 0 = 上限なし（時間帯・充電・バッテリーの条件が満たされている限り処理し続ける）。
     * 「何本までで止めるか」より「何の条件が崩れたら止めるか」の方が
     * 意味のある安全装置のため、既定は上限なしにしている。
     */
    const val DEFAULT_MAX_PER_RUN = 0
    const val MAX_PER_RUN_LIMIT = 200

    const val DEFAULT_SUFFIX = "__COMP__"
    // デフォルトは 23:00 〜 翌6:00（夜間+充電中の利用を想定）
    const val DEFAULT_START_MINUTES = 23 * 60
    const val DEFAULT_END_MINUTES = 6 * 60

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getCompressedSuffix(context: Context): String {
        val value = prefs(context).getString(KEY_COMPRESSED_SUFFIX, DEFAULT_SUFFIX)
        return if (value.isNullOrBlank()) DEFAULT_SUFFIX else value
    }

    fun setCompressedSuffix(context: Context, suffix: String) {
        val safeSuffix = suffix.trim().ifEmpty { DEFAULT_SUFFIX }
        prefs(context).edit().putString(KEY_COMPRESSED_SUFFIX, safeSuffix).apply()
    }

    fun isDeleteOriginalEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DELETE_ORIGINAL, true)

    fun setDeleteOriginalEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DELETE_ORIGINAL, enabled).apply()
    }

    /** 0〜1439 (分/日)。開始・終了とも「時刻」であり、終了 < 開始なら日をまたぐ時間帯を意味する。 */
    fun getAutoCompressStartMinutes(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_START_MINUTES, DEFAULT_START_MINUTES)

    fun getAutoCompressEndMinutes(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_END_MINUTES, DEFAULT_END_MINUTES)

    fun setAutoCompressWindow(context: Context, startMinutes: Int, endMinutes: Int) {
        prefs(context).edit()
            .putInt(KEY_AUTO_START_MINUTES, startMinutes.coerceIn(0, 1439))
            .putInt(KEY_AUTO_END_MINUTES, endMinutes.coerceIn(0, 1439))
            .apply()
    }

    // ---- 自動軽量化（フォルダ監視での夜間+充電中バックグラウンド圧縮） ----

    /** 自動軽量化機能そのものが有効かどうか。 */
    fun isAutoCompressEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_COMPRESS_ENABLED, false)

    fun setAutoCompressEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_COMPRESS_ENABLED, enabled).apply()
    }

    /**
     * 監視対象フォルダ(SAFツリーURI文字列)の一覧。
     * [FIX] 従来は1フォルダしか選べなかったため、複数フォルダを監視できるようにした。
     * 旧バージョンの単一設定(auto_compress_folder_uri)が残っている場合はそれを引き継ぐ。
     */
    fun getAutoCompressFolderUris(context: Context): List<String> {
        val stored = prefs(context).getStringSet(KEY_AUTO_COMPRESS_FOLDER_URIS, null)
        if (stored != null) {
            return stored.filter { it.isNotBlank() }.sorted()
        }
        val legacy = prefs(context).getString(KEY_AUTO_COMPRESS_FOLDER_URI, null)
        return if (legacy.isNullOrBlank()) emptyList() else listOf(legacy)
    }

    fun setAutoCompressFolderUris(context: Context, uris: Collection<String>) {
        val normalized = uris.filter { it.isNotBlank() }.toSet()
        prefs(context).edit()
            .putStringSet(KEY_AUTO_COMPRESS_FOLDER_URIS, normalized)
            .remove(KEY_AUTO_COMPRESS_FOLDER_URI) // 旧キーは移行済みなので掃除する
            .apply()
    }

    /** フォルダを1つ追加する(既にあれば何もしない) */
    fun addAutoCompressFolderUri(context: Context, uriString: String) {
        if (uriString.isBlank()) return
        setAutoCompressFolderUris(context, getAutoCompressFolderUris(context) + uriString)
    }

    /** フォルダを1つ削除する(個別設定も合わせて破棄する) */
    fun removeAutoCompressFolderUri(context: Context, uriString: String) {
        setAutoCompressFolderUris(context, getAutoCompressFolderUris(context) - uriString)
        setFolderProfile(context, uriString, null)
    }

    // ---- 処理済み台帳 / 設定指紋 ----

    /**
     * 「これまでに自動圧縮を完了した動画」の台帳。
     * [FIX] 従来は「ファイル名にサフィックスが含まれるか」だけで圧縮済み判定していたため、
     * サフィックス設定を変更した瞬間に全ファイルが未圧縮扱いになり、
     * 圧縮済みファイル(すでに元を削除済み)を再び圧縮して劣化させる危険があった。
     * キーは文書URIなので、リネームされても正しく識別できる。
     */
    fun isAutoCompressProcessed(context: Context, key: String): Boolean =
        prefs(context).getStringSet(KEY_AUTO_PROCESSED_KEYS, emptySet())?.contains(key) == true

    fun markAutoCompressProcessed(context: Context, key: String) {
        val current = prefs(context).getStringSet(KEY_AUTO_PROCESSED_KEYS, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        if (!current.add(key)) return
        // 無限成長防止(古い項目は順次落とす)
        val trimmed = if (current.size > MAX_PROCESSED_KEYS) {
            current.toList().takeLast(MAX_PROCESSED_KEYS).toSet()
        } else {
            current
        }
        prefs(context).edit().putStringSet(KEY_AUTO_PROCESSED_KEYS, trimmed).apply()
    }

    fun clearAutoCompressProcessed(context: Context) {
        prefs(context).edit().remove(KEY_AUTO_PROCESSED_KEYS).apply()
    }

    /**
     * 「一度スキップした」ファイルの台帳。
     * 圧縮しても小さくならなかった(または出力を検証できなかった)ファイルを
     * 毎晩くり返し再圧縮してしまう無駄を防ぐため、スキップした時点でここへ記録し、
     * 以後は処理済み台帳と同様に対象から外す。失敗(エラー)したファイルは記録しない
     * (一時的な問題の可能性があるため、次回に再試行する)。
     */
    fun isAutoCompressSkipped(context: Context, key: String): Boolean =
        prefs(context).getStringSet(KEY_AUTO_SKIPPED_KEYS, emptySet())?.contains(key) == true

    fun markAutoCompressSkipped(context: Context, key: String) {
        val current = prefs(context).getStringSet(KEY_AUTO_SKIPPED_KEYS, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        if (!current.add(key)) return
        val trimmed = if (current.size > MAX_PROCESSED_KEYS) {
            current.toList().takeLast(MAX_PROCESSED_KEYS).toSet()
        } else {
            current
        }
        prefs(context).edit().putStringSet(KEY_AUTO_SKIPPED_KEYS, trimmed).apply()
    }

    // ---- 自動軽量化の中断（実行中通知の「中断」ボタン） ----

    private const val KEY_AUTO_STOP_REQUESTED = "auto_compress_stop_requested"
    private const val KEY_AUTO_SUPPRESSED_WINDOW = "auto_compress_suppressed_window"

    /** 実行中通知の「中断」ボタンが押されたか。Workerがメディアの区切りで確認する */
    fun isAutoStopRequested(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_STOP_REQUESTED, false)

    fun setAutoStopRequested(context: Context) {
        prefs(context).edit().putBoolean(KEY_AUTO_STOP_REQUESTED, true).apply()
    }

    fun clearAutoStopRequested(context: Context) {
        prefs(context).edit().putBoolean(KEY_AUTO_STOP_REQUESTED, false).apply()
    }

    /**
     * 中断された実行時間帯（開始日キー）の記録。この時間帯の間は自動実行しない。
     * 「今すぐ一括実行」（手動）はこの記録に関係なく実行できる。
     */
    fun getAutoSuppressedWindowDate(context: Context): String? =
        prefs(context).getString(KEY_AUTO_SUPPRESSED_WINDOW, null)

    fun setAutoSuppressedWindowDate(context: Context, dateKey: String) {
        prefs(context).edit().putString(KEY_AUTO_SUPPRESSED_WINDOW, dateKey).apply()
    }

    // ---- 画像の自動圧縮 ----

    private const val KEY_AUTO_COMPRESS_IMAGES_ENABLED = "auto_compress_images_enabled"
    private const val KEY_AUTO_COMPRESS_IMAGE_MAX_EDGE = "auto_compress_image_max_edge"

    /** 画像も自動圧縮(WebP化)の対象にするか。既定は有効 */
    fun isAutoCompressImagesEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_COMPRESS_IMAGES_ENABLED, true)

    fun setAutoCompressImagesEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_COMPRESS_IMAGES_ENABLED, enabled).apply()
    }

    /** 画像の長辺上限(px)。0は「元のまま」(リサイズしない)。既定は3072 */
    fun getAutoCompressImageMaxEdge(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_COMPRESS_IMAGE_MAX_EDGE, 3072)

    fun setAutoCompressImageMaxEdge(context: Context, maxEdgePx: Int) {
        val safe = when (maxEdgePx) {
            0, 2560, 3072, 3840 -> maxEdgePx
            else -> 3072
        }
        prefs(context).edit().putInt(KEY_AUTO_COMPRESS_IMAGE_MAX_EDGE, safe).apply()
    }

    /** 定期実行の制約/時間帯などの設定指紋。変化したときだけWorkManagerへ再登録する */
    fun getAutoCompressConfigFingerprint(context: Context): String? =
        prefs(context).getString(KEY_AUTO_CONFIG_FINGERPRINT, null)

    fun setAutoCompressConfigFingerprint(context: Context, fingerprint: String) {
        prefs(context).edit().putString(KEY_AUTO_CONFIG_FINGERPRINT, fingerprint).apply()
    }

    /** Wi-Fi接続時（かつ従量制でない）のときのみ自動実行するか。 */
    fun isAutoCompressWifiOnly(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_COMPRESS_WIFI_ONLY, false)

    fun setAutoCompressWifiOnly(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_COMPRESS_WIFI_ONLY, enabled).apply()
    }

    /** これ未満のサイズ(MB)の動画は自動圧縮の対象外にする。0の場合は制限なし。 */
    fun getAutoCompressMinSizeMb(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_COMPRESS_MIN_SIZE_MB, 0)

    fun setAutoCompressMinSizeMb(context: Context, minSizeMb: Int) {
        prefs(context).edit().putInt(KEY_AUTO_COMPRESS_MIN_SIZE_MB, minSizeMb.coerceAtLeast(0)).apply()
    }

    /**
     * 定期実行(自動)を充電中のみに限定するか。
     * デフォルトはtrue(＝当初想定していた「夜間+充電中」の動作)。
     * ユーザーがオフにした場合は、時間帯条件だけで(充電の有無に関わらず)実行される。
     */
    fun isAutoCompressRequireCharging(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_COMPRESS_REQUIRE_CHARGING, true)

    fun setAutoCompressRequireCharging(context: Context, required: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_COMPRESS_REQUIRE_CHARGING, required).apply()
    }

    /**
     * 自動軽量化専用の画質設定。ホーム画面(手動/一括圧縮)の選択とは独立している。
     * 値: "high" / "medium"(既定) / "low"
     */
    fun getAutoCompressQuality(context: Context): String =
        prefs(context).getString(KEY_AUTO_COMPRESS_QUALITY, "medium") ?: "medium"

    fun setAutoCompressQuality(context: Context, quality: String) {
        prefs(context).edit().putString(KEY_AUTO_COMPRESS_QUALITY, quality).apply()
    }

    /**
     * 自動軽量化専用の解像度設定。ホーム画面の選択とは独立している。
     * 値: "original"(既定) / "1080p" / "720p" / "480p"
     */
    fun getAutoCompressResolution(context: Context): String =
        prefs(context).getString(KEY_AUTO_COMPRESS_RESOLUTION, "original") ?: "original"

    fun setAutoCompressResolution(context: Context, resolution: String) {
        prefs(context).edit().putString(KEY_AUTO_COMPRESS_RESOLUTION, resolution).apply()
    }

    /**
     * 出力コーデック。"h264"(既定・互換性重視) / "hevc"(同画質で約20〜30%小さく)。
     * 端末がHEVCエンコーダ非対応の場合は圧縮エンジン側がH.264へ自動フォールバックする。
     */
    fun getAutoCompressCodec(context: Context): String =
        prefs(context).getString(KEY_AUTO_COMPRESS_CODEC, "h264") ?: "h264"

    fun setAutoCompressCodec(context: Context, codec: String) {
        val safe = if (codec == "hevc") "hevc" else "h264"
        prefs(context).edit().putString(KEY_AUTO_COMPRESS_CODEC, safe).apply()
    }

    /** 音声ビットレート(kbps)。0は「元のまま」(指定しない)。それ以外は64〜320。既定128 */
    fun getAutoCompressAudioBitrateKbps(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_COMPRESS_AUDIO_BITRATE, 128)

    fun setAutoCompressAudioBitrateKbps(context: Context, kbps: Int) {
        val safe = if (kbps <= 0) 0 else kbps.coerceIn(64, 320)
        prefs(context).edit()
            .putInt(KEY_AUTO_COMPRESS_AUDIO_BITRATE, safe)
            .apply()
    }

    /** 音声トラック自体を付けない(ミュート圧縮) */
    fun isAutoCompressRemoveAudio(context: Context): Boolean =
        prefs(context).getBoolean(KEY_AUTO_COMPRESS_REMOVE_AUDIO, false)

    fun setAutoCompressRemoveAudio(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_AUTO_COMPRESS_REMOVE_AUDIO, enabled).apply()
    }

    /**
     * ファイル名/フォルダ名に含まれていたら自動圧縮の対象外にするキーワード。
     * 例: "WhatsApp"（アプリのダウンロード動画を避ける） / "ScreenRecord" など。
     */
    fun getAutoCompressExcludeKeywords(context: Context): List<String> =
        prefs(context).getStringSet(KEY_AUTO_EXCLUDE_KEYWORDS, emptySet())
            ?.filter { it.isNotBlank() }?.sorted() ?: emptyList()

    fun setAutoCompressExcludeKeywords(context: Context, keywords: Collection<String>) {
        val normalized = keywords.map { it.trim() }.filter { it.isNotBlank() }.toSet()
        prefs(context).edit().putStringSet(KEY_AUTO_EXCLUDE_KEYWORDS, normalized).apply()
    }

    /** 1回の自動実行で処理する最大本数(0 = 上限なし、1〜200で本数指定) */
    fun getAutoCompressMaxPerRun(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_MAX_PER_RUN, DEFAULT_MAX_PER_RUN)
            .coerceIn(0, MAX_PER_RUN_LIMIT)

    fun setAutoCompressMaxPerRun(context: Context, count: Int) {
        prefs(context).edit()
            .putInt(KEY_AUTO_MAX_PER_RUN, count.coerceIn(0, MAX_PER_RUN_LIMIT))
            .apply()
    }

    /** バッテリー残量がこの%未満なら自動実行しない(0で無効) */
    fun getAutoCompressMinBatteryPercent(context: Context): Int =
        prefs(context).getInt(KEY_AUTO_MIN_BATTERY, 0).coerceIn(0, 90)

    fun setAutoCompressMinBatteryPercent(context: Context, percent: Int) {
        prefs(context).edit()
            .putInt(KEY_AUTO_MIN_BATTERY, percent.coerceIn(0, 90))
            .apply()
    }

    /**
     * フォルダ個別の圧縮設定。未設定(null)の場合は全体設定が使われる。
     * (例: カメラフォルダは高画質、ダウンロードフォルダは低画質)
     */
    data class FolderProfile(
        val resolution: String,
        val quality: String,
        val codec: String,
        val audioBitrateKbps: Int,
        val removeAudio: Boolean
    )

    fun getFolderProfile(context: Context, folderUri: String): FolderProfile? {
        val json = prefs(context).getString(KEY_AUTO_FOLDER_PROFILES, null) ?: return null
        return try {
            val obj = JSONObject(json).optJSONObject(folderUri) ?: return null
            FolderProfile(
                resolution = obj.optString("resolution", "original"),
                quality = obj.optString("quality", "medium"),
                codec = obj.optString("codec", "h264"),
                audioBitrateKbps = obj.optInt("audioKbps", 128),
                removeAudio = obj.optBoolean("removeAudio", false)
            )
        } catch (e: Exception) {
            null
        }
    }

    fun setFolderProfile(context: Context, folderUri: String, profile: FolderProfile?) {
        val current = try {
            JSONObject(prefs(context).getString(KEY_AUTO_FOLDER_PROFILES, null) ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }
        try {
            if (profile == null) {
                current.remove(folderUri)
            } else {
                current.put(
                    folderUri,
                    JSONObject().apply {
                        put("resolution", profile.resolution)
                        put("quality", profile.quality)
                        put("codec", profile.codec)
                        put("audioKbps", profile.audioBitrateKbps)
                        put("removeAudio", profile.removeAudio)
                    }
                )
            }
            prefs(context).edit()
                .putString(KEY_AUTO_FOLDER_PROFILES, current.toString())
                .apply()
        } catch (e: Exception) {
            // 保存に失敗しても致命的ではない
        }
    }

    /** フォルダ個別設定の内容(設定指紋の変化検知用) */
    fun getFolderProfilesJson(context: Context): String =
        prefs(context).getString(KEY_AUTO_FOLDER_PROFILES, "") ?: ""
}
