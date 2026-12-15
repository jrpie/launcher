package de.jrpie.android.launcher.apps

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.util.Log
import de.jrpie.android.launcher.preferences.LauncherPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Stores processed icons as png files in `cacheDir/icons/v<version>-<size>/`.
 *
 * A small `index` file maps each cached key to the `lastUpdateTime` of its package,
 * so icons of packages updated while the launcher was not running are detected.
 *
 * Misses never write directly; they queue the app and start a single background
 * rebuild which (re)creates missing or outdated entries.
 */
object DiskCache {
    private const val LOG_TAG = "DiskCache"
    private const val VERSION = 1
    private const val INDEX_FILE = "index"
    private const val ICON_EXTENSION = ".png"

    private lateinit var root: File
    private lateinit var dir: File
    private lateinit var appContext: Context

    private val index = ConcurrentHashMap<String, Long>()
    // ConcurrentHashMap.newKeySet() requires API 24
    private val pending: MutableSet<AppInfo> = Collections.newSetFromMap(ConcurrentHashMap())
    private val running = AtomicBoolean(false)

    fun initialize(context: Context, iconSize: Int) {
        appContext = context.applicationContext
        root = File(context.cacheDir, "icons")
        dir = File(root, "v$VERSION-$iconSize")
        dir.mkdirs()

        // icon size or cache format changed: old entries are useless
        root.listFiles()?.filter { it != dir }?.forEach { it.deleteRecursively() }

        File(dir, INDEX_FILE).takeIf { it.exists() }?.forEachLine { line ->
            val parts = line.split('\t')
            val ts = parts.getOrNull(1)?.toLongOrNull() ?: return@forEachLine
            index[parts[0]] = ts
        }
    }

    fun get(key: String, appInfo: AppInfo): Bitmap? {
        val ts = index[key] ?: return null
        if (ts != lastUpdateTime(appInfo.packageName)) return null
        return BitmapFactory.decodeFile(iconFile(key).path)
    }

    fun requestRebuild(appInfo: AppInfo) {
        pending.add(appInfo)
        if (running.compareAndSet(false, true)) {
            CoroutineScope(Dispatchers.IO).launch { rebuild() }
        }
    }

    fun invalidate(packageName: String) {
        val prefix = "$packageName@"
        index.keys.filter { it.startsWith(prefix) }.forEach { remove(it) }
    }

    fun clear() {
        pending.clear()
        index.clear()
        CoroutineScope(Dispatchers.IO).launch {
            root.deleteRecursively()
        }
    }

    private fun rebuild() {
        try {
            dir.mkdirs()

            // prune entries of uninstalled packages
            index.keys.filter { lastUpdateTime(it.substringBefore('@')) == null }
                .forEach { remove(it) }

            // stop early if the disk cache was disabled in the meantime
            while (pending.isNotEmpty() && LauncherPreferences.apps().iconDiskCache()) {
                val app = pending.first()
                pending.remove(app)
                val key = IconCache.key(app)
                if (get(key, app) != null) continue

                val ts = lastUpdateTime(app.packageName) ?: continue
                val icon = IconCache.loadIcon(appContext, app) ?: continue
                val tmp = File(dir, "${iconFile(key).name}.tmp")
                tmp.outputStream().use { icon.compress(Bitmap.CompressFormat.PNG, 100, it) }
                if (tmp.renameTo(iconFile(key))) {
                    index[key] = ts
                }
            }

            val tmp = File(dir, "$INDEX_FILE.tmp")
            tmp.writeText(index.entries.joinToString("") { "${it.key}\t${it.value}\n" })
            tmp.renameTo(File(dir, INDEX_FILE))
        } catch (e: Exception) {
            // Intentionally broad: besides IOException, loading icons can throw
            // SecurityException, DeadSystemException, BadParcelableException, ...
            // An exception escaping this coroutine would crash the launcher
            // (see the uncaught exception handler in Application.onCreate).
            Log.w(LOG_TAG, "rebuilding icon cache failed", e)
            pending.clear()
        } finally {
            running.set(false)
        }
        // a miss may have been queued after the loop finished but before running was reset
        if (pending.isNotEmpty() && running.compareAndSet(false, true)) {
            rebuild()
        }
    }

    private fun remove(key: String) {
        index.remove(key)
        iconFile(key).delete()
    }

    private fun iconFile(key: String) = File(dir, "$key$ICON_EXTENSION")

    private fun lastUpdateTime(packageName: String): Long? {
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            PackageManager.MATCH_UNINSTALLED_PACKAGES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_UNINSTALLED_PACKAGES
        }
        return try {
            appContext.packageManager.getPackageInfo(packageName, flags).lastUpdateTime
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
    }
}
