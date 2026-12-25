package io.pagewise.reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.View
import android.widget.ImageView
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * 16-level Atkinson error-diffusion E-Ink cover pipeline (D1).
 *
 * - Scales source covers to target bucket dimensions (shelf 180x240, detail 360x480).
 * - Quantizes luminance to hardware 4-bit Carta levels (0x00, 0x11, ..., 0xFF) via
 *   Atkinson dithering (preserves edge crispness and pure whites better than Floyd-Steinberg).
 * - Caches dithered grayscale bitmaps in cacheDir/covers-eink16/ and a 24 MiB LruCache.
 * - Guards recycled ImageViews via view.tag == cacheKey and uses LIFO scheduling so visible
 *   covers on the newest page are never dropped under rapid page turns.
 * - Coalesces decoded bitmap commits onto a 16ms main-Looper batch frame so a full page
 *   repaints with one single REGAL refresh instead of N flashes.
 */
internal object NativeEinkCoverPipeline {
    private const val MEMORY_CACHE_BYTES = 24 * 1024 * 1024
    private const val BATCH_FRAME_MS = 16L
    private const val MAX_PENDING_TASKS = 96

    private val mainHandler = Handler(Looper.getMainLooper())
    private val queueLock = Any()
    private val pendingStack = ArrayDeque<CoverTask>()
    private val pendingKeys = LinkedHashMap<String, CoverTask>()
    private val workerPool =
        Executors.newFixedThreadPool(2) { r ->
            Thread(r, "pagewise-eink-cover").apply { isDaemon = true }
        }
    private val workersRunning = AtomicBoolean(false)
    private var activeWorkers = 0

    private val commitLock = Any()
    private val pendingCommits = ArrayList<CommitEntry>()
    private var commitScheduled = false
    private val pendingRepaintCallbacks = LinkedHashSet<() -> Unit>()

    private val memoryCache =
        object : LruCache<String, Bitmap>(MEMORY_CACHE_BYTES) {
            override fun sizeOf(
                key: String,
                value: Bitmap,
            ): Int = value.allocationByteCount.coerceAtLeast(1)
        }

    private data class CoverTask(
        val appContext: Context,
        val cacheKey: String,
        val sourcePath: String,
        val bookId: String,
        val bucketW: Int,
        val bucketH: Int,
        val targets: MutableList<TargetRef>,
        val onBatchSettled: (() -> Unit)?,
    )

    private data class TargetRef(
        val view: java.lang.ref.WeakReference<ImageView>,
        val fallback: java.lang.ref.WeakReference<View>?,
        val expectedKey: String,
    )

    private data class CommitEntry(
        val bitmap: Bitmap,
        val targets: List<TargetRef>,
        val onBatchSettled: (() -> Unit)?,
    )

    fun bindCover(
        view: ImageView,
        fallback: View?,
        bookId: String,
        coverPath: String,
        bucketWidthPx: Int,
        bucketHeightPx: Int,
        onBatchSettled: (() -> Unit)? = null,
    ) {
        val cleanPath = coverPath.trim()
        if (cleanPath.isEmpty()) {
            view.tag = null
            view.setImageDrawable(null)
            fallback?.visibility = View.VISIBLE
            return
        }
        val safeW = bucketWidthPx.coerceIn(64, 720)
        val safeH = bucketHeightPx.coerceIn(64, 960)
        val cacheKey = "$cleanPath#${safeW}x$safeH"
        view.tag = cacheKey

        val cached = memoryCache.get(cacheKey)
        if (cached != null && !cached.isRecycled) {
            view.setImageBitmap(cached)
            fallback?.visibility = View.GONE
            return
        }

        // Clear stale recycled image immediately while decoding the target cover.
        view.setImageDrawable(null)
        fallback?.visibility = View.VISIBLE

        val ref = TargetRef(java.lang.ref.WeakReference(view), fallback?.let { java.lang.ref.WeakReference(it) }, cacheKey)
        synchronized(queueLock) {
            val existing = pendingKeys[cacheKey]
            if (existing != null) {
                existing.targets.add(ref)
                // Promote to front (LIFO) for immediate visibility.
                pendingStack.remove(existing)
                pendingStack.addFirst(existing)
            } else {
                while (pendingStack.size >= MAX_PENDING_TASKS) {
                    val dropped = pendingStack.removeLast()
                    pendingKeys.remove(dropped.cacheKey)
                }
                val task =
                    CoverTask(
                        appContext = view.context.applicationContext,
                        cacheKey = cacheKey,
                        sourcePath = cleanPath,
                        bookId = sanitizeId(bookId),
                        bucketW = safeW,
                        bucketH = safeH,
                        targets = mutableListOf(ref),
                        onBatchSettled = onBatchSettled,
                    )
                pendingKeys[cacheKey] = task
                pendingStack.addFirst(task)
            }
            if (activeWorkers < 2) {
                activeWorkers++
                workersRunning.set(true)
                workerPool.execute(::drainLoop)
            }
        }
    }

    fun clearMemoryCache() {
        memoryCache.evictAll()
    }

