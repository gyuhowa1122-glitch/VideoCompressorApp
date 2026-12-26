package com.example.videocompressor

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlinx.coroutines.delay

/**
 * 動画を圧縮すると新しいファイルとして作り直すことになるため、そのままだと
 *  - MediaStoreの「撮影日時/追加日時」
 *  - 動画ファイル自身に埋め込まれた撮影日時 (MP4の creation_time)
 *  - ファイルシステムの最終更新時刻 (mtime)
 * のすべてが圧縮した瞬間の時刻になり、ギャラリーアプリで見たときに
 * 日付が「今日」に変わって見えてしまう。
 *
 * これを防ぐため、圧縮前に元動画の日付情報を取得し(captureOriginalDates)、
 * 圧縮後の新しいファイルへ「3か所すべて」に書き戻す:
 *   1) MediaStore の DATE_TAKEN (applyToContentValues / restoreDatesForDocument)
 *   2) MP4本体の creation_time   (stampCompressedOutput -> Mp4DateWriter)
 *   3) ファイルの mtime          (stampCompressedOutput / MediaStore側はfutimens)
 * ギャラリーアプリは端末によって 1)/2)/3) のどれを「撮影日時／追加日時」として
 * 表示するかが異なるため、1か所だけでは必ず取りこぼしが出る。
 */
object MediaDateHelper {

    data class OriginalDates(
        val lastModifiedMs: Long,
        val dateTakenMs: Long?,
        val dateAddedSec: Long?
    ) {
        /** MediaStore・ファイル本体に書き込む、最も確からしい元の日時(ms)。 */
        fun effectiveTimestampMs(): Long? {
            if (dateTakenMs != null && dateTakenMs > 0) return dateTakenMs
            if (dateAddedSec != null && dateAddedSec > 0) return dateAddedSec * 1000L
            if (lastModifiedMs > 0) return lastModifiedMs
            return null
        }
    }

    /** 元動画(圧縮前)の日付情報を、可能な範囲で取得しておく。 */
    fun captureOriginalDates(
        context: Context,
        sourceUri: Uri,
        fallbackLastModifiedMs: Long,
        displayName: String? = null
    ): OriginalDates {
        // [FIX] 取得の優先順位を見直した。
        // 従来は「ファイル本体の creation_time」を最優先していたが、編集アプリやPC転送経由の
        // 動画では creation_time が「書き出し時刻(=最近)」になっていることがあり、その場合
        // 最優先すると逆に日付が壊れる。MediaStoreのDATE_TAKENと、Androidカメラの
        // ファイル名(VID_20240111_142011.mp4)のほうが信頼できる。
        //   優先度: MediaStore DATE_TAKEN > ファイル名 > 埋め込みcreation_time > DATE_ADDED
        val mediaStoreDates = queryDatesFromMediaStore(context, sourceUri)
            ?.takeIf { it.dateTakenMs != null || it.dateAddedSec != null }

        var resolvedTakenMs = mediaStoreDates?.dateTakenMs
            ?: displayName?.let { extractDateFromFileName(it) }
            ?: extractEmbeddedDateMs(context, sourceUri)

        // sourceUriはSAFの「ドキュメントURI」であり、DATE_TAKENのようなMediaStore固有の
        // 列を持たないことがある。その場合はファイル名検索 / MediaStore.getMediaUri()で
        // 実体のMediaStore URIを引いてから再取得する(端末によってどちらかが効く)。
        if (resolvedTakenMs == null && displayName != null) {
            findMediaUriByDisplayName(context, displayName)?.let { mediaUri ->
                resolvedTakenMs = queryDatesFromMediaStore(context, mediaUri)?.dateTakenMs
            }
        }
        if (resolvedTakenMs == null) {
            val resolvedMediaUri = try {
                MediaStore.getMediaUri(context, sourceUri)
            } catch (e: Exception) {
                null
            }
            if (resolvedMediaUri != null) {
                resolvedTakenMs = queryDatesFromMediaStore(context, resolvedMediaUri)?.dateTakenMs
            }
        }

        val lastModifiedMs = mediaStoreDates?.lastModifiedMs?.takeIf { it > 0 }
            ?: fallbackLastModifiedMs

        return OriginalDates(
            lastModifiedMs = lastModifiedMs,
            dateTakenMs = resolvedTakenMs,
            dateAddedSec = mediaStoreDates?.dateAddedSec
        )
    }

