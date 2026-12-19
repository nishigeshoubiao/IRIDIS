package com.iris.localai.videogen

import android.content.Context
import com.iris.localai.data.ModelDirs
import com.iris.localai.data.ModelStorage
import com.iris.localai.imagegen.ImageGenFiles
import com.iris.localai.imagegen.ImageModel
import java.io.File

/**
 * 3.7.17：视频模型目录改到和生图/语言模型同一套公共目录规则：
 * 有全部文件访问（或工作区位置设为下载）时写入 `Download/IRIDIS/models/videogen`，
 * 否则回落到 `Android/data/<pkg>/files/models/videogen`。
 * 旧版 3.7.16 及以前的 `.../files/videogen` 会在首次打开视频页时自动迁移。
 */
object VideoStorage {
    const val MODELS_SUB = "${ModelDirs.SUB}/videogen"
    private const val DIR_NAME = "videogen"

    /** 应用私有回退目录：Android/data/<pkg>/files/models/videogen。 */
    fun privateDir(context: Context): File =
        File(context.getExternalFilesDir(ModelDirs.SUB) ?: File(context.filesDir, ModelDirs.SUB), DIR_NAME)

    fun location(context: Context): ModelDirs.Location =
        ModelStorage.location(privateDir(context), MODELS_SUB)

    /** 所有可能存放视频模型的根目录（公共优先，私有兜底）。 */
    fun roots(context: Context): List<File> = location(context).listDirs

    /** 某个模型完整所在的根目录；没下载完整返回 null。 */
    fun rootForModel(context: Context, model: ImageModel): File? =
        roots(context).firstOrNull { ImageGenFiles.isDownloaded(it, model) }

    /** 新下载写到这里：已有该模型文件夹（含未完成的 `.part`）的根优先，否则用当前可写目录（公共目录优先）。 */
    fun downloadRoot(context: Context, model: ImageModel): File {
        val loc = location(context)
        return loc.listDirs.firstOrNull { ImageGenFiles.modelDir(it, model).exists() } ?: loc.dir
    }

    fun displayDir(context: Context): String {
        val loc = location(context)
        return if (loc.shared) "Download/IRIDIS/models/videogen" else "Android/data/${context.packageName}/files/models/videogen"
    }

    /** 3.7.16 以前的视频目录（Android/data/<pkg>/files/videogen）。 */
    private fun legacyDirs(context: Context): List<File> = listOfNotNull(
        runCatching { context.getExternalFilesDir(null) }.getOrNull()?.let { File(it, DIR_NAME) },
        File(context.filesDir, DIR_NAME),
    ).distinctBy { it.absolutePath }

    /**
     * 把旧目录里已经下载/未下完的视频模型自动搬到新目录（公共目录可用时搬进公共目录）。
     * 返回是否实际移动了内容。同卷优先 rename（瞬时）；跨卷用复制校验后删源。
     */
    @Synchronized
    fun migrateLegacy(context: Context): Boolean {
        val loc = location(context)
        val dst = loc.dir
        var moved = false
        runCatching { dst.mkdirs() }
        val sources = ArrayList<File>()
        sources += legacyDirs(context)
        if (loc.shared) sources += privateDir(context)
        for (src in sources.distinctBy { it.absolutePath }) {
            if (!src.isDirectory) continue
            if (runCatching { src.canonicalPath == dst.canonicalPath }.getOrDefault(false)) continue
            moved = moveContents(src, dst) || moved
        }
        return moved
    }

    private fun moveContents(src: File, dst: File): Boolean {
        var moved = false
        runCatching { dst.mkdirs() }
        for (child in src.listFiles().orEmpty()) {
            val target = File(dst, child.name)
            when {
                !target.exists() -> {
                    runCatching { ModelDirs.moveEntry(child, dst) }.onSuccess { moved = true }
                }
                child.isDirectory && target.isDirectory -> {
                    if (moveContents(child, target)) moved = true
                }
                child.isFile && target.isFile -> {
                    // 目标已完整则删旧；目标比旧文件小（未下完）则用旧文件替换
                    if (target.length() == child.length()) {
                        if (child.delete()) moved = true
                    } else if (target.length() < child.length()) {
                        if (target.delete()) runCatching { ModelDirs.moveEntry(child, dst) }.onSuccess { moved = true }
                    }
                }
            }
        }
        if (src.list().isNullOrEmpty()) src.delete()
        return moved
    }
}
