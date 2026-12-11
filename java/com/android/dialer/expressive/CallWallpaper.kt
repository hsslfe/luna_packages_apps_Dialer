/*
 * SPDX-License-Identifier: Apache-2.0
 */
package com.android.dialer.expressive

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.AtomicFile
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.preference.PreferenceManager
import com.android.dialer.R
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val MODE = "call_wallpaper_mode"
private const val SOURCE = "call_wallpaper_source"
private const val BLUR = "call_wallpaper_blur"
private const val DIM = "call_wallpaper_dim"
private const val REVISION = "call_wallpaper_revision"
private const val MAX_SIZE = 1920

private fun prefix(answering: Boolean) = if (answering) "call_wallpaper_answer_" else "call_wallpaper_incall_"
private fun screenKey(answering: Boolean, legacyKey: String) = prefix(answering) + legacyKey.removePrefix("call_wallpaper_")

private val builtInWallpapers = intArrayOf(
    R.drawable.caller_fallback_img1, R.drawable.caller_fallback_img2,
    R.drawable.caller_fallback_img4, R.drawable.caller_fallback_img5,
    R.drawable.caller_fallback_img6, R.drawable.caller_fallback_img7
)

private fun galleryFile(context: Context, answering: Boolean) =
    AtomicFile(File(context.filesDir, prefix(answering) + "gallery.jpg"))

private fun legacyGalleryFile(context: Context) = AtomicFile(File(context.filesDir, "call_wallpaper.jpg"))

private fun decode(source: ImageDecoder.Source, maxSize: Int): Bitmap =
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        val scale = minOf(1f, maxSize.toFloat() / maxOf(info.size.width, info.size.height))
        decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1),
            (info.size.height * scale).toInt().coerceAtLeast(1))
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
    }

/** Store one bounded, private copy. A cancelled or unsuccessful picker never changes the source. */
object CallWallpaperStore {
    /** Preserve any previous shared choices when upgrading to independent screens. */
    @JvmStatic
    fun migratePreferences(prefs: SharedPreferences) {
        val edit = prefs.edit()
        for (answering in listOf(true, false)) {
            for (key in listOf(MODE, SOURCE)) {
                val target = screenKey(answering, key)
                if (!prefs.contains(target) && prefs.contains(key))
                    edit.putString(target, prefs.getString(key, if (key == MODE) "default" else "0"))
            }
            for (key in listOf(BLUR, DIM)) {
                val target = screenKey(answering, key)
                if (!prefs.contains(target) && prefs.contains(key))
                    edit.putInt(target, prefs.getInt(key, if (key == BLUR) 0 else 30))
            }
        }
        edit.apply()
    }

    @JvmStatic
    fun importGallery(fragment: Fragment, uri: Uri, answering: Boolean, finished: Runnable) {
        val context = fragment.requireContext().applicationContext
        fragment.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val bitmap = decode(ImageDecoder.createSource(context.contentResolver, uri), MAX_SIZE)
                    try {
                        val file = galleryFile(context, answering)
                        val stream = file.startWrite()
                        try {
                            check(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, stream))
                            file.finishWrite(stream)
                        } catch (error: Exception) {
                            file.failWrite(stream)
                            throw error
                        }
                        val preferences = PreferenceManager.getDefaultSharedPreferences(context)
                        val revisionKey = screenKey(answering, REVISION)
                        preferences.edit().putString(screenKey(answering, SOURCE), "gallery")
                            .putLong(revisionKey, preferences.getLong(revisionKey, 0L) + 1L).apply()
                    } finally {
                        bitmap.recycle()
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                Toast.makeText(context, R.string.call_wallpaper_import_failed, Toast.LENGTH_LONG).show()
            } finally {
                finished.run()
            }
        }
    }
}

private data class WallpaperConfig(
    val custom: Boolean, val source: String, val blur: Int, val dim: Int, val revision: Long,
    val defaultShading: Boolean
)

private fun readConfig(prefs: SharedPreferences, answering: Boolean) = WallpaperConfig(
    prefs.getString(screenKey(answering, MODE), prefs.getString(MODE, "default")) == "custom",
    prefs.getString(screenKey(answering, SOURCE), prefs.getString(SOURCE, "0")) ?: "0",
    prefs.getInt(screenKey(answering, BLUR), prefs.getInt(BLUR, 0)).coerceIn(0, 100),
    prefs.getInt(screenKey(answering, DIM), prefs.getInt(DIM, 30)).coerceIn(0, 100),
    prefs.getLong(screenKey(answering, REVISION), 0L),
    prefs.getBoolean(prefix(answering) + "default_shading", false)
)

