package com.example.videocompressor

import org.json.JSONArray
import org.json.JSONObject

/**
 * 1件の圧縮履歴を表すデータクラス。
 * 「ダウンロード」（共有ストレージへの保存）が完了した動画についてのみ記録する。
 */
data class HistoryEntry(
    val fileName: String,
    val filePath: String,
    val originalSizeBytes: Long,
    val compressedSizeBytes: Long,
    val resolutionLabel: String,
    val qualityLabel: String,
    val timestampMs: Long,
    /**
     * 共有ストレージ上の実体のURI(content://...)。
     * [FIX] 自動軽量化の履歴は絶対パスを持っておけず(スコープドストレージ)、
     * パスだけで判定する画面では「ファイルなし」扱い・共有不可になっていた。
     */
    val contentUriString: String? = null,
    /** [FIX] 同一ファイル名・同一タイムスタンプの衝突でも1件を正確に削除できるためのID */
    val id: String = java.util.UUID.randomUUID().toString()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("fileName", fileName)
        put("filePath", filePath)
        put("originalSizeBytes", originalSizeBytes)
        put("compressedSizeBytes", compressedSizeBytes)
        put("resolutionLabel", resolutionLabel)
        put("qualityLabel", qualityLabel)
        put("timestampMs", timestampMs)
        put("id", id)
        if (contentUriString != null) put("contentUriString", contentUriString)
    }

    companion object {
        fun fromJson(obj: JSONObject): HistoryEntry = HistoryEntry(
            fileName = obj.optString("fileName"),
            filePath = obj.optString("filePath"),
            originalSizeBytes = obj.optLong("originalSizeBytes"),
            compressedSizeBytes = obj.optLong("compressedSizeBytes"),
            resolutionLabel = obj.optString("resolutionLabel"),
            qualityLabel = obj.optString("qualityLabel"),
            timestampMs = obj.optLong("timestampMs"),
            contentUriString = obj.optString("contentUriString").takeIf { it.isNotBlank() },
            // 以前のバージョンの履歴データにはidが無いため、この時点で払い直す
            id = obj.optString("id").takeIf { it.isNotBlank() }
                ?: java.util.UUID.randomUUID().toString()
        )

        fun listToJson(entries: List<HistoryEntry>): String {
            val array = JSONArray()
            entries.forEach { array.put(it.toJson()) }
            return array.toString()
        }

        fun listFromJson(text: String): List<HistoryEntry> {
            if (text.isBlank()) return emptyList()
            return try {
                val array = JSONArray(text)
                (0 until array.length()).map { i -> fromJson(array.getJSONObject(i)) }
            } catch (e: Exception) {
                emptyList()
            }
        }
    }
}
