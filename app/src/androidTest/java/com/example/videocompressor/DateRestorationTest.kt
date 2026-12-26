package com.example.videocompressor

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Calendar
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 「圧縮後も元動画の撮影日時が保たれるか」を実機上で検証するテスト。
 * 検証する3経路:
 *   1) 日時の解決(DATE_TAKEN / ファイル名 の優先順位)
 *   2) ファイル本体への書き込み(MP4のmvhd creation_time と mtime)
 *   3) 書き戻し後の実体(MediaStoreのDATE_TAKEN/DATE_MODIFIED と insert先ファイルのmvhd)
 */
@RunWith(AndroidJUnit4::class)
class DateRestorationTest {

    private val context: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val toleranceMs = 2000L

    /** 2020-01-15 09:30:00（端末のローカル時刻）のエポックms */
    private fun expectedTimestampMs(): Long {
        val calendar = Calendar.getInstance()
        calendar.clear()
        calendar.set(2020, Calendar.JANUARY, 15, 9, 30, 0)
        return calendar.timeInMillis
    }

    private fun sourceVideoFile(): File {
        val candidates = listOf(
            File(context.getExternalFilesDir(null), "date_test_src.mp4"),
            File(context.filesDir, "date_test_src.mp4")
        )
        return candidates.firstOrNull { it.exists() && it.length() > 0 }
            ?: error("テスト用の元動画が見つかりません。")
    }

    /** カメラ撮影動画と同じ状態(ファイル本体に元の日時が入ってる)のバイト列を作る */
    private fun stampedSourceBytes(expectedMs: Long): ByteArray {
        val tmp = File(context.cacheDir, "date_source.mp4")
        tmp.writeBytes(sourceVideoFile().readBytes())
        MediaDateHelper.stampCompressedOutput(
            tmp, MediaDateHelper.OriginalDates(expectedMs, null, null)
        )
        return tmp.readBytes()
    }

    /** MP4の moov.mvhd に埋め込まれたcreation_timeを unix秒で返す */
    private fun readEmbeddedCreationSeconds(bytes: ByteArray): Long {
        val typeIndex = bytes.indexOf("mvhd")
        assertTrue("moov.mvhd が見つかりません", typeIndex > 0)
        // size(4) + "mvhd"(4) の直後 = version(1) + flags(3) の後が creation_time
        val offset = typeIndex + 4 + 4
        var value = 0L
        for (i in 0 until 4) {
            value = (value shl 8) or (bytes[offset + i].toLong() and 0xFFL)
        }
        return value - 2082844800L // MP4(1904) -> Unix(1970)
    }

    private fun readBytes(uri: Uri): ByteArray {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: error("ファイルを開けません: $uri")
        return pfd.use { descriptor ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { it.readBytes() }
        }
    }

    private fun ByteArray.indexOf(needle: String): Int {
        val target = needle.toByteArray(Charsets.ISO_8859_1)
        outer@ for (start in 0..(size - target.size)) {
            for (i in target.indices) {
                if (this[start + i] != target[i]) continue@outer
            }
            return start
        }
        return -1
    }

