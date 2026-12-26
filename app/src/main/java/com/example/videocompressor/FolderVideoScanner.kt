package com.example.videocompressor

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.util.ArrayDeque

/**
 * 指定フォルダ(Storage Access FrameworkのツリーURI)内の動画ファイルをスキャンし、
 * ファイル名に識別文字列(圧縮済みの目印)を含まないものだけを「圧縮対象」として返す。
 *
 * サブフォルダも含めて再帰的にスキャンする(例: 「DCIM」を選んだ場合でも
 * 「DCIM/Camera」の中の動画まで見つけられるようにするため)。
 */
object FolderVideoScanner {

    data class ScannedVideo(
        val documentFile: DocumentFile,
        val name: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    data class ScannedImage(
        val documentFile: DocumentFile,
        val name: String,
        val sizeBytes: Long,
        val lastModifiedMs: Long
    )

    private const val VIDEO_MIME_PREFIX = "video/"
    private val VIDEO_EXTENSIONS = setOf("mp4", "mkv", "webm", "3gp", "mov", "m4v", "avi")

    private const val IMAGE_MIME_PREFIX = "image/"
    private val IMAGE_EXTENSIONS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

    // フォルダ構造が深すぎる場合の暴走防止（通常のカメラフォルダ構成なら十分な深さ）
    private const val MAX_DEPTH = 6

    /**
     * [treeUri] 以下(サブフォルダを含む)の動画ファイルのうち、
     * ファイル名に[compressedSuffix]を含まない(=未圧縮の)ものだけを返す。
     *
     * [minAgeMs] を指定すると、最終更新からこの時間だけ経過していないファイルを除外する。
     * [FIX] 従来は「見つかれば即対象」だったため、カメラアプリで録画直後(書き込み中)や
     * 編集アプリで保存中のファイルを掴んで、未完成の動画を圧縮→元削除する危険があった。
     * DocumentsProviderが最終更新時刻を返さない場合は(0以下)除外しない(取りこぼし防止)。
     *
     * フォルダ自体にアクセスできなかった場合(権限が失効している等)はnullを返す。
     * アクセスはできたが動画が1本も無かった場合は空リストを返す。
     * このnull/空リストの違いにより、呼び出し側で
     * 「フォルダにアクセスできない」と「対象の動画が無い」を区別できる。
     */
    fun scanUncompressedVideos(
        context: Context,
        treeUri: Uri,
        compressedSuffix: String,
        minAgeMs: Long = 0L,
        excludeKeywords: List<String> = emptyList()
    ): List<ScannedVideo>? {
        val rootDoc = try {
            DocumentFile.fromTreeUri(context, treeUri)
        } catch (e: Exception) {
            null
        } ?: return null

        if (!rootDoc.isDirectory) return null

        val results = mutableListOf<ScannedVideo>()
        // 相対パスも持ち回ることで、「フォルダ名にキーワードを含むサブフォルダごと除外」できる
        val queue = ArrayDeque<Triple<DocumentFile, Int, String>>()
        queue.add(Triple(rootDoc, 0, rootDoc.name ?: ""))
        var accessedAnyFolder = false
        val oldestAllowedModifiedMs =
            if (minAgeMs > 0L) System.currentTimeMillis() - minAgeMs else Long.MAX_VALUE

        while (queue.isNotEmpty()) {
            val (dir, depth, relativePath) = queue.removeFirst()

            val children = try {
                dir.listFiles()
            } catch (e: Exception) {
                continue // このフォルダだけ読めなかった場合はスキップして他は続行する
            }
            accessedAnyFolder = true

            for (doc in children) {
                if (doc.isDirectory) {
                    if (depth < MAX_DEPTH) {
                        queue.add(Triple(doc, depth + 1, "$relativePath/${doc.name ?: ""}"))
                    }
                    continue
                }
                if (!doc.isFile || !isVideoFile(doc)) continue

                val name = doc.name ?: continue
                if (compressedSuffix.isNotBlank() && name.contains(compressedSuffix)) {
                    continue // すでに圧縮済みなのでスキップ
                }
                // ユーザー指定のキーワードをファイル名/フォルダ名に含むものは対象外
                if (isExcluded(name, relativePath, excludeKeywords)) {
                    continue
                }

                val lastModifiedMs = try {
                    doc.lastModified()
                } catch (e: Exception) {
                    0L
                }
                // 最終更新が[oldestAllowedModifiedMs]より新しい(=書き込み/編集中の可能性)ものは除外
                if (lastModifiedMs > oldestAllowedModifiedMs) {
                    continue
                }
                results.add(ScannedVideo(doc, name, doc.length(), lastModifiedMs))
            }
        }

        // ルート自体にすらアクセスできなかった場合はnull（アクセス不可）として扱う
        if (!accessedAnyFolder) return null

        return results
    }

    /** ファイル名または相対パス(フォルダ名)にキーワードが含まれていれば対象外にする */
    private fun isExcluded(name: String, relativePath: String, keywords: List<String>): Boolean {
        if (keywords.isEmpty()) return false
        return keywords.any { keyword ->
            name.contains(keyword, ignoreCase = true) ||
                relativePath.contains(keyword, ignoreCase = true)
        }
    }

    private fun isVideoFile(doc: DocumentFile): Boolean {
        val name = doc.name ?: return false
        // ゴミ箱行きファイル(.trashed-...)や隠しファイルは対象にしない
        if (name.startsWith(".")) return false
        val mime = doc.type
        if (mime != null && mime.startsWith(VIDEO_MIME_PREFIX)) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTENSIONS
    }

    private fun isImageFile(doc: DocumentFile): Boolean {
        val name = doc.name ?: return false
        if (name.startsWith(".")) return false
        val mime = doc.type
        if (mime != null && mime.startsWith(IMAGE_MIME_PREFIX)) return true
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in IMAGE_EXTENSIONS
    }

    /**
     * [treeUri] 以下(サブフォルダを含む)の画像ファイルのうち、
     * ファイル名に[compressedSuffix]を含まない(=未圧縮の)ものだけを返す。
     * 走査条件(再帰の深さ・書き込み直後の除外・キーワード除外)は動画と同じ。
     * フォルダ自体にアクセスできなかった場合はnull、画像が無かった場合は空リスト。
     */
    fun scanUncompressedImages(
        context: Context,
        treeUri: Uri,
        compressedSuffix: String,
        minAgeMs: Long = 0L,
        excludeKeywords: List<String> = emptyList()
    ): List<ScannedImage>? {
        val rootDoc = try {
            DocumentFile.fromTreeUri(context, treeUri)
        } catch (e: Exception) {
            null
        } ?: return null

        if (!rootDoc.isDirectory) return null

        val results = mutableListOf<ScannedImage>()
        val queue = ArrayDeque<Triple<DocumentFile, Int, String>>()
        queue.add(Triple(rootDoc, 0, rootDoc.name ?: ""))
        var accessedAnyFolder = false
        val oldestAllowedModifiedMs =
            if (minAgeMs > 0L) System.currentTimeMillis() - minAgeMs else Long.MAX_VALUE

        while (queue.isNotEmpty()) {
            val (dir, depth, relativePath) = queue.removeFirst()

            val children = try {
                dir.listFiles()
            } catch (e: Exception) {
                continue
            }
            accessedAnyFolder = true

            for (doc in children) {
                if (doc.isDirectory) {
                    if (depth < MAX_DEPTH) {
                        queue.add(Triple(doc, depth + 1, "$relativePath/${doc.name ?: ""}"))
                    }
                    continue
                }
                if (!doc.isFile || !isImageFile(doc)) continue

                val name = doc.name ?: continue
                if (compressedSuffix.isNotBlank() && name.contains(compressedSuffix)) {
                    continue
                }
                if (isExcluded(name, relativePath, excludeKeywords)) {
                    continue
                }

                val lastModifiedMs = try {
                    doc.lastModified()
                } catch (e: Exception) {
                    0L
                }
                if (lastModifiedMs > oldestAllowedModifiedMs) {
                    continue
                }
                results.add(ScannedImage(doc, name, doc.length(), lastModifiedMs))
            }
        }

        if (!accessedAnyFolder) return null

        return results
    }
}
