package com.iris.localai.videogen

import android.content.Context
import com.iris.localai.IrisApp
import com.iris.localai.imagegen.ImageGenDownloader

/** 3.7.15：App 级视频模型下载器（复用生图下载器的断点续传、换源与进度流）。 */
object VideoGenDownloads {
    @Volatile private var downloader: ImageGenDownloader? = null

    fun get(context: Context): ImageGenDownloader {
        val app = context.applicationContext as IrisApp
        return downloader ?: synchronized(this) {
            downloader ?: ImageGenDownloader(app.container.scope).also { downloader = it }
        }
    }
}
