package com.example.videocompressor

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 「どの手段で(MediaStoreの)撮影日時が本当に書き換わるか」を実機で切り分ける診断テスト。
 * 結果はすべて logcat のタグ [DateProbe] に出る。
 */
@RunWith(AndroidJUnit4::class)
class DateProbeTest {

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun expectedMs(): Long {
        val calendar = Calendar.getInstance()
        calendar.clear()
        calendar.set(2020, Calendar.JANUARY, 15, 9, 30, 0)
        return calendar.timeInMillis
    }

    private fun srcBytes(): ByteArray {
        val candidates = listOf(
            File(context.getExternalFilesDir(null), "date_test_src.mp4"),
            File(context.filesDir, "date_test_src.mp4")
        )
        val file = candidates.firstOrNull { it.exists() && it.length() > 0 }
            ?: error("テスト用の元動画が見つかりません")
        return file.readBytes()
    }

    private fun collection() =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

    private fun queryColumn(uri: Uri, column: String): String {
        return try {
            context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use { c ->
                if (!c.moveToFirst()) return "<no row>"
                val idx = c.getColumnIndex(column)
                when {
                    idx < 0 -> "<no column>"
                    c.getType(idx) == android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(idx).toString()
                    else -> c.getString(idx) ?: "<null>"
                }
            } ?: "<null cursor>"
        } catch (e: Exception) {
            "<error ${e.javaClass.simpleName}>"
        }
    }

