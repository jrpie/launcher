package de.jrpie.android.launcher.apps

import android.app.ActivityManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.util.LruCache
import android.util.Log
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.createBitmap
import de.jrpie.android.launcher.R
import de.jrpie.android.launcher.preferences.LauncherPreferences
import java.util.concurrent.atomic.AtomicInteger

object IconCache{
    private var ICON_SIZE: Int = 0
    private const val CACHE_PERCENT = 10
    private lateinit var cache: LruCache<String, Bitmap>

    // TODO: temporary statistics, remove once the disk cache is evaluated
    private val memoryHits = AtomicInteger()
    private val diskHits = AtomicInteger()
    private val misses = AtomicInteger()

    private fun logStats(event: String) {
        Log.d(
            "IconCache",
            "$event: memory hits=${memoryHits.get()} disk hits=${diskHits.get()} misses=${misses.get()}"
        )
    }

    fun initialize(context: Context){
        ICON_SIZE = context.resources.getDimensionPixelSize(R.dimen.app_icon_side)
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager

        val memoryClassBytes =
            activityManager.memoryClass * 1024L * 1024L

        val cacheBytes =
            memoryClassBytes * CACHE_PERCENT / 100

        cache = object : LruCache<String, Bitmap>(cacheBytes.toInt()) {
            override fun sizeOf(key: String, value: Bitmap): Int {
                return value.allocationByteCount
            }
        }

        Log.d(
            "IconCache",
            "Initialized: max=${cache.maxSize() / 1024f / 1024f} MB"
        )

        DiskCache.initialize(context, ICON_SIZE)
    }

    fun key(appInfo: AppInfo): String {
        // '@' cannot occur in package or class names, so a package prefix match is safe
        return "${appInfo.packageName}@${appInfo.user}@${appInfo.activityName}"
    }

    fun getIcon(context: Context, appInfo: AppInfo): Drawable {
        val key = key(appInfo)

        cache.get(key)?.let {
            if (memoryHits.incrementAndGet() % 100 == 0) logStats("memory hit")
            return it.toDrawable(context.resources)
        }

        val useDisk = LauncherPreferences.apps().iconDiskCache()
        if (useDisk) {
            DiskCache.get(key, appInfo)?.let {
                diskHits.incrementAndGet()
                logStats("disk hit $key")
                cache.put(key, it)
                return it.toDrawable(context.resources)
            }
        }

        misses.incrementAndGet()
        logStats("miss $key")
        val icon = loadIcon(context, appInfo)
        if (icon != null) {
            cache.put(key, icon)
            if (useDisk) {
                DiskCache.requestRebuild(appInfo)
            }
            return icon.toDrawable(context.resources)
        }

        return Color.TRANSPARENT.toDrawable()
    }

    fun invalidate(packageName: String) {
        val prefix = "$packageName@"
        cache.snapshot().keys.filter { it.startsWith(prefix) }.forEach { cache.remove(it) }
        DiskCache.invalidate(packageName)
    }

    internal fun loadIcon(context: Context, appInfo: AppInfo): Bitmap? {
        return fetchIcon(context, appInfo)?.let { processIconSize(it) }
    }

    private fun fetchIcon(
        context: Context,
        appInfo: AppInfo
    ): Drawable? {
        val activityInfo = appInfo.getLauncherActivityInfo(context)
        return activityInfo?.getBadgedIcon(0)
    }

    private fun processIconSize(
        icon: Drawable
    ): Bitmap {
        val bitmap = if (icon is BitmapDrawable) {
            icon.bitmap
        } else {
            val bmp = createBitmap(
                icon.intrinsicWidth.coerceAtLeast(1),
                icon.intrinsicHeight.coerceAtLeast(1)
            )

            val canvas = Canvas(bmp)
            icon.setBounds(0, 0, canvas.width, canvas.height)
            icon.draw(canvas)

            bmp
        }

        return Bitmap.createScaledBitmap(
            bitmap,
            ICON_SIZE,
            ICON_SIZE,
            true
        )
    }

}