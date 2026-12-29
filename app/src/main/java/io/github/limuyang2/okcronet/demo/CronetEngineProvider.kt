package io.github.limuyang2.okcronet.demo

import android.content.Context
import org.chromium.net.CronetEngine
import java.io.File

/** Process-wide CronetEngine singleton, matching Cronet's single-instance guideline. */
object CronetEngineProvider {

    @Volatile
    private var instance: CronetEngine? = null

    fun get(context: Context): CronetEngine {
        return instance ?: synchronized(this) {
            instance ?: buildEngine(context.applicationContext).also { instance = it }
        }
    }

    private fun buildEngine(appContext: Context): CronetEngine {
        val cacheBase = appContext.externalCacheDir ?: appContext.cacheDir
        val httpCacheDir = File(cacheBase, "http").apply {
            if (!exists()) mkdirs()
        }

        return CronetEngine.Builder(appContext)
            .setStoragePath(httpCacheDir.absolutePath)
            .enableHttpCache(CronetEngine.Builder.HTTP_CACHE_DISK, 10L * 1024 * 1024)
            .enableHttp2(true)
            .enableQuic(true)
            .enableBrotli(true)
            .build()
    }
}
