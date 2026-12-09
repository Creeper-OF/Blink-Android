package com.creeperof.blink

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.creeperof.blink.data.MediaThumbnailFetcher
import com.creeperof.blink.data.RemoteMediaThumbnailFetcher
import com.creeperof.blink.protocol.LanNetworkUtils

class BlinkApplication : Application(), ImageLoaderFactory {
    override fun onCreate() {
        super.onCreate()
        LanNetworkUtils.init(this)
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.25)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory(cacheDir.resolve("blink_thumb_cache"))
                    .maxSizeBytes(200L * 1024L * 1024L)
                    .build()
            }
            .components {
                add(RemoteMediaThumbnailFetcher.Factory(this@BlinkApplication))
                add(MediaThumbnailFetcher.Factory(this@BlinkApplication))
                add(VideoFrameDecoder.Factory())
            }
            .allowRgb565(true)
            .allowHardware(true)
            .respectCacheHeaders(false)
            .crossfade(120)
            .build()
    }
}
