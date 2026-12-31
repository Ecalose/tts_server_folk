package com.github.jing332.common.utils

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext


object ZipUtils {
    const val TAG = "ZipUtils"

    /**
     * Zip-slip 防护：校验 entry 解压后的目标路径没有逃出 destFolder。
     * 恶意构造的 zip（entry 名含 `../`）可直接在应用目录之外写文件，
     * 配合备份恢复流程可覆盖 SharedPreferences。
     */
    @Throws(IOException::class)
    private fun safeEntryFile(destFolder: File, entryName: String): File {
        val target = File(destFolder, entryName)
        val canonicalDest = destFolder.canonicalFile.absolutePath
        val canonicalTarget = target.canonicalFile.absolutePath
        if (canonicalTarget != canonicalDest &&
            !canonicalTarget.startsWith(canonicalDest + File.separator)
        ) {
            throw IOException("非法的 zip entry 路径（目录穿越）: $entryName")
        }
        return target
    }

    suspend fun zipFolder(sourceFolder: File, zipFile: File) {
        zipFile.delete()
        zipFile.parentFile?.mkdirs()
        zipFile.createNewFile()

        val fos = FileOutputStream(zipFile)
        val zos = ZipOutputStream(BufferedOutputStream(fos))

        zos.setLevel(Deflater.DEFAULT_COMPRESSION)
        zipFolder(sourceFolder, zos, "")
        zos.closeEntry()
        zos.close()
    }

    @Throws(IOException::class)
    private suspend fun zipFolder(folder: File, zos: ZipOutputStream, parentPath: String) {
        // 目录不可读时 listFiles() 返回 null：直接跳过，不能让备份整体 NPE 失败
        val files = folder.listFiles() ?: return
        val buffer = ByteArray(4096)
        var bytesRead: Int

        for (file in files) {
            if (!coroutineContext.isActive) break

            if (file.isDirectory) {
                zipFolder(file, zos, parentPath + file.name + "/")
            } else {
                val fis = FileInputStream(file)
                val bis = BufferedInputStream(fis)
                val entryPath = parentPath + file.name
                val entry = ZipEntry(entryPath)
                zos.putNextEntry(entry)
                while (bis.read(buffer).also { bytesRead = it } != -1) {
                    if (!coroutineContext.isActive) break
                    zos.write(buffer, 0, bytesRead)
                }
                bis.close()
                fis.close()
            }
        }
    }

    suspend fun unzipFile(zis: ZipInputStream, destFolder: File) {
        val buffer = ByteArray(4096)
        var bytesRead: Int
        var entry: ZipEntry? = zis.nextEntry
        while (coroutineContext.isActive && entry != null) {
            val entryName = entry.name
            val entryFile = safeEntryFile(destFolder, entryName)

            if (entry.isDirectory) {
                entryFile.mkdirs()
            } else {
                entryFile.parentFile?.mkdirs()
                entryFile.delete()
                entryFile.createNewFile()
                val fos = FileOutputStream(entryFile)
                val bos = BufferedOutputStream(fos)
                while (zis.read(buffer).also { bytesRead = it } != -1) {
                    bos.write(buffer, 0, bytesRead)
                }
                bos.close()
            }
            zis.closeEntry()

            entry = zis.nextEntry
        }
        zis.close()
    }


    /**
     * @param onProgress readCompressedSize 已经解压的压缩大小
     */
    suspend fun unzipFile(
        zis: ZipInputStream,
        destFolder: File,
        bufferSize: Int = 4096,

        onProgress: (readCompressedSize: Long, entry: ZipEntry?) -> Unit
    ) {
        val buffer = ByteArray(bufferSize)
        var bytesRead = 0
        var totalBytesRead = 0L

        withContext(Dispatchers.IO) {
            var entry: ZipEntry? = zis.nextEntry
            while (coroutineContext.isActive && entry != null) {
                val entryName = entry.name
                val entryFile = safeEntryFile(destFolder, entryName)

                onProgress(totalBytesRead, entry)
                Log.d(TAG, "unzipFile: $entryName")
                if (entry.isDirectory) {
                    entryFile.mkdirs()
                } else {
                    entryFile.parentFile?.mkdirs()
                    entryFile.delete()
                    entryFile.createNewFile()
                    FileOutputStream(entryFile).use { fos ->
                        BufferedOutputStream(fos).use { bos ->
                            while (coroutineContext.isActive && zis.read(buffer)
                                    .also { bytesRead = it } != -1
                            ) {
                                bos.write(buffer, 0, bytesRead)
                            }
                        }
                    }
                }
                zis.closeEntry()

                totalBytesRead += entry.compressedSize
                val next = zis.nextEntry
                if (next == null)
                    onProgress(totalBytesRead, null)

                entry = next
            }
            zis.close()
        }
    }
}