    private fun drainLoop() {
        try {
            while (true) {
                val task =
                    synchronized(queueLock) {
                        val next = pendingStack.pollFirst()
                        if (next != null) {
                            pendingKeys.remove(next.cacheKey)
                            next
                        } else {
                            activeWorkers--
                            if (activeWorkers <= 0) workersRunning.set(false)
                            null
                        }
                    } ?: return

                // Skip decoding if every attached ImageView has already been recycled to another key.
                val hasLiveTarget =
                    task.targets.any { t ->
                        val v = t.view.get()
                        v != null && v.tag == t.expectedKey
                    }
                if (!hasLiveTarget) continue

                val bitmap = loadOrGenerateDithered(task) ?: continue
                memoryCache.put(task.cacheKey, bitmap)
                enqueueCommit(CommitEntry(bitmap, task.targets.toList(), task.onBatchSettled))
            }
        } catch (_: Throwable) {
            synchronized(queueLock) {
                activeWorkers = (activeWorkers - 1).coerceAtLeast(0)
                if (activeWorkers == 0) workersRunning.set(false)
            }
        }
    }

    private fun enqueueCommit(entry: CommitEntry) {
        synchronized(commitLock) {
            pendingCommits.add(entry)
            entry.onBatchSettled?.let { pendingRepaintCallbacks.add(it) }
            if (!commitScheduled) {
                commitScheduled = true
                mainHandler.postDelayed(::flushCommits, BATCH_FRAME_MS)
            }
        }
    }

    private fun flushCommits() {
        val batch: List<CommitEntry>
        val callbacks: List<() -> Unit>
        synchronized(commitLock) {
            batch = ArrayList(pendingCommits)
            pendingCommits.clear()
            callbacks = ArrayList(pendingRepaintCallbacks)
            pendingRepaintCallbacks.clear()
            commitScheduled = false
        }
        var appliedAny = false
        for (entry in batch) {
            if (entry.bitmap.isRecycled) continue
            for (target in entry.targets) {
                val img = target.view.get() ?: continue
                if (img.tag != target.expectedKey) continue
                img.setImageBitmap(entry.bitmap)
                target.fallback?.get()?.visibility = View.GONE
                appliedAny = true
            }
        }
        if (appliedAny) {
            for (cb in callbacks) {
                runCatching { cb() }
            }
        }
    }

    private fun sanitizeId(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9_-]"), "_")
        return if (cleaned.isEmpty()) "cover" else cleaned.take(64)
    }

    private fun cacheFile(task: CoverTask): File {
        val dir = File(task.appContext.cacheDir, "covers-eink16")
        if (!dir.isDirectory) dir.mkdirs()
        val sourceFile = File(task.sourcePath)
        val stamp = if (sourceFile.isFile) sourceFile.lastModified() else 0L
        return File(dir, "${task.bookId}-${task.bucketW}x${task.bucketH}-$stamp.png")
    }

    private fun loadOrGenerateDithered(task: CoverTask): Bitmap? {
        val diskFile = cacheFile(task)
        if (diskFile.isFile && diskFile.length() > 0L) {
            val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
            val cached = runCatching { BitmapFactory.decodeFile(diskFile.absolutePath, opts) }.getOrNull()
            if (cached != null) return cached
            runCatching { diskFile.delete() }
        }
        val sourceFile = File(task.sourcePath)
        if (!sourceFile.isFile) return null
        val decoded = decodeBounded(sourceFile, task.bucketW, task.bucketH) ?: return null
        val dithered =
            try {
                atkinsonDither16(decoded)
            } finally {
                if (decoded.isRecycled.not()) decoded.recycle()
            }
        // Persist derived cache atomically without blocking UI.
        runCatching {
            val tmp = File(diskFile.parentFile, "${diskFile.name}.tmp")
            FileOutputStream(tmp).use { out ->
                dithered.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            if (!tmp.renameTo(diskFile)) tmp.delete()
        }
        return dithered
    }

    private fun decodeBounded(
        file: File,
        targetW: Int,
        targetH: Int,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > targetW * 2 && bounds.outHeight / sample > targetH * 2) {
            sample *= 2
        }
        val opts =
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        val raw = runCatching { BitmapFactory.decodeFile(file.absolutePath, opts) }.getOrNull() ?: return null
        val scale = minOf(targetW.toFloat() / raw.width.coerceAtLeast(1), targetH.toFloat() / raw.height.coerceAtLeast(1))
        if (scale >= 0.99f) return raw
        val dstW = (raw.width * scale).roundToInt().coerceAtLeast(1)
        val dstH = (raw.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(raw, dstW, dstH, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    /**
     * Pure Atkinson error-diffusion quantization to 16 uniform Carta levels (0, 17, ..., 255).
     * Diffuses 6/8 (3/4) of quantization error to the 6 neighboring pixels, yielding crisp
     * editorial covers with minimal stipple noise in pure-white paper margins.
     */
    internal fun atkinsonDither16(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val count = w * h
        val pixels = IntArray(count)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val lum = FloatArray(count)
        for (i in 0 until count) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            lum[i] = 0.299f * r + 0.587f * g + 0.114f * b
        }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                val oldVal = lum[idx].coerceIn(0f, 255f)
                val qLevel = ((oldVal / 17f).roundToInt() * 17).coerceIn(0, 255)
                val err = (oldVal - qLevel) / 8f
                pixels[idx] = (0xFF shl 24) or (qLevel shl 16) or (qLevel shl 8) or qLevel
                if (x + 1 < w) lum[idx + 1] += err
                if (x + 2 < w) lum[idx + 2] += err
                if (y + 1 < h) {
                    val nextRow = idx + w
                    if (x > 0) lum[nextRow - 1] += err
                    lum[nextRow] += err
                    if (x + 1 < w) lum[nextRow + 1] += err
                }
                if (y + 2 < h) {
                    lum[idx + w + w] += err
                }
            }
        }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        out.setPixels(pixels, 0, w, 0, 0, w, h)
        return out
    }
}