    // ==================================================================
    // 元動画からの「撮影日時」抽出
    // ==================================================================

    /**
     * Androidカメラ標準のファイル名(VID_20240111_142011.mp4 / IMG_... / PXL_...)から
     * 日時を抽出する。MediaStoreのDATE_TAKENが空の端末でも確実に効く強力な情報源。
     * カメラは「ローカル時刻」で命名するので、ここもローカル時刻として解釈する。
     */
    private val FILENAME_TIMESTAMP =
        Regex("(2[0-9]\\d{2}|1[0-9]\\d{2})(\\d{2})(\\d{2})[\\-_]?(\\d{2})(\\d{2})(\\d{2})")

    fun extractDateFromFileName(displayName: String): Long? {
        val match = FILENAME_TIMESTAMP.find(displayName) ?: return null
        return try {
            buildLocalTimestamp(
                year = match.groupValues[1].toInt(),
                month = match.groupValues[2].toInt(),
                day = match.groupValues[3].toInt(),
                hour = match.groupValues[4].toInt(),
                minute = match.groupValues[5].toInt(),
                second = match.groupValues[6].toInt()
            )
        } catch (e: Exception) {
            null
        }
    }

    /** 各要素を範囲チェックしたうえで、ローカル時刻としてエポックミリ秒に変換する。 */
    private fun buildLocalTimestamp(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
        second: Int
    ): Long? {
        if (month !in 1..12) return null
        if (day !in 1..31) return null
        if (hour !in 0..23) return null
        if (minute !in 0..59) return null
        if (second !in 0..59) return null

        val calendar = Calendar.getInstance(TimeZone.getDefault())
        calendar.clear()
        calendar.set(year, month - 1, day, hour, minute, second)
        return acceptPlausibleTimestamp(calendar.timeInMillis)
    }

    /** 動画ファイル自身に埋め込まれた撮影日時(MP4の creation_time など)を読む。 */
    private fun extractEmbeddedDateMs(context: Context, uri: Uri): Long? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            val rawDate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
                ?: return null
            parseMetadataDate(rawDate)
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

    /** 2000年より前・未来にすぎる値は誤抽出として捨てる */
    private fun acceptPlausibleTimestamp(ms: Long): Long? {
        val minPlausible = Calendar.getInstance().apply {
            clear()
            set(2000, 0, 1)
        }.timeInMillis
        val maxPlausible = System.currentTimeMillis() + 2L * 24 * 60 * 60 * 1000
        return if (ms in minPlausible..maxPlausible) ms else null
    }

    /**
     * METADATA_KEY_DATEの文字列を宽松的にパースする。
     * 端末/Androidバージョンによる表記ゆれに対応するため、日付・時刻の部分は桁で解釈し、
     * 末尾のタイムゾーン表記だけ別途読む。
     *   例) "20240111T142011.000Z" / "2024-01-11T14:20:11Z" / "2024-01-11 14:20:11+09:00"
     * タイムゾーン表記が無いものは「ローカル時刻」として扱う。
     * (MP4のcreation_timeをローカル時刻で記録するベンダー実装が存在し、UTC扱いすると
     *  9時間ずれて前日/翌日になってしまうため)
     */
    private val METADATA_DATETIME =
        Regex("^(\\d{4})\\D?(\\d{2})\\D?(\\d{2})\\D(\\d{2})\\D?(\\d{2})\\D?(\\d{2})")

    private val METADATA_TZ_OFFSET = Regex("([+-])(\\d{2}):?(\\d{2})$")