private data class WallpaperImage(val bitmap: ImageBitmap, val luminance: Float)

private fun loadBuiltIn(context: Context, index: Int, maxSize: Int): Bitmap =
    decode(ImageDecoder.createSource(context.resources,
        builtInWallpapers.getOrElse(index) { builtInWallpapers[0] }), maxSize)

private fun readWallpaper(context: Context, source: String, answering: Boolean, revision: Long): WallpaperImage? {
    val bitmap = try {
        if (source == "gallery") {
            // The shared legacy image is read-only fallback until this screen is replaced.
            val file = if (revision == 0L) legacyGalleryFile(context) else galleryFile(context, answering)
            file.openRead().use { BitmapFactory.decodeStream(it) }
                ?: loadBuiltIn(context, 0, MAX_SIZE)
        } else loadBuiltIn(context, source.toIntOrNull() ?: 0, MAX_SIZE)
    } catch (_: Exception) {
        try { loadBuiltIn(context, 0, MAX_SIZE) } catch (_: Exception) { return null }
    }
    // Sample the image once off the UI thread, not on timer ticks or recomposition.
    var luminance = 0f
    for (y in 1..5) for (x in 1..5) {
        luminance += Color(bitmap.getPixel(
            (bitmap.width * x / 6).coerceAtMost(bitmap.width - 1),
            (bitmap.height * y / 6).coerceAtMost(bitmap.height - 1))).luminance()
    }
    return WallpaperImage(bitmap.asImageBitmap(), luminance / 25f)
}

internal data class CallWallpaperState(
    val custom: Boolean, val image: ImageBitmap?, val blur: Int, val dim: Int,
    val defaultShading: Boolean, val foreground: Color
)

@Composable
internal fun rememberCallWallpaper(answering: Boolean): CallWallpaperState {
    val context = LocalContext.current.applicationContext
    val prefs = remember(context) { PreferenceManager.getDefaultSharedPreferences(context) }
    var config by remember(prefs, answering) { mutableStateOf(readConfig(prefs, answering)) }
    DisposableEffect(prefs, answering) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key.startsWith(prefix(answering)))
                config = readConfig(prefs, answering)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        config = readConfig(prefs, answering)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val custom = config.custom
    val source = config.source
    val revision = config.revision
    var image by remember(context, answering, custom, source, revision) { mutableStateOf<WallpaperImage?>(null) }
    LaunchedEffect(context, answering, custom, source, revision) {
        if (custom) image = withContext(Dispatchers.IO) { readWallpaper(context, source, answering, revision) }
    }
    val remaining = 1f - config.dim / 100f
    val foreground = image?.let {
        if (it.luminance * remaining * remaining > .179f) Color.Black else Color.White
    } ?: MaterialTheme.colorScheme.onSurface
    return CallWallpaperState(custom, image?.bitmap, config.blur, config.dim, config.defaultShading, foreground)
}

@Composable
internal fun CustomCallWallpaper(state: CallWallpaperState, modifier: Modifier = Modifier) {
    if (state.defaultShading) {
        if (state.image != null) CallerPortrait(state.image, modifier)
        else Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow))
        return
    }
    val radius = with(LocalDensity.current) { (48.dp * (state.blur / 100f)).toPx() }
    val effect = remember(radius) { if (radius > 0f) BlurEffect(radius, radius, TileMode.Clamp) else null }
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow)) {
        state.image?.let { image ->
            Image(image, contentDescription = null, contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().graphicsLayer { renderEffect = effect })
        }
        if (state.image != null && state.dim > 0) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = state.dim / 100f)))
    }
}

@Composable
internal fun CallWallpaperThumbnail(index: Int, modifier: Modifier = Modifier) {
    val context = LocalContext.current.applicationContext
    val image by produceState<ImageBitmap?>(null, context, index) {
        value = withContext(Dispatchers.IO) {
            try { loadBuiltIn(context, index, 240).asImageBitmap() } catch (_: Exception) { null }
        }
    }
    Box(modifier.clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh)) {
        image?.let { Image(it, contentDescription = null, modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop) }
    }
}
