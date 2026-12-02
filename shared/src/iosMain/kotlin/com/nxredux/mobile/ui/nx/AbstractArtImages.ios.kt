package com.nxredux.mobile.ui.nx

import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.Options
import com.nxredux.mobile.storage.IosStoragePaths
import com.nxredux.mobile.ui.ABSTRACT_H
import com.nxredux.mobile.ui.ABSTRACT_SCHEME
import com.nxredux.mobile.ui.ABSTRACT_W
import com.nxredux.mobile.ui.AbstractPlan
import com.nxredux.mobile.ui.PICK_A_GAME_ART_KEY
import com.nxredux.mobile.ui.abstractAccentOf
import com.nxredux.mobile.ui.abstractAppArtOf
import com.nxredux.mobile.ui.abstractAppSeed
import com.nxredux.mobile.ui.abstractPlan
import com.nxredux.mobile.ui.abstractSeed
import com.nxredux.mobile.ui.abstractSeedOf
import com.nxredux.mobile.ui.accentArtPlan
import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.request.get
import io.ktor.client.statement.readRawBytes
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okio.FileSystem
import okio.Path.Companion.toPath
import org.jetbrains.skia.Color4f
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FilterTileMode
import org.jetbrains.skia.Gradient
import org.jetbrains.skia.Paint
import org.jetbrains.skia.RRect
import org.jetbrains.skia.Rect
import org.jetbrains.skia.Shader
import org.jetbrains.skia.Surface
import platform.Foundation.NSData
import platform.Foundation.dataWithBytes
import platform.Foundation.writeToFile

private const val RENDER_SCALE = 2
private const val ART_JPEG_QUALITY = 90
private const val ART_EXT = "jpg"

private val renderLocks = Array(16) { Mutex() }

private fun renderLockOf(path: String): Mutex {
    val idx = (path.hashCode() and 0x7FFFFFFF) % renderLocks.size
    return renderLocks[idx]
}

private fun hex(v: Int): String = (v.toLong() and 0xFFFFFFFFL).toString(16).padStart(8, '0')

private fun renderSize(): Pair<Int, Int> = (ABSTRACT_W * RENDER_SCALE).toInt() to (ABSTRACT_H * RENDER_SCALE).toInt()

private fun fileResult(path: String, mimeType: String = "image/jpeg"): FetchResult =
    SourceFetchResult(ImageSource(path.toPath(), FileSystem.SYSTEM), mimeType, DataSource.DISK)

private suspend fun cachedAbstractArt(path: String, draw: () -> ByteArray): FetchResult {
    if (IosStoragePaths.fileExists(path)) return fileResult(path)
    return renderLockOf(path).withLock {
        if (IosStoragePaths.fileExists(path)) return@withLock fileResult(path)
        IosStoragePaths.ensureParentDir(path)
        val bytes = draw()
        IosStoragePaths.writeBytesAtomically(path, bytes)
        fileResult(path)
    }
}

private fun renderAbstractJpeg(plan: AbstractPlan): ByteArray {
    val w = plan.w.toInt().coerceAtLeast(1)
    val h = plan.h.toInt().coerceAtLeast(1)
    val surface = Surface.makeRasterN32Premul(w, h)
    val canvas = surface.canvas
    val (x0, y0, x1, y1) = plan.groundLine()
    val colors = Array(plan.stops.size) { Color4f(plan.stops[it].argb()) }
    val positions = FloatArray(plan.stops.size) { it.toFloat() / (plan.stops.size - 1).coerceAtLeast(1) }
    val groundPaint = Paint().apply {
        isAntiAlias = true
        shader = Shader.makeLinearGradient(
            x0 = x0.toFloat(),
            y0 = y0.toFloat(),
            x1 = x1.toFloat(),
            y1 = y1.toFloat(),
            gradient = Gradient(Gradient.Colors(colors = colors, positions = positions, tileMode = FilterTileMode.CLAMP)),
        )
    }
    canvas.drawRect(Rect.makeWH(w.toFloat(), h.toFloat()), groundPaint)

    val shapePaint = Paint().apply { isAntiAlias = true }
    for (s in plan.shapes) {
        shapePaint.color = s.color.argb()
        canvas.save()
        canvas.translate(s.x.toFloat(), s.y.toFloat())
        canvas.rotate(s.rotation.toFloat())
        val hl = (s.length / 2).toFloat()
        val ht = (s.thickness / 2).toFloat()
        when (s.kind) {
            0 -> canvas.drawCircle(0f, 0f, s.radius.toFloat(), shapePaint)
            1 -> canvas.drawRRect(RRect.makeLTRB(-hl, -ht, hl, ht, s.corner.toFloat()), shapePaint)
            else -> canvas.drawRect(Rect.makeLTRB(-hl, -ht, hl, ht), shapePaint)
        }
        canvas.restore()
    }
    val image = surface.makeImageSnapshot()
    val data = image.encodeToData(EncodedImageFormat.JPEG, ART_JPEG_QUALITY)
        ?: error("abstract art: Skia JPEG encode failed")
    return data.bytes
}

