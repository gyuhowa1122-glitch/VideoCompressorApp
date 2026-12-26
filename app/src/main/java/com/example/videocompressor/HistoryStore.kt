package com.example.videocompressor

import android.content.Context
import java.io.File

/**
 * 圧縮履歴をアプリ内部ストレージの JSON ファイル (history.json) に保存・読込する。
 * データ量が小さく構造も単純なため、Room 等は使わずシンプルなファイルI/Oで実装している。
 */
object HistoryStore {
    private const val FILE_NAME = "history.json"
    private const val MAX_ENTRIES = 200

    private fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    fun loadAll(context: Context): List<HistoryEntry> {
        val f = file(context)
        if (!f.exists()) return emptyList()
        return try {
            HistoryEntry.listFromJson(f.readText())
                .sortedByDescending { it.timestampMs }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun add(context: Context, entry: HistoryEntry) {
        val current = loadAll(context).toMutableList()
        current.add(0, entry)
        val trimmed = if (current.size > MAX_ENTRIES) current.take(MAX_ENTRIES) else current
        try {
            file(context).writeText(HistoryEntry.listToJson(trimmed))
        } catch (e: Exception) {
            // 履歴の保存に失敗しても圧縮結果自体には影響させない
        }
    }

    @Synchronized
    fun remove(context: Context, entry: HistoryEntry) {
        val current = loadAll(context).toMutableList()
        // [FIX] 従来はfilePath+timestampMsの一致だけを見ていたため、
        // 同じファイル名・同じ秒で2件保存されていると両方まとめて消えていた。
        // 現在はidを優先して照合し、古いデータに対しては従来の条件でフォールバックする。
        val sizeBefore = current.size
        current.removeAll { it.id == entry.id }
        if (current.size == sizeBefore) {
            current.removeAll {
                it.filePath == entry.filePath && it.timestampMs == entry.timestampMs
            }
        }
        try {
            file(context).writeText(HistoryEntry.listToJson(current))
        } catch (e: Exception) {
            // 無視
        }
    }

    @Synchronized
    fun clear(context: Context) {
        try {
            file(context).writeText("[]")
        } catch (e: Exception) {
            // 無視
        }
    }
}
