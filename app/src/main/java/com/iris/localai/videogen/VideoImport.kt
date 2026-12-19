package com.iris.localai.videogen

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.iris.localai.data.Format
import com.iris.localai.imagegen.ImageGenFiles
import com.iris.localai.imagegen.ImageModel
import com.iris.localai.imagegen.RemoteFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * 3.7.17：从系统文件夹选择器导入 LTX-Video QNN v81 模型。
 * 支持选择：
 *  - 已经分好类的 `ltx-v81-5s/` 或 `ltx-v81-768/` 文件夹（连同同级的 `_shared/`）；
 *  - 从 Hugging Face 下载的 `v81/` 或 `v81/512x320x121/` 原始目录（会自动挑出 chunk0..3、VAE、T5、stub）。
 * 文件按模型目录规则复制到 `Download/IRIDIS/models/videogen`（无公共目录权限时到私有目录）。
 */
object VideoImport {
    private data class Entry(val rel: String, val name: String, val uri: Uri, val size: Long)

    suspend fun importTree(context: Context, tree: Uri, onProgress: (Float, String) -> Unit = { _, _ -> }): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val entries = scanTree(context, tree)
                if (entries.isEmpty()) throw IOException("所选文件夹是空的")

                val root = VideoStorage.location(context).dir
                root.mkdirs()

                // 先按 VAE 解码器文件名识别要导入哪套模型；如果同时包含两套就都导入。
                val targets = LinkedHashSet<ImageModel>()
                for (m in VideoCatalog.videoModels) {
                    val vaeName = when (m.id) {
                        VideoCatalog.LTX_V81_5S.id -> "ltxv_vae_512x320x25.bin"
                        VideoCatalog.LTX_V81_768.id -> "ltxv_vae_768x512x25.bin"
                        else -> null
                    }
                    if (vaeName != null && entries.any { it.name == vaeName }) targets += m
                }
                if (targets.isEmpty()) {
                    val has5 = entries.any { it.rel.contains("512x320x121") || it.name == "ltxv_vae_enc_512x320.bin" }
                    val has768 = entries.any { it.rel.contains("768x512") || it.name == "ltxv_vae_enc_768x512.bin" }
                    if (has5) targets += VideoCatalog.LTX_V81_5S
                    if (has768) targets += VideoCatalog.LTX_V81_768
                }
                if (targets.isEmpty()) {
                    throw IOException("没找到 LTX-Video v81 的 VAE 分块（ltxv_vae_512x320x25.bin 或 ltxv_vae_768x512x25.bin）。请选择包含完整 LTX-Video QNN v81 文件的文件夹。")
                }

                // 目标路径 -> (来源, 期望大小)；公共文件只复制一次
                val plan = LinkedHashMap<String, Pair<Entry, Long>>()
                val missing = LinkedHashSet<String>()
                for (m in targets) for (rf in m.files) {
                    val dst = File(root, rf.path)
                    if (dst.isFile && dst.length() == rf.size) continue
                    val base = rf.path.substringAfterLast('/')
                    val src = pick(entries, m, rf)
                    if (src == null) missing += base
                    else if (!plan.containsKey(rf.path)) plan[rf.path] = src to rf.size
                }
                if (missing.isNotEmpty()) {
                    throw IOException("所选文件夹缺少文件：${missing.take(5).joinToString("、")}${if (missing.size > 5) " 等" else ""}（需要完整的 LTX-Video 模型及 T5/VAE 配套）")
                }
                val total = plan.values.sumOf { it.second }
                val need = total + 256L * 1024 * 1024
                val free = root.usableSpace
                if (free in 1 until need) throw IOException("存储空间不足：还需要 ${Format.bytes(total)}，当前剩余 ${Format.bytes(free)}")

                var done = 0L
                val buf = ByteArray(1 shl 20)
                for ((rel, pair) in plan) {
                    val (src, expected) = pair
                    if (src.size > 0 && src.size != expected) {
                        throw IOException("${src.name} 文件大小不符：期望 ${Format.bytes(expected)}，实际 ${Format.bytes(src.size)}")
                    }
                    val dst = File(root, rel).apply { parentFile?.mkdirs() }
                    if (dst.isFile && dst.length() == expected) continue
                    val part = File(dst.path + ".part").apply { delete() }
                    context.contentResolver.openInputStream(src.uri)?.use { ins ->
                        FileOutputStream(part).use { os ->
                            var copied = 0L
                            var last = 0L
                            while (true) {
                                coroutineContext.ensureActive()
                                val n = ins.read(buf)
                                if (n < 0) break
                                os.write(buf, 0, n)
                                copied += n
                                if (copied - last >= 8L * 1024 * 1024) {
                                    last = copied
                                    onProgress(((done + copied).toDouble() / total.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f), src.name)
                                }
                            }
                        }
                    } ?: throw IOException("无法读取 ${src.name}")
                    if (part.length() != expected) {
                        part.delete()
                        throw IOException("${src.name} 复制不完整（期望 ${Format.bytes(expected)}，实际 ${Format.bytes(part.length())}）")
                    }
                    if (dst.exists() && !dst.delete()) throw IOException("无法覆盖 ${dst.name}")
                    if (!part.renameTo(dst)) throw IOException("无法保存 ${dst.name}")
                    done += expected
                    onProgress((done.toDouble() / total.coerceAtLeast(1)).toFloat().coerceIn(0f, 1f), src.name)
                }

                for (m in targets) {
                    if (!ImageGenFiles.isDownloaded(root, m)) throw IOException("${m.name} 导入后校验未通过，请检查文件夹是否完整")
                }
                val names = targets.joinToString("、") { it.name }
                "已导入 $names 到 ${VideoStorage.displayDir(context)}"
            }
        }

    private fun scanTree(context: Context, tree: Uri): List<Entry> {
        val resolver = context.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val out = ArrayList<Entry>()
        fun walk(docId: String, prefix: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            resolver.query(
                children,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                    DocumentsContract.Document.COLUMN_SIZE,
                ),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2).orEmpty()
                    val size = if (c.isNull(3)) -1L else c.getLong(3)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < 5) walk(id, "$prefix$name/", depth + 1)
                    } else {
                        out += Entry(prefix + name, name, DocumentsContract.buildDocumentUriUsingTree(tree, id), size)
                    }
                }
            }
        }
        walk(rootId, "", 0)
        return out
    }

    private fun pick(entries: List<Entry>, model: ImageModel, rf: RemoteFile): Entry? {
        val base = rf.path.substringAfterLast('/')
        val candidates = entries.filter { it.name == base }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        fun score(e: Entry): Int {
            var s = 0
            if (model.id == VideoCatalog.LTX_V81_5S.id) {
                if (e.rel.contains("512x320") || e.rel.contains("121") || e.rel.contains("ltx-v81-5s")) s += 30
                if (e.rel.contains("ltx-v81-768")) s -= 30
            } else {
                if (e.rel.contains("768x512") || e.rel.contains("ltx-v81-768")) s += 30
                if (e.rel.contains("512x320") || e.rel.contains("ltx-v81-5s")) s -= 40
            }
            if (rf.path.startsWith("_shared/") && e.rel.contains("_shared")) s += 8
            s -= e.rel.count { it == '/' }
            return s
        }
        return candidates.maxByOrNull(::score)
    }
}
