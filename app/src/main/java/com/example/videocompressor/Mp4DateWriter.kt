package com.example.videocompressor

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit

/**
 * 圧縮で作り直した動画ファイル「本体」に、元動画の撮影日時を焼き込むためのヘルパー。
 *
 * 理由:
 * MediaStore の DATE_TAKEN だけ書き戻しても、ギャラリーアプリによっては
 *   - 動画ファイル自身に埋め込まれた撮影日時 (MP4の moov.mvhd creation_time)
 *   - ファイルシステムの最終更新時刻 (mtime)
 * のほうを「撮影日時／追加日時」として表示する。
 * Media3 Transformer はメタデータを引き継がないため、出力ファイルは
 * 埋め込み日時も mtime も「圧縮した瞬間」になってしまう。
 * そこで、圧縮後のファイルに対して次を行う。
 *   1) writeEmbeddedTimestamps() : MP4の moov.mvhd の creation_time / modification_time を書換
 *      (mvhdはサイズ固定なので、ファイルサイズを変えずにその場で書き換えられる)
 *   2) setLastModifiedForFile() / setLastModifiedViaDescriptor() : ファイルのmtimeを設定
 *      (MediaStoreの DATE_MODIFIED は実ファイルのmtimeから算出されるため追随する)
 */
object Mp4DateWriter {

    /** MP4(macOS)タイムスタンプの基点 1904-01-01 00:00:00 UTC を Unix秒へ換算する差 */
    private const val MP4_EPOCH_OFFSET_SEC = 2082844800L

    /** mvhd のタイムスタンプ書き込み位置 */
    private data class MvhdTarget(val offset: Long, val version: Int)

    /**
     * MP4ファイル本体の creation_time / modification_time を timestampMs に書き換える。
     * MP4のボックス構造を走査して moov.mvhd を正確に探してその場書換するため、
     * ファイルサイズは変化しない（再生互換性への影響なし）。
     * MP4以外／構造異常の場合は false を返すだけで、呼び出し側の処理は壊さない。
     */
    fun writeEmbeddedTimestamps(file: File, timestampMs: Long): Boolean {
        if (timestampMs <= 0L) return false
        if (!file.exists() || file.length() < 16L) return false
        return try {
            RandomAccessFile(file, "rw").use { raf ->
                val target = findMvhd(raf, 0L, raf.length(), 0) ?: return false
                val mp4Seconds =
                    TimeUnit.MILLISECONDS.toSeconds(timestampMs) + MP4_EPOCH_OFFSET_SEC
                if (mp4Seconds <= 0L) return false
                writeTimestamps(raf, target, mp4Seconds)
                true
            }
        } catch (e: Exception) {
            false
        }
    }

    /** アプリ専用ディレクトリなど、直接Fileで触れるファイルのmtimeを設定する。 */
    fun setLastModifiedForFile(file: File, timestampMs: Long): Boolean {
        if (timestampMs <= 0L) return false
        return try {
            file.setLastModified(timestampMs)
        } catch (e: Exception) {
            false
        }
    }

    /**
     * content:// URI（MediaStore insertで作ったファイル / SAFで作ったファイル）の
     * 実ファイルパスを解決して mtime を設定する。
     *
     * ※ android.system.Os.futimens は公開APIとして android.jar に存在しないため、
     * パス経由での設定になる。自分が作成したファイルなので書き込み権限がある。
     * 解決できない端末/URIの場合は false を返すだけで、呼び出し側の処理は続行する。
     */
    fun setLastModifiedByPath(context: Context, uri: Uri, timestampMs: Long): Boolean {
        if (timestampMs <= 0L) return false
        val path = resolveFilePath(context, uri) ?: return false
        return setLastModifiedForFile(File(path), timestampMs)
    }

