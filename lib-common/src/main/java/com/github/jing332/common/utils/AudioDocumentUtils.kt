package com.github.jing332.common.utils

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME
import android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID
import android.provider.DocumentsContract.Document.COLUMN_MIME_TYPE

/**
 * SAF（DocumentsUI）音频文档工具。
 *
 * BGM 功能从全文件权限（MANAGE_EXTERNAL_STORAGE）迁移到 SAF 后，
 * musicList 中可能保存两类条目：
 *  - 绝对路径（旧版本选择，legacy）
 *  - content:// 文档 URI / tree URI（SAF 选择，通过 takePersistableUriPermission 持久授权）
 * 本工具负责把 tree URI 展开为其中的音频文档。
 */
object AudioDocumentUtils {

    /** 无 MIME 或 MIME 不准确（部分 provider 返回 application/octet-stream）时按扩展名兜底。 */
    private val AUDIO_EXTS = setOf(
        "mp3", "wav", "flac", "m4a", "aac", "ogg", "oga", "opus", "wma", "amr", "ape", "mka", "mid", "midi"
    )

    /** 递归深度上限，防止异常 provider 造成的无限目录环。 */
    private const val MAX_DEPTH = 8

    /**
     * 列出 tree（文件夹）SAF URI 下的音频文档（**递归**子文件夹，与旧的
     * FileUtils.getAllFilesInFolder 行为一致）。
     * @return (uri, displayName) 列表；查询失败返回已收集到的部分
     */
    fun Context.listAudioDocuments(treeUri: Uri): List<Pair<Uri, String>> {
        val result = mutableListOf<Pair<Uri, String>>()
        val visited = mutableSetOf<String>()
        val projection = arrayOf(COLUMN_DOCUMENT_ID, COLUMN_MIME_TYPE, COLUMN_DISPLAY_NAME)

        fun walk(dirDocId: String, depth: Int) {
            if (depth > MAX_DEPTH || !visited.add(dirDocId)) return
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirDocId)
            // 先把这一层读完再递归，避免持有外层 cursor 的同时再查子目录
            val docs = mutableListOf<Triple<String, String?, String?>>()
            try {
                val cursor = contentResolver.query(childrenUri, projection, null, null, null) ?: return
                cursor.use {
                    val docIdx = it.getColumnIndexOrThrow(COLUMN_DOCUMENT_ID)
                    val mimeIdx = it.getColumnIndexOrThrow(COLUMN_MIME_TYPE)
                    val nameIdx = it.getColumnIndexOrThrow(COLUMN_DISPLAY_NAME)
                    while (it.moveToNext()) {
                        val docId = it.getString(docIdx) ?: continue
                        docs.add(Triple(docId, it.getString(mimeIdx), it.getString(nameIdx)))
                    }
                }
            } catch (e: Exception) {
                // 查询失败（持久授权被撤销等）：当作无可用音频，不中断播放流程
                return
            }

            for ((docId, mime, name) in docs) {
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walk(docId, depth + 1)
                    continue
                }
                val ext = name?.substringAfterLast('.', "")?.lowercase().orEmpty()
                val isAudio = (mime != null && mime.startsWith("audio")) || ext in AUDIO_EXTS
                if (isAudio) {
                    result.add(
                        DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) to
                            (name ?: docId)
                    )
                }
            }
        }

        try {
            walk(DocumentsContract.getTreeDocumentId(treeUri), 0)
        } catch (e: Exception) {
            // 非 tree URI 等：返回已收集内容
        }
        return result
    }

    /** 普通文档 URI 的显示名（查询失败返回 URI 字符串） */
    fun Context.documentDisplayName(uri: Uri): String = try {
        contentResolver.query(uri, arrayOf(COLUMN_DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else uri.toString()
        } ?: uri.toString()
    } catch (e: Exception) {
        uri.toString()
    }
}