    /** 日時の解決と、ファイル本体(mvhd / mtime)への書き込みを検証する */
    @Test
    fun resolveTimestamp_andWriteIntoFileBody() {
        val expected = expectedTimestampMs()
        val source = sourceVideoFile()

        // --- 1) ファイル名から解決できる場合 ---
        val named = File(context.cacheDir, "VID_20200115_093000.mp4")
        source.copyTo(named, overwrite = true)
        named.setLastModified(expected)
        val fromName = MediaDateHelper.captureOriginalDates(
            context, Uri.fromFile(named), named.lastModified(), named.name
        )
        assertNotNull("ファイル名から日時を解決できませんでした", fromName.effectiveTimestampMs())
        assertEquals(
            "ファイル名(VID_20200115_093000)から日時が解決されること",
            expected.toDouble(),
            fromName.effectiveTimestampMs()!!.toDouble(),
            toleranceMs.toDouble()
        )

        // --- 2) MediaStoreの DATE_TAKEN が最優先 ---
        val sourceValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "VID_20200115_093000_source.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, expected)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_MOVIES + "/DateTest"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val sourceUri = context.contentResolver.insert(testCollection(), sourceValues)!!
        try {
            // [実機挙動] insert時のDATE_TAKENは無視され、スキャナが
            // 「ファイル本体 embedded creation_time / mtime」からDATE_TAKENを決める。
            // カメラ撮影動画と同じく、ファイル本体に日時が入っている状態を再現する。
            context.contentResolver.openOutputStream(sourceUri)!!.use { out ->
                out.write(stampedSourceBytes(expected))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.update(
                    sourceUri,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null, null
                )
            }

            val captured = MediaDateHelper.captureOriginalDates(
                context, sourceUri, 0L, "VID_20200115_093000_source.mp4"
            )
            assertNotNull(
                "MediaStoreのDATE_TAKENを解決できませんでした",
                captured.effectiveTimestampMs()
            )
            assertEquals(
                "DATE_TAKENが最優先で使われること",
                expected.toDouble(),
                captured.effectiveTimestampMs()!!.toDouble(),
                toleranceMs.toDouble()
            )

            // --- 3) ファイル本体(mvhd / mtime)への書き込み ---
            val stamped = File(context.cacheDir, "date_stamped.mp4")
            stamped.writeBytes(source.readBytes())
            val beforeSeconds = readEmbeddedCreationSeconds(stamped.readBytes())
            assertTrue(
                "ファイル本体への書き込みに失敗しました",
                MediaDateHelper.stampCompressedOutput(stamped, captured)
            )
            assertEquals(
                "mtimeが元の日時になること",
                expected.toDouble(),
                stamped.lastModified().toDouble(),
                toleranceMs.toDouble()
            )
            val afterSeconds = readEmbeddedCreationSeconds(stamped.readBytes())
            assertTrue("mvhdのcreation_timeが書き換わっていない", beforeSeconds != afterSeconds)
            assertEquals(
                "mvhdのcreation_timeが元の日時になること",
                (expected / 1000L).toDouble(),
                afterSeconds.toDouble(),
                toleranceMs / 1000.0
            )
        } finally {
            context.contentResolver.delete(sourceUri, null, null)
        }
    }

