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

    /**
     * 列出 tree（文件夹）SAF URI 下的一级音频文档。
     * @return (uri, displayName) 列表；查询失败返回空列表
     */
    fun Context.listAudioDocuments(treeUri: Uri): List<Pair<Uri, String>> {
        val result = mutableListOf<Pair<Uri, String>>()
        try {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri,
                DocumentsContract.getTreeDocumentId(treeUri),
            )
            val projection = arrayOf(COLUMN_DOCUMENT_ID, COLUMN_MIME_TYPE, COLUMN_DISPLAY_NAME)
            val cursor = contentResolver.query(childrenUri, projection, null, null, null)
                ?: return result
            cursor.use {
                val docIdx = it.getColumnIndexOrThrow(COLUMN_DOCUMENT_ID)
                val mimeIdx = it.getColumnIndexOrThrow(COLUMN_MIME_TYPE)
                val nameIdx = it.getColumnIndexOrThrow(COLUMN_DISPLAY_NAME)
                while (it.moveToNext()) {
                    val mime = it.getString(mimeIdx)
                    if (mime != null && mime.startsWith("audio")) {
                        val docId = it.getString(docIdx)
                        result.add(
                            DocumentsContract.buildDocumentUriUsingTree(treeUri, docId) to
                                it.getString(nameIdx)
                        )
                    }
                }
            }
        } catch (e: Exception) {
            // 查询失败（持久授权被撤销等）：当作无可用音频，不中断播放流程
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
