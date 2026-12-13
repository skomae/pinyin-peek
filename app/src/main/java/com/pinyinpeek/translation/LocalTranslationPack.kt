package com.pinyinpeek.translation

import android.content.Context
import android.content.res.AssetManager
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The ML Kit en↔zh translation pack, carried in the APK when the build had a copy of it,
 * and copied into the directory ML Kit reads on first launch.
 *
 * ML Kit's translate library has no bundled-model mode of its own — `com.google.mlkit:translate`
 * only knows [com.google.mlkit.nl.translate.TranslateRemoteModel], which it downloads into
 * `no_backup/com.google.mlkit.translate.models/en_zh/` (`ModelFileHelper.getModelDirUnsafe`
 * in `com.google.mlkit:common` builds that path from `getNoBackupFilesDir()`). On a phone
 * with no route to Google the download never finishes, so the pack travels in the APK and
 * this class puts it exactly where ML Kit expects it, as the app's own uid, before the first
 * translate call. ML Kit logs `Load: No checksum` for files it did not download and loads
 * them anyway, which is the whole trick.
 *
 * `no_backup` is right: it is what ML Kit itself uses, it survives app updates and is
 * cleared on uninstall, which is exactly the lifetime we want.
 */
object LocalTranslationPack {

    private const val TAG = "PinyinPeek"
    private const val LOG = "models:"

    /** Where the pack lands in `assets/` (the `en_zh` directory holds both directions). */
    private const val ASSET_ROOT = "mlkit-models/en_zh"

    /** ML Kit's own directory for remote packs, relative to `no_backup/`. */
    private const val MLKIT_DIR = "com.google.mlkit.translate.models"
    private const val PAIR = "en_zh"

    /** A pack without this file is not usable, so it is the presence test. */
    const val SENTINEL = "merged_dict_en_zh_25_both.bin"

    /** Written last, inside the pack directory: its presence means "a complete copy". */
    private const val MARKER = ".pinyinpeek-asset-seed"

    private val mutex = Mutex()

    /** The directory ML Kit reads the pack from. */
    fun packDir(context: Context) = File(File(context.noBackupFilesDir, MLKIT_DIR), PAIR)

    /** True when this app put the pack here, out of the APK, rather than ML Kit downloading it. */
    fun isSeeded(context: Context): Boolean = File(packDir(context), MARKER).isFile

    /** True when a complete pack is already in place. Two `stat`s, so it is free to call often. */
    fun isInstalled(context: Context): Boolean {
        val dir = packDir(context)
        return File(dir, MARKER).isFile && File(dir, SENTINEL).isFile
    }

    /** Whether this build carries the pack at all. */
    fun isBundled(context: Context): Boolean = hasAssets(context.assets)

    /**
     * Makes sure the pack is on disk, copying it out of the APK when it is not.
     * Idempotent: after the first successful run it only stats the marker.
     *
     * @return true when the pack under ML Kit's directory came from this build's assets.
     */
    suspend fun ensure(context: Context): Boolean = withContext(Dispatchers.IO) {
        if (isInstalled(context)) {
            Log.d(TAG, "$LOG pack present (asset seed marker), skipping copy")
            return@withContext true
        }
        mutex.withLock {
            // Another caller (or the worker) may have finished while we waited.
            if (isInstalled(context)) return@withContext true
            seed(context)
        }
    }

    private fun seed(context: Context): Boolean {
        val start = SystemClock.elapsedRealtime()
        val assets = context.assets
        if (!hasAssets(assets)) {
            Log.d(TAG, "$LOG no bundled translate pack in this build (assets/$ASSET_ROOT missing)")
            return false
        }
        val root = File(context.noBackupFilesDir, MLKIT_DIR)
        val target = File(root, PAIR)
        // Seed into a sibling temp dir on the same filesystem, then rename: a half
        // written pack is never visible to ML Kit under the real name, even if the
        // process dies mid-copy.
        val temp = File(root, "$PAIR.seeding")
        val old = File(root, "$PAIR.old")
        temp.deleteRecursively()
        Log.d(TAG, "$LOG seeding translate pack from assets -> ${target.absolutePath}")

        var files = 0
        var bytes = 0L
        try {
            root.mkdirs()
            temp.mkdirs()
            val copied = copyTree(assets, ASSET_ROOT, temp)
            files = copied.first
            bytes = copied.second
            if (!File(temp, SENTINEL).isFile) {
                Log.e(TAG, "$LOG seeded copy is missing $SENTINEL, discarding")
                temp.deleteRecursively()
                return false
            }
            // Last write in the temp tree: the marker that makes `isInstalled` true.
            File(temp, MARKER).writeText(
                "source=assets/$ASSET_ROOT\nfiles=$files\nbytes=$bytes\n" +
                    "seeded_at=${System.currentTimeMillis()}\n"
            )
            // Swap in. ML Kit leaves an `en_zh` directory behind when a download is
            // interrupted, so move that aside rather than rename over it.
            if (target.exists()) {
                old.deleteRecursively()
                if (!target.renameTo(old)) {
                    Log.w(TAG, "$LOG could not move the incomplete pack aside, removing it")
                    target.deleteRecursively()
                }
            }
            if (!temp.renameTo(target)) {
                Log.e(TAG, "$LOG rename ${temp.name} -> ${target.name} failed")
                temp.deleteRecursively()
                return false
            }
            old.deleteRecursively()
        } catch (e: Exception) {
            Log.e(TAG, "$LOG seeding failed after $files files", e)
            temp.deleteRecursively()
            return false
        }

        Log.d(TAG, "$LOG seeded $files files, $bytes bytes in ${SystemClock.elapsedRealtime() - start}ms -> ${target.absolutePath}")
        return true
    }

    /** Whether this build actually carries the pack. */
    private fun hasAssets(assets: AssetManager): Boolean = try {
        assets.list(ASSET_ROOT)?.isNotEmpty() == true
    } catch (e: Exception) {
        Log.w(TAG, "$LOG cannot list assets/$ASSET_ROOT: ${e.message}")
        false
    }

    /** Recursively copies an asset directory; returns (files copied, bytes copied). */
    private fun copyTree(assets: AssetManager, assetDir: String, outDir: File): Pair<Int, Long> {
        var files = 0
        var bytes = 0L
        val names = assets.list(assetDir) ?: return files to bytes
        for (name in names) {
            val assetPath = "$assetDir/$name"
            val children = assets.list(assetPath) ?: emptyArray()
            val out = File(outDir, name)
            if (children.isNotEmpty()) {
                out.mkdirs()
                val sub = copyTree(assets, assetPath, out)
                files += sub.first
                bytes += sub.second
            } else {
                out.parentFile?.mkdirs()
                assets.open(assetPath).use { input ->
                    out.outputStream().use { output ->
                        bytes += input.copyTo(output, DEFAULT_BUFFER_SIZE)
                        files++
                    }
                }
            }
        }
        return files to bytes
    }
}