    /** MediaStoreのDATA列 → SAFのドキュメントID の順で実ファイルパスを解決する */
    fun resolveFilePath(context: Context, uri: Uri): String? {
        try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx >= 0) {
                        val path = cursor.getString(idx)
                        if (!path.isNullOrBlank() && File(path).exists()) return path
                    }
                }
            }
        } catch (e: Exception) {
            // 取得できない場合は次の方策へ
        }
        return resolvePathFromDocumentId(uri)
    }

    /**
     * SAFドキュメントURI(外部ストレージ) → 実ファイルパス。
     *
     * [FIX] 従来は "primary:"(内部ストレージ)だけしか扱っておらず、SDカード
     * (例: "EBFE-FD4E:まるけぃTV/foo.mp4")では必ずnullを返していた。その結果、
     * SDカードのフォルダにSAFで保存した圧縮動画は mtime も再スキャンも行われず、
     * ギャラリーの撮影日時が「圧縮した日」になっていた(実測で判明)。
     */
    fun resolvePathFromDocumentId(uri: Uri): String? {
        return try {
            if (uri.authority != "com.android.externalstorage.documents") return null
            val docId = DocumentsContract.getDocumentId(uri)
            val parts = docId.split(":", limit = 2)
            if (parts.size != 2) return null
            val volumeId = parts[0]
            val relative = parts[1]
            val root = if (volumeId == "primary") {
                Environment.getExternalStorageDirectory().absolutePath
            } else {
                // 着脱可能なボリューム(SDカード等)は /storage/<volumeId> にマウントされる
                "/storage/$volumeId"
            }
            val path = File(root, relative).absolutePath
            if (File(path).exists()) path else null
        } catch (e: Exception) {
            null
        }
    }

    // ------------------------------------------------------------------
    // MP4ボックストラバース（moov.mvhd 探索）
    // ------------------------------------------------------------------

    private fun findMvhd(raf: RandomAccessFile, start: Long, end: Long, depth: Int): MvhdTarget? {
        if (depth > 4) return null
        var pos = start
        while (pos + 8L <= end) {
            raf.seek(pos)
            var size = readUnsignedInt(raf)
            val type = readFourCc(raf)
            var headerSize = 8L

            when (size) {
                1L -> { // 64bit size (largesize) が続く
                    size = readUnsignedLong(raf)
                    headerSize = 16L
                }
                0L -> size = end - pos // このボックスがファイル末尾まで続く
            }
            if (size < headerSize || pos + size > end) break // 構造破綻はこの階層で打ち切り

            when (type) {
                "moov" -> {
                    val found = findMvhd(raf, pos + headerSize, pos + size, depth + 1)
                    if (found != null) return found
                }
                "mvhd" -> {
                    // version(1) + flags(3) の直後が creation_time
                    raf.seek(pos + headerSize)
                    val version = raf.read() and 0xFF
                    return MvhdTarget(pos + headerSize + 4L, version)
                }
            }
            pos += size
        }
        return null
    }

    /** mvhd の creation_time / modification_time を同じ日時で上書きする */
    private fun writeTimestamps(raf: RandomAccessFile, target: MvhdTarget, mp4Seconds: Long) {
        raf.seek(target.offset)
        if (target.version == 1) {
            writeUnsignedLong(raf, mp4Seconds) // creation_time (64bit)
            writeUnsignedLong(raf, mp4Seconds) // modification_time (64bit)
        } else {
            writeUnsignedInt(raf, mp4Seconds) // creation_time (32bit)
            writeUnsignedInt(raf, mp4Seconds) // modification_time (32bit)
        }
    }

    private fun readUnsignedInt(raf: RandomAccessFile): Long {
        var value = 0L
        repeat(4) { value = (value shl 8) or (raf.read().toLong() and 0xFFL) }
        return value
    }

    private fun readUnsignedLong(raf: RandomAccessFile): Long {
        var value = 0L
        repeat(8) { value = (value shl 8) or (raf.read().toLong() and 0xFFL) }
        return value
    }

    private fun writeUnsignedInt(raf: RandomAccessFile, value: Long) {
        val v = value.coerceAtLeast(0L)
        raf.write(((v shr 24) and 0xFFL).toInt())
        raf.write(((v shr 16) and 0xFFL).toInt())
        raf.write(((v shr 8) and 0xFFL).toInt())
        raf.write((v and 0xFFL).toInt())
    }

    private fun writeUnsignedLong(raf: RandomAccessFile, value: Long) {
        val v = value.coerceAtLeast(0L)
        for (shift in 56 downTo 0 step 8) {
            raf.write(((v shr shift) and 0xFFL).toInt())
        }
    }

    private fun readFourCc(raf: RandomAccessFile): String {
        val bytes = ByteArray(4)
        raf.readFully(bytes)
        return String(bytes, Charsets.ISO_8859_1)
    }
}