private object IosAbstractArtFetcherFactory : Fetcher.Factory<Uri> {
    override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
        if (data.scheme != ABSTRACT_SCHEME) return null
        abstractAppArtOf(data.toString())?.let {
            val seed = abstractAppSeed(it.appId)
            return IosPlainArtFetcher(seed)
        }
        abstractAccentOf(data.toString())?.let { return IosAccentArtFetcher(it) }
        val seed = abstractSeedOf(data.toString()) ?: return null
        return IosPlainArtFetcher(seed)
    }
}

private class IosPlainArtFetcher(private val seed: Int) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val (w, h) = renderSize()
        val path = "${IosStoragePaths.cacheDir}/abstract/${hex(seed)}-${w}x$h.$ART_EXT"
        return cachedAbstractArt(path) {
            renderAbstractJpeg(abstractPlan(seed, w.toDouble(), h.toDouble()))
        }
    }
}

private class IosAccentArtFetcher(private val rgb: Int) : Fetcher {
    override suspend fun fetch(): FetchResult {
        val seed = abstractSeed(PICK_A_GAME_ART_KEY)
        val (w, h) = renderSize()
        val path = "${IosStoragePaths.cacheDir}/abstract/accent-dark2-${hex(seed)}-${hex(rgb).takeLast(6)}-${w}x$h.$ART_EXT"
        return cachedAbstractArt(path) {
            renderAbstractJpeg(accentArtPlan(seed, rgb, w.toDouble(), h.toDouble()))
        }
    }
}

private val artHttpClient by lazy { HttpClient(Darwin) }

private object IosHttpArtFetcherFactory : Fetcher.Factory<Uri> {
    override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
        val scheme = data.scheme?.lowercase()
        if (scheme != "http" && scheme != "https") return null
        return IosHttpArtFetcher(data.toString())
    }
}

private class IosHttpArtFetcher(private val url: String) : Fetcher {
    override suspend fun fetch(): FetchResult? {
        val key = IosStoragePaths.sha256Hex(url.encodeToByteArray())
        val cached = "${IosStoragePaths.cacheDir}/cloud-art/$key.png"
        if (IosStoragePaths.fileExists(cached) && IosStoragePaths.fileSize(cached) > 0L) {
            return fileResult(cached, "image/png")
        }
        return renderLockOf(cached).withLock {
            if (IosStoragePaths.fileExists(cached) && IosStoragePaths.fileSize(cached) > 0L) {
                return@withLock fileResult(cached, "image/png")
            }
            val bytes = runCatching {
                val resp = artHttpClient.get(url)
                if (resp.status.isSuccess()) resp.readRawBytes() else null
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: return@withLock null
            IosStoragePaths.ensureParentDir(cached)
            IosStoragePaths.writeBytesAtomically(cached, bytes)
            fileResult(cached, "image/png")
        }
    }
}

internal actual fun abstractArtFetcher(): Fetcher.Factory<Uri> = IosAbstractArtFetcherFactory

internal actual fun abstractArtKeyer(): Keyer<Uri>? = null

internal actual fun httpArtFetcher(): Fetcher.Factory<Uri>? = IosHttpArtFetcherFactory
