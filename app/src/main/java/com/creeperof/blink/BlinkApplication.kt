package com.creeperof.blink

import android.app.Application
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.decode.VideoFrameDecoder
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.creeperof.blink.data.CacheManager
import com.creeperof.blink.data.MediaThumbnailFetcher
import com.creeperof.blink.data.RemoteMediaThumbnailFetcher
import com.creeperof.blink.protocol.BlinkWebDavClient
import com.creeperof.blink.protocol.LanNetworkUtils
import com.creeperof.blink.service.BlinkResidentService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BlinkApplication : Application(), ImageLoaderFactory {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        LanNetworkUtils.init(this)
        runCatching {
            BlinkResidentService.restoreSavedBackgroundServices(this, fromBoot = false)
        }
        appScope.launch {
            runCatching { CacheManager.cleanupStartupOrphansAndEnforceLru(this@BlinkApplication) }
        }
    }

    override fun newImageLoader(): ImageLoader {
        return ImageLoader.Builder(this)
            .okHttpClient { BlinkWebDavClient.sharedLanHttpClient }
            .memoryCache {
                MemoryCache.Builder(this)
                    .maxSizePercent(0.28)
                    .build()
            }
            .diskCache {
                // Keep a compact 48 MB Coil source cache while custom remote/video fetchers store
                // deduplicated WebP thumbnails directly under CacheManager's 256 MB LRU budget.
                DiskCache.Builder()
                    .directory(cacheDir.resolve("blink_thumb_cache"))
                    .maxSizeBytes(48L * 1024L * 1024L)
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
            .crossfade(100)
            .build()
    }
}