    private fun parseMetadataDate(rawDate: String): Long? {
        val text = rawDate.trim()
        val match = METADATA_DATETIME.find(text) ?: return null
        return try {
            val calendar = Calendar.getInstance(resolveMetadataTimeZone(text.substring(match.range.last + 1)))
            calendar.clear()
            calendar.set(
                match.groupValues[1].toInt(),
                match.groupValues[2].toInt() - 1,
                match.groupValues[3].toInt(),
                match.groupValues[4].toInt(),
                match.groupValues[5].toInt(),
                match.groupValues[6].toInt()
            )
            acceptPlausibleTimestamp(calendar.timeInMillis)
        } catch (e: Exception) {
            null
        }
    }

    /** 末尾のタイムゾーン表記(Z / +09:00 / +0900)を解釈する。表記が無ければローカル時刻。 */
    private fun resolveMetadataTimeZone(tail: String): TimeZone {
        if (tail.contains("Z", ignoreCase = true)) return TimeZone.getTimeZone("UTC")
        val offsetMatch = METADATA_TZ_OFFSET.find(tail.replace(" ", ""))
            ?: return TimeZone.getDefault()
        val sign = if (offsetMatch.groupValues[1] == "-") -1 else 1
        val offsetMinutes = sign * (
            offsetMatch.groupValues[2].toInt() * 60 + offsetMatch.groupValues[3].toInt()
            )
        return offsetTimeZone(offsetMinutes)
    }

    /** "GMT±HH:mm" 形式のオフセット専用タイムゾーンを作る */
    private fun offsetTimeZone(offsetMinutes: Int): TimeZone {
        val sign = if (offsetMinutes >= 0) "+" else "-"
        val abs = kotlin.math.abs(offsetMinutes)
        return TimeZone.getTimeZone(
            String.format(Locale.US, "GMT%s%02d:%02d", sign, abs / 60, abs % 60)
        )
    }