    private fun fmt(ms: Long?): String =
        if (ms == null) "null" else SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date(ms))

    private fun log(step: String, uri: Uri) {
        val taken = MediaDateHelper.readDateTaken(context, uri)
        Log.i(
            "DateProbe",
            "$step | DATE_TAKEN=$taken (${fmt(taken)})" +
                " | DATE_MODIFIED=${queryColumn(uri, MediaStore.Video.Media.DATE_MODIFIED)}" +
                " | DATA=${queryColumn(uri, MediaStore.MediaColumns.DATA)}"
        )
    }

    private fun setDateTaken(uri: Uri, ms: Long): Int = try {
        context.contentResolver.update(
            uri,
            ContentValues().apply { put(MediaStore.Video.Media.DATE_TAKEN, ms) },
            null, null
        )
    } catch (e: Exception) {
        Log.i("DateProbe", "update() が例外: ${e.javaClass.simpleName}: ${e.message}")
        -1
    }

    @Test
    fun probe_whichMechanismActuallyWorks() {
        val expected = expectedMs()
        val bytes = srcBytes()
        val base = Environment.DIRECTORY_MOVIES + "/DateProbe"
        val name = "VID_20200115_093000_probe.mp4"

        // ---------- 手順1: insert の ContentValues に DATE_TAKEN を書いてみる ----------
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, expected)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, base)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(collection(), values)!!
        try {
            context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null, null
                )
            }
            Log.i("DateProbe", "=== 期待値 $expected (${fmt(expected)}) ===")
            log("A1 insert時にDATE_TAKENを書いた直後", uri)

            // ---------- 手順2: その場で update() 试着みる ----------
            Log.i("DateProbe", "A2 update() 影響行数=${setDateTaken(uri, expected)}")
            log("A2 update()直後", uri)

            // ---------- 手順3: 実ファイルパスを引いて mtime を書換 + 再スキャン ----------
            val path = queryColumn(uri, MediaStore.MediaColumns.DATA)
            if (path.startsWith("/storage") && File(path).exists()) {
                val file = File(path)
                MediaDateHelper.stampCompressedOutput(
                    file, MediaDateHelper.OriginalDates(expected, null, null)
                )
                Log.i("DateProbe", "A3 実ファイル mtime=${fmt(file.lastModified())} に設定済")
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf("video/mp4"), null)
                Thread.sleep(2500)
                log("A3 mtime書換+再スキャン後", uri)
            } else {
                Log.i("DateProbe", "A3 実パスを特定できず: $path")
            }

            // ---------- 手順4: もう一度 update() する ----------
            Log.i("DateProbe", "A4 再度update() 影響行数=${setDateTaken(uri, expected)}")
            log("A4 再度update後", uri)
        } finally {
            context.contentResolver.delete(uri, null, null)
        }
    }

    /** 手順B: 「ファイル本体(mvhd/mtime)を stamp してから insert」した場合に日付が載るか */
    @Test
    fun probe_stampedBytesInserted() {
        val expected = expectedMs()
        val bytes = srcBytes()
        val base = Environment.DIRECTORY_MOVIES + "/DateProbe"
        val name2 = "VID_20200115_093000_probe2.mp4"

        val v2 = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name2)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, base)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val uri2 = context.contentResolver.insert(collection(), v2)!!
        try {
            val tmp = File(context.cacheDir, "probe2.mp4")
            tmp.writeBytes(bytes)
            MediaDateHelper.stampCompressedOutput(
                tmp, MediaDateHelper.OriginalDates(expected, null, null)
            )
            context.contentResolver.openOutputStream(uri2)!!.use { out -> out.write(tmp.readBytes()) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.update(
                    uri2,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null, null
                )
            }
            log("B1 mvhd/mtime stamp済みバイト列を直接insert", uri2)

            Log.i("DateProbe", "B2 update() 影響行数=${setDateTaken(uri2, expected)}")
            log("B2 update後", uri2)

            val path = queryColumn(uri2, MediaStore.MediaColumns.DATA)
            if (path.startsWith("/storage") && File(path).exists()) {
                Log.i("DateProbe", "B3 実ファイル mtime=${fmt(File(path).lastModified())}")
            }
        } finally {
            context.contentResolver.delete(uri2, null, null)
        }
    }

    /** 手順C: SAFで作ったファイルにmtimeを様々な方法で設定できるか切り分ける */
    @Test
    fun probe_safMtimeMethods() {
        val expected = expectedMs()
        val trees = context.getSharedPreferences("video_compressor_settings", Context.MODE_PRIVATE)
            .getStringSet("auto_compress_folder_uris", emptySet())
            .orEmpty().map { Uri.parse(it) }
        val tree = trees.firstOrNull() ?: return
        val name = "VID_20200115_093000_mtimeprobe.mp4"
        val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(
            tree, android.provider.DocumentsContract.getTreeDocumentId(tree)
        )
        val docUri = try {
            android.provider.DocumentsContract.createDocument(context.contentResolver, parent, "video/mp4", name)
        } catch (e: Exception) {
            Log.i("DateProbe", "C1 createDocument 例外: ${e.message}"); null
        } ?: return
        try {
            context.contentResolver.openOutputStream(docUri)!!.use { it.write(srcBytes()) }
            val path = Mp4DateWriter.resolveFilePath(context, docUri)
            Log.i("DateProbe", "C2 path=$path exists=${path?.let { File(it).exists() }} canWrite=${path?.let { File(it).canWrite() }}")

            val file = path?.let { File(it) }
            if (file != null) {
                val r1 = file.setLastModified(expected)
                Log.i("DateProbe", "C3 File.setLastModified=$r1 -> mtime=${file.lastModified()} (期待 $expected)")
            }
            // fd経由の時刻変更(Os.futimens)は android.jar に無くリフレクションも
            // 実機では ClassNotFoundException になるため採用しない。
            val r2 = "対象外"
            Log.i("DateProbe", "C4 fd経由は非対応(Os.futimensはhidden) r2=$r2 mtime=${file?.lastModified()}")

            // utimensat(パス) をリフレクションで
            val r3 = try {
                val structClass = Class.forName("android.system.Os\$StructTimespec")
                val ctor = structClass.getConstructor(
                    Long::class.javaPrimitiveType, Long::class.javaPrimitiveType
                )
                val arrayClass = java.lang.reflect.Array.newInstance(structClass, 0).javaClass
                val times = java.lang.reflect.Array.newInstance(structClass, 2)
                java.lang.reflect.Array.set(times, 0, ctor.newInstance(expected / 1000L, 0L))
                java.lang.reflect.Array.set(times, 1, ctor.newInstance(expected / 1000L, 0L))
                Class.forName("android.system.Os")
                    .getMethod("utimensat", String::class.java, arrayClass)
                    .invoke(null, path, times)
                "ok"
            } catch (e: Throwable) {
                "${e.javaClass.simpleName}: ${e.message}"
            }
            Log.i("DateProbe", "C5 utimensat(パス)=$r3 -> mtime=${file?.lastModified()}")

            // MediaStoreの行がいつ現れるか、DATE_TAKENが何か
            for (i in 1..12) {
                Thread.sleep(2500)
                val row = queryRow(name)
                Log.i("DateProbe", "C6 t=${i * 2.5}s row=$row mtime=${file?.lastModified()}")
                if (row != null) break
            }
        } finally {
            try {
                android.provider.DocumentsContract.deleteDocument(context.contentResolver, docUri)
            } catch (e: Exception) {
            }
        }
    }

    /** 手順D: SDカードなど「primary以外」の共有ボリュームにMediaStoreで直接insertできるか */
    @Test
    fun probe_mediaStoreInsertOnRemovableVolume() {
        val expected = expectedMs()
        Log.i("DateProbe", "D0 isExternalStorageManager=${Environment.isExternalStorageManager()}")
        try {
            val osClass = Class.forName("android.system.Os")
            Log.i(
                "DateProbe",
                "D0 Os loaded=$osClass nested=${osClass.declaredClasses.map { it.simpleName }}"
            )
        } catch (e: Throwable) {
            Log.i("DateProbe", "D0 Osロード失敗: ${e.javaClass.simpleName}: ${e.message}")
        }

        val trees = context.getSharedPreferences("video_compressor_settings", Context.MODE_PRIVATE)
            .getStringSet("auto_compress_folder_uris", emptySet())
            .orEmpty().map { Uri.parse(it) }
        val sdTree = trees.firstOrNull {
            try {
                !android.provider.DocumentsContract.getTreeDocumentId(it).startsWith("primary")
            } catch (e: Exception) {
                false
            }
        } ?: run {
            Log.i("DateProbe", "D1 SDカード設定が無いのでスキップ")
            return
        }
        val docId = android.provider.DocumentsContract.getTreeDocumentId(sdTree)
        val relativePath = docId.substringAfter(":", "").trimEnd('/').let { if (it.isEmpty()) "" else "$it/" }
        Log.i("DateProbe", "D1 SD docId=$docId relativePath=$relativePath")

        val name = "VID_20200115_093000_sdprobe.mp4"
        val volumeCollection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, relativePath)
            put(MediaStore.Video.Media.IS_PENDING, 1)
            put(MediaStore.Video.Media.DATE_TAKEN, expected)
        }
        val uri = try {
            context.contentResolver.insert(volumeCollection, values)
        } catch (e: Exception) {
            Log.i("DateProbe", "D2 SDカードへのinsertが例外: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (uri == null) {
            Log.i("DateProbe", "D2 SDカードへのinsertがnullを返しました")
            return
        }
        try {
            context.contentResolver.openOutputStream(uri)!!.use { it.write(stampedBytes(expected)) }
            context.contentResolver.update(
                uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null
            )
            MediaDateHelper.stampMediaStoreFile(context, uri, MediaDateHelper.OriginalDates(expected, null, null))
            log("D3 SDカードinsert完了", uri)
            val path = queryColumn(uri, MediaStore.MediaColumns.DATA)
            Log.i("DateProbe", "D3 path=$path mtime=${path.takeIf { it.startsWith("/storage") }?.let { File(it).lastModified() }}")
        } finally {
            try {
                context.contentResolver.delete(uri, null, null)
            } catch (e: Exception) {
            }
        }
    }

    private fun stampedBytes(expected: Long): ByteArray {
        val tmp = File(context.cacheDir, "sdprobe.mp4")
        tmp.writeBytes(srcBytes())
        MediaDateHelper.stampCompressedOutput(tmp, MediaDateHelper.OriginalDates(expected, null, null))
        return tmp.readBytes()
    }

    private fun queryRow(displayName: String): String {
        return try {
            context.contentResolver.query(
                collection(),
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DATE_TAKEN,
                    MediaStore.MediaColumns.DATE_MODIFIED
                ),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null
            )?.use { c ->
                if (!c.moveToFirst()) "なし" else {
                    "id=${c.getLong(0)} dateTaken=${c.getLong(1)} (${fmt(c.getLong(1))})" +
                        " dateModified=${c.getLong(2)}"
                }
            } ?: "null cursor"
        } catch (e: Exception) {
            "<${e.javaClass.simpleName}>"
        }
    }
}