    private fun testCollection(): Uri =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }

    /** 圧縮結果を実際にMediaStoreへinsertした行の検証(DATE_TAKEN / 埋め込み日時) */
    @Test
    fun restoredRow_hasOriginalDateTakenAndEmbeddedDate() {
        val expected = expectedTimestampMs()
        val source = sourceVideoFile()

        // 元動画の日時を DATE_TAKEN として持つ元行を用意
        val sourceValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "VID_20200115_093000_orig2.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.DATE_TAKEN, expected)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_MOVIES + "/DateTest"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        val sourceUri = context.contentResolver.insert(testCollection(), sourceValues)!!
        val captured: MediaDateHelper.OriginalDates
        try {
            context.contentResolver.openOutputStream(sourceUri)!!.use { out ->
                out.write(stampedSourceBytes(expected))
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.update(
                    sourceUri,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null, null
                )
            }
            captured = MediaDateHelper.captureOriginalDates(context, sourceUri, 0L, null)
        } catch (e: Exception) {
            context.contentResolver.delete(sourceUri, null, null)
            throw e
        }

        // 圧縮後に insert した行へ日時を引き継ぐ
        val targetValues = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "VID_20200115_093000__COMP__.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_MOVIES + "/DateTest"
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            MediaDateHelper.applyToContentValues(this, captured)
        }
        val targetUri = context.contentResolver.insert(testCollection(), targetValues)!!
        try {
            val stamped = File(context.cacheDir, "date_target.mp4")
            stamped.writeBytes(source.readBytes())
            MediaDateHelper.stampCompressedOutput(stamped, captured)
            context.contentResolver.openOutputStream(targetUri)!!.use { out ->
                out.write(stamped.readBytes())
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.update(
                    targetUri,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null, null
                )
            }
            MediaDateHelper.stampMediaStoreFile(context, targetUri, captured)

            // 検証1: MediaStoreのDATE_TAKENが元動画と一致すること
            val actualDateTaken = MediaDateHelper.readDateTaken(context, targetUri)
            assertNotNull("DATE_TAKENが取得できませんでした", actualDateTaken)
            assertEquals(
                "MediaStoreのDATE_TAKENが元動画の日時になっていること",
                expected.toDouble(),
                actualDateTaken!!.toDouble(),
                toleranceMs.toDouble()
            )
            assertTrue(
                "verifyDateTaken が真であること",
                MediaDateHelper.verifyDateTaken(context, targetUri, expected)
            )

            // 検証2: insert先ファイルに埋め込まれたmvhd creation_timeも元の日時
            val embedded = readEmbeddedCreationSeconds(readBytes(targetUri))
            assertEquals(
                "insert先ファイルのmvhd creation_timeが元の日時になっていること",
                (expected / 1000L).toDouble(),
                embedded.toDouble(),
                toleranceMs / 1000.0
            )
        } finally {
            context.contentResolver.delete(targetUri, null, null)
            context.contentResolver.delete(sourceUri, null, null)
        }
    }

    /**
     * SAF(DocumentFile)で保存したときの復元を、設定済みの実フォルダで検証する。
     * 特に「SDカードなど primary 以外」のフォルダ(旧実装はパス解決に失敗して
     * 日付が復元されていなかった)を重点的に確認する。
     */
    @Test
    fun safDocumentPath_restoresDateInRealFolders() {
        val expected = expectedTimestampMs()
        val trees = context.getSharedPreferences("video_compressor_settings", Context.MODE_PRIVATE)
            .getStringSet("auto_compress_folder_uris", emptySet())
            .orEmpty()
            .map { Uri.parse(it) }
            .filter { it.scheme == "content" }
        assertTrue("テストに使えるフォルダ設定が見つかりません", trees.isNotEmpty())

        var verifiedFolders = 0
        for (tree in trees) {
            val name = "VID_20200115_093000__SAFT__.mp4"
            val docUri = try {
                // createDocument() は「親フォルダの document URI」を要求する
                val parentDocUri = android.provider.DocumentsContract.buildDocumentUriUsingTree(
                    tree, android.provider.DocumentsContract.getTreeDocumentId(tree)
                )
                android.provider.DocumentsContract.createDocument(
                    context.contentResolver, parentDocUri, "video/mp4", name
                )
            } catch (e: Exception) {
                Log.i("DateProbe", "SAF createDocument 失敗 tree=$tree : ${e.javaClass.simpleName}: ${e.message}")
                null
            } ?: run {
                Log.i("DateProbe", "SAF createDocument がnullを返しました tree=$tree")
                continue
            }
            Log.i(
                "DateProbe",
                "SAF 作成OK tree=$tree doc=${docId(docUri)}" +
                    " persistPerm=${context.contentResolver.persistedUriPermissions.any {
                        it.uri == tree || docId(it.uri) == docId(docUri)
                    }}"
            )

            try {
                // 実際のアプリの保存処理と同じ順序を再現する:
                //   1) 圧縮出力(キャッシュ)を元の日時でstamp  2) そのバイト列をSAFドキュメントへコピー
                //   3) 保存後に日付を復元
                val compressed = File(context.cacheDir, "saf_src.mp4")
                compressed.writeBytes(sourceVideoFile().readBytes())
                MediaDateHelper.stampCompressedOutput(
                    compressed, MediaDateHelper.OriginalDates(expected, null, null)
                )
                context.contentResolver.openOutputStream(docUri)!!.use { out ->
                    out.write(compressed.readBytes())
                }
                val diagnostics = runBlocking {
                    MediaDateHelper.restoreDatesForDocument(
                        context, docUri, MediaDateHelper.OriginalDates(expected, null, null), name
                    )
                }
                Log.i(
                    "DateProbe",
                    "SAF $tree -> foundMediaUri=${diagnostics.foundMediaUri}" +
                        " updated=${diagnostics.updated} stampedFile=${diagnostics.stampedFile}"
                )

                // 実ファイルのパス解決(SDカード対応)ができていること
                val resolvedPath = Mp4DateWriter.resolveFilePath(context, docUri)
                assertNotNull(
                    "実ファイルパスを解決できませんでした: ${docId(docUri)}",
                    resolvedPath
                )
                val mediaUri = queryMediaUriByName(name)
                Log.i(
                    "DateProbe",
                    "SAF 結果 path=$resolvedPath mtime=${File(resolvedPath!!).lastModified()}" +
                        " mediaUri=$mediaUri" +
                        " dateTaken=${mediaUri?.let { MediaDateHelper.readDateTaken(context, it) }}"
                )

                // 確実に保証できること: ファイル本体に埋め込んだ creation_time は元の日時
                val savedBytes = context.contentResolver.openFileDescriptor(docUri, "r")!!.use { pfd ->
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
                }
                assertEquals(
                    "保存先ファイルに埋め込まれたcreation_timeが元の日時になっていること",
                    (expected / 1000L).toDouble(),
                    readEmbeddedCreationSeconds(savedBytes).toDouble(),
                    toleranceMs / 1000.0
                )

                // 実ファイルのパス解決(SDカード対応)ができていること
                assertNotNull(
                    "実ファイルパスを解決できませんでした: ${docId(docUri)}",
                    resolvedPath
                )
                // MediaStore側のDATE_TAKEN: 「すべてのファイルへのアクセス」許可時は
                // 任意フォルダ(SDカード等)でも復元できる(実測で updated=true / dateTaken一致を確認)
                val mediaUriAllVolumes = findMediaUriAnyVolume(name)
                if (android.os.Environment.isExternalStorageManager()) {
                    assertNotNull("MediaStoreの行が見つかりません: $name", mediaUriAllVolumes)
                    val taken = MediaDateHelper.readDateTaken(context, mediaUriAllVolumes!!)
                    assertEquals(
                        "MediaStoreのDATE_TAKENが元の日時になっていること",
                        expected.toDouble(),
                        (taken ?: 0L).toDouble(),
                        toleranceMs.toDouble()
                    )
                } else {
                    Log.i(
                        "DateProbe",
                        "全ファイルアクセス未許可のためDATE_TAKENは記録のみ: " +
                            "mediaUri=$mediaUriAllVolumes"
                    )
                }
                verifiedFolders++
            } finally {
                try {
                    android.provider.DocumentsContract.deleteDocument(
                        context.contentResolver, docUri
                    )
                } catch (e: Exception) {
                    // 無視
                }
            }
        }
        assertTrue("検証できたフォルダがありません", verifiedFolders > 0)
    }

    /** 内部ストレージ以外のボリューム(SDカード等)も含む全ボリュームからMediaStoreの行を探す */
    private fun findMediaUriAnyVolume(displayName: String): Uri? {
        val collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        return try {
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                android.content.ContentUris.withAppendedId(collection, id)
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun docId(uri: Uri): String =
        try {
            android.provider.DocumentsContract.getDocumentId(uri)
        } catch (e: Exception) {
            "?"
        }

    private fun queryMediaUriByName(displayName: String): Uri? {
        val collection = testCollection()
        return try {
            context.contentResolver.query(
                collection,
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DATE_TAKEN
                ),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                android.content.ContentUris.withAppendedId(collection, id)
            }
        } catch (e: Exception) {
            null
        }
    }
}