    /**
     * MediaStore.getMediaUri()に頼らず、ファイル名(DISPLAY_NAME)で
     * MediaStore.Video.Mediaを直接検索してURIを組み立てる。
     * 同名ファイルが複数ある場合を考えて、追加日時が最も新しいものを選ぶ。
     */
    private fun findMediaUriByDisplayName(context: Context, displayName: String): Uri? {
        return try {
            context.contentResolver.query(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Video.Media._ID),
                "${MediaStore.Video.Media.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                "${MediaStore.Video.Media.DATE_ADDED} DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val idIdx = cursor.getColumnIndex(MediaStore.Video.Media._ID)
                if (idIdx < 0) return null
                val id = cursor.getLong(idIdx)
                ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun queryDatesFromMediaStore(context: Context, uri: Uri): OriginalDates? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(
                    MediaStore.Video.Media.DATE_TAKEN,
                    MediaStore.Video.Media.DATE_ADDED,
                    MediaStore.Video.Media.DATE_MODIFIED
                ),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val takenIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_TAKEN)
                val addedIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_ADDED)
                val modifiedIdx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_MODIFIED)
                val dateTaken = if (takenIdx >= 0) cursor.getLong(takenIdx).takeIf { it > 0 } else null
                val dateAdded = if (addedIdx >= 0) cursor.getLong(addedIdx).takeIf { it > 0 } else null
                val dateModifiedSec =
                    if (modifiedIdx >= 0) cursor.getLong(modifiedIdx).takeIf { it > 0 } else null
                OriginalDates(
                    lastModifiedMs = (dateModifiedSec ?: 0L) * 1000L,
                    dateTakenMs = dateTaken,
                    dateAddedSec = dateAdded
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    // ==================================================================
    // 圧縮後ファイルへの日時書き戻し
    // ==================================================================

    /**
     * MediaStore insert用のContentValuesに元の日付情報を詰める。
     * [FIX 実測] HyperOS(MIUI)系では insert()/update() で DATE_TAKEN を書いても
     * 無視される(値は「今」になる)ため、これは「効く端末向けのbest-effort」であり、
     * 実際に効くのは「ファイル本体への埋め込み + 再スキャン」の経路
     * (stampCompressedOutput / stampMediaStoreFile) である。
     * 日時が1つも解決できなかった場合を除いては必ず DATE_TAKEN を詰める。
     */
    fun applyToContentValues(values: ContentValues, originalDates: OriginalDates) {
        val canonicalMs = originalDates.effectiveTimestampMs() ?: return
        values.put(MediaStore.Video.Media.DATE_TAKEN, canonicalMs)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // API 29未満(レガストストレージ)では DATE_ADDED / DATE_MODIFIED も実体に効く
            values.put(MediaStore.Video.Media.DATE_ADDED, canonicalMs / 1000L)
            values.put(MediaStore.Video.Media.DATE_MODIFIED, canonicalMs / 1000L)
        }
    }

    /**
     * 圧縮後の一時ファイル「本体」に元の日付を焼き込む(mtime + MP4のcreation_time)。
     * MediaStoreへ copyTo() する「前」に呼ぶことで、copy先の実ファイルにも伝播する。
     */
    fun stampCompressedOutput(compressedFile: File, originalDates: OriginalDates): Boolean {
        val canonicalMs = originalDates.effectiveTimestampMs() ?: return false
        val embedded = Mp4DateWriter.writeEmbeddedTimestamps(compressedFile, canonicalMs)
        val modified = Mp4DateWriter.setLastModifiedForFile(compressedFile, canonicalMs)
        return embedded || modified
    }

    /**
     * 圧縮結果の実ファイル(保存先)へ元の日付を反映する。
     * 中身書き込み(openOutputStream)は最後に実施されるため、その後に呼ぶこと。
     *
     * [FIX 実測で判明] この端末(HyperOS)では
     *   - MediaStore.insert()のContentValuesにDATE_TAKENを入れても無視される
     *   - contentResolver.update()でDATE_TAKENを書いても「影響行数0」で何も起きない
     * ので、実ファイル(mtime と MP4の埋め込みcreation_time)を書き換えたうえで
     * MediaScannerConnection.scanFile()で再スキャンするしかない。
     * スキャナは mtime / 埋め込みcreation_time から DATE_TAKEN を再計算するため、
     * これだけでギャラリー上の撮影日時が元の日付になる(実測で確認済み)。
     */
    fun stampMediaStoreFile(context: Context, uri: Uri, originalDates: OriginalDates): Boolean {
        val canonicalMs = originalDates.effectiveTimestampMs() ?: return false
        val path = resolveFilePathColumn(context, uri)
            ?: Mp4DateWriter.resolveFilePath(context, uri)

        var stampedFile = false
        var rescanned = false
        if (path != null) {
            val file = File(path)
            if (file.exists()) {
                // mtimeを元の日時に寄せ(MSOはDATE_TAKEN/DATE_MODIFIEDをここから算出する)
                val modified = Mp4DateWriter.setLastModifiedForFile(file, canonicalMs)
                val embedded = try {
                    Mp4DateWriter.writeEmbeddedTimestamps(file, canonicalMs)
                } catch (e: Exception) {
                    false
                }
                stampedFile = modified || embedded
                // 再スキャンでMediaStore側のDATE_TAKENを元の日時に更新させる
                rescanned = scanAndWait(context, path)
            }
        }
        if (!stampedFile) {
            // 実パスが特定できない場合は、URIから解決できる方法だけを試す
            stampedFile = Mp4DateWriter.setLastModifiedByPath(context, uri, canonicalMs)
        }
        if (!stampedFile && !rescanned) {
            // どの手段も使えない場合のbest-effort(素のAndroidでは効く)
            try {
                context.contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Video.Media.DATE_TAKEN, canonicalMs) },
                    null, null
                )
            } catch (e: Exception) {
                // 無視
            }
        }
        return stampedFile || rescanned
    }

    /**
     * MediaScannerConnection.scanFile()を「完了するまで待つ」付きで実行する。
     * MediaStoreの行は非同期に更新されるため、スキャンを投げた直後にDATE_TAKENを
     * 読み返すと必ず「まだ古い値」になるため、ここは完了を待つ必要がある。
     */
    private fun scanAndWait(context: Context, path: String, timeoutMs: Long = SCAN_TIMEOUT_MS): Boolean {
        return try {
            val latch = java.util.concurrent.CountDownLatch(1)
            MediaScannerConnection.scanFile(
                context, arrayOf(path), arrayOf("video/mp4")
            ) { scannedUri, _ -> latch.countDown() }
            val completed = latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!completed) {
                android.util.Log.w("MediaDate", "再スキャンが時間内に完了しませんでした: $path")
            }
            completed
        } catch (e: Exception) {
            false
        }
    }

    /** 再スキャンの完了待ち上限。実測では通常1秒未満で終わる */
    private const val SCAN_TIMEOUT_MS = 4000L

    /** MediaStoreのDATA列 → (SAFのドキュメントID) の順で実ファイルパスを解決する */
    private fun resolveFilePathColumn(context: Context, uri: Uri): String? {
        val fromColumn = try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) null
                else {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx < 0) null
                    else cursor.getString(idx)?.takeIf { it.isNotBlank() && File(it).exists() }
                }
            }
        } catch (e: Exception) {
            null
        }
        return fromColumn ?: Mp4DateWriter.resolveFilePath(context, uri)
    }

    /** DATE_ADDED / DATE_MODIFIED を DATE_TAKEN の値で補完する(低API向けの下請け) */
    private fun putAddedAndModifiedSeconds(values: ContentValues, canonicalMs: Long) {
        values.put(MediaStore.Video.Media.DATE_ADDED, canonicalMs / 1000L)
        values.put(MediaStore.Video.Media.DATE_MODIFIED, canonicalMs / 1000L)
    }

    /**
     * 書き戻し後にMediaStoreへ実際に反映されたかを読み直して返す。
     * (戻り値booleanだけでは「updateが成功しただけ」で実効性は分からなかったため)
     * ※ DATE_TAKENが秒単位に丸められる端末があるため誤差2秒まで許容する。
     */
    fun verifyDateTaken(context: Context, uri: Uri, expectedMs: Long, toleranceMs: Long = 2000L): Boolean {
        val actual = readDateTaken(context, uri) ?: return false
        return kotlin.math.abs(actual - expectedMs) <= toleranceMs
    }

    fun readDateTaken(context: Context, uri: Uri): Long? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.Video.Media.DATE_TAKEN),
                null, null, null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val idx = cursor.getColumnIndex(MediaStore.Video.Media.DATE_TAKEN)
                if (idx < 0) null else cursor.getLong(idx).takeIf { it > 0 }
            }
        } catch (e: Exception) {
            null
        }
    }

    /** 書き戻し後の実効性確認の試行回数(1回ごとに retryDelayMs 待つ) */
    private const val RESTORE_VERIFY_RETRY_COUNT = 8

    /** 書き戻し処理の成否を切り分けた診断結果 */
    data class RestoreDiagnostics(
        /** MediaStore側の実行体をファイル名検索で見つけられたか */
        val foundMediaUri: Boolean,
        /** 実際にDATE_TAKENが期待値と一致したか */
        val updated: Boolean,
        /** ファイル本体(mtime / MP4のcreation_time)への書き込みに成功したか */
        val stampedFile: Boolean
    )

    /**
     * SAF(DocumentFile)経由で作ったファイルはMediaStoreのinsert経路と別になるため、
     * 保存後に元の日付を復元する。
     *
     * [FIX 実測で判明] HyperOS等の端末では contentResolver.update() による DATE_TAKEN の
     * 書き換えが「影響行数0」で何も起こらない(0行/値も変わらない)。
     * したがって以下を順に試す:
     *   1) 保存先の実ファイルを特定(mtime と MP4のcreation_timeを元の日時に書き換え)
     *   2) MediaScannerConnection.scanFile() で再スキャン(完了を待ってから確認)
     *      → スキャナが mtime/creation_time から DATE_TAKEN を再計算する
     *   3) 最後に update() を1回だけ試す(素のAndroidでは効く / ここでは無害)
     * 従来は update() を6回リトライしており、この端末では毎回無駄に3秒を消費していた。
     */
    suspend fun restoreDatesForDocument(
        context: Context,
        newDocumentUri: Uri,
        originalDates: OriginalDates,
        newFileName: String,
        retryDelayMs: Long = 300L
    ): RestoreDiagnostics {
        val canonicalMs = originalDates.effectiveTimestampMs()
            ?: return RestoreDiagnostics(foundMediaUri = false, updated = false, stampedFile = false)

        // (1) 実ファイルパスの特定。MediaStoreの行 → ドキュメントID → 慣例のパス、の順
        val preExistingMediaUri = findMediaUriByDisplayName(context, newFileName)
        val resolvedPath = preExistingMediaUri?.let { resolveFilePathColumn(context, it) }
            ?: Mp4DateWriter.resolveFilePath(context, newDocumentUri)
            ?: resolvePrimaryStorageFilePath(context, newFileName)

        // (2) ファイル本体(mtime + MP4のcreation_time)を元の日付に寄せる。
        //     ※必ず再スキャンより先にやる。スキャナはmtimeを読んでDATE_TAKENを決めるため、
        //       順番が入れ替わると「今日」のままインデックスされる。
        var stampedFile = false
        if (resolvedPath != null) {
            val file = File(resolvedPath)
            if (file.exists()) {
                val modified = Mp4DateWriter.setLastModifiedForFile(file, canonicalMs)
                val embedded = try {
                    Mp4DateWriter.writeEmbeddedTimestamps(file, canonicalMs)
                } catch (e: Exception) {
                    false
                }
                stampedFile = modified || embedded
            }
        }
        if (!stampedFile) {
            stampedFile = Mp4DateWriter.setLastModifiedByPath(context, newDocumentUri, canonicalMs)
        }

        // (3) 再スキャン(MediaStoreのDATE_TAKENを元の日時に直す。完了を待つ)
        if (resolvedPath != null) {
            scanAndWait(context, resolvedPath)
        }

        // (4) best-effort の update(素のAndroid/旧APIでは効く。実害はない)
        val mediaUri = findMediaUriByDisplayName(context, newFileName) ?: newDocumentUri
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DATE_TAKEN, canonicalMs)
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                putAddedAndModifiedSeconds(this, canonicalMs)
            }
        }
        try {
            context.contentResolver.update(mediaUri, values, null, null)
        } catch (e: Exception) {
            // スキャンがまだ走っていない/列が読めない等。無視して検証へ進む
        }

        // (5) 実効性の確認(MediaStoreの更新は非同期なので少しだけ待つ)
        var updated = verifyDateTaken(context, mediaUri, canonicalMs)
        var attempts = 0
        while (!updated && attempts < RESTORE_VERIFY_RETRY_COUNT) {
            delay(retryDelayMs)
            updated = verifyDateTaken(context, mediaUri, canonicalMs)
            attempts++
        }
        return RestoreDiagnostics(
            foundMediaUri = mediaUri != newDocumentUri,
            updated = updated,
            stampedFile = stampedFile
        )
    }

    /**
     * SAF(DocumentFile)で作ったファイルの実パスを推定する。
     * このアプリは RELATIVE_PATH=DCIM/Camera で作成しているので、Primaryストレージの
     * DCIM/Camera/<ファイル名> に存在する確度が高い。複数候補から実際に存在するものを返す。
     * 見つからなければnull(=その日はupdate()経由の書き戻しにフォールバックする)。
     */
    private fun resolvePrimaryStorageFilePath(context: Context, fileName: String): String? {
        val candidates = mutableListOf<String>()
        candidates.add(
            File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
                "Camera/$fileName"
            ).absolutePath
        )
        val externalDir = context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        if (externalDir != null) {
            candidates.add(File(externalDir, fileName).absolutePath)
        }
        return candidates.firstOrNull { path ->
            try {
                File(path).exists()
            } catch (e: Exception) {
                false
            }
        }
    }
}
