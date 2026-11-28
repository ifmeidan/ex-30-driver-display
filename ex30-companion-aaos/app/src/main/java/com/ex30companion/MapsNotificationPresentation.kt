package com.ex30companion

import android.app.Notification
import android.content.ContentResolver
import android.content.Context
import android.content.res.Resources
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.Icon
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.car.app.notification.CarAppExtender
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlin.math.roundToInt

/** Captures a portable presentation for the in-memory navigation bridge. */
internal object MapsNotificationPresentation {
    fun capture(context: Context, notification: Notification): String {
        val content = DisplayContent(context)
        try {
            content.read(notification)
        } catch (_: RuntimeException) {
            // Malformed extras or custom RemoteViews may contain Android objects that cannot
            // be unparcelled here. Keep any fields already read and never log their contents.
            content.json.put("truncated", true)
        }
        return content.json.toString()
    }
}

private const val MAX_PRESENTATION = 175 * 1024
private const val MAX_TEXT_BYTES = 40 * 1024
private const val MAX_EXTRAS_BYTES = 16 * 1024
private const val MAX_TEXT_LENGTH = 1024
private const val MAX_ITEMS = 16
private const val MAX_IMAGES = 12
private const val MAX_DIMENSION = 128

@Suppress("DEPRECATION")
private class DisplayContent(private val context: Context) {
    val json = JSONObject()
    private var truncated = false
    // Maintain the full serialized text budget, including spaces, quotes and UTF-8 escaping.
    private var encodedSize = 2
    private val pictures = JSONArray()
    private val remoteTexts = linkedSetOf<String>()
    private val descriptions = linkedSetOf<String>()
    private val viewPictures = mutableListOf<ViewPicture>()

    private data class ViewPicture(val name: String?, val drawable: Drawable, val maneuver: Boolean)

    private inline fun <T> readOptional(field: () -> T): T? = try {
        field()
    } catch (_: RuntimeException) {
        truncated = true
        null
    }

    fun read(n: Notification) {
        val extras = n.extras ?: Bundle.EMPTY
        val car = readOptional {
            if (CarAppExtender.isExtended(n)) CarAppExtender(n) else null
        }
        collectViews(n)
        if (n.`when` > 0) addField("whenMillis", n.`when`, MAX_TEXT_BYTES)
        if (n.number > 0) addField("number", n.number, MAX_TEXT_BYTES)
        if (n.color != Notification.COLOR_DEFAULT) addField("color", n.color, MAX_TEXT_BYTES)
        for ((androidKey, field) in textFields) {
            val value = readOptional { extras.getCharSequence(androidKey) }
            putText(field, value)
        }
        putText("ticker", n.tickerText)
        putText("carTitle", car?.contentTitle)
        putText("carText", car?.contentText)
        putText("settingsText", n.settingsText)
        val lines = readOptional { extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES) }
        putList("textLines", lines.orEmpty().asIterable())
        putList("renderedTexts", remoteTexts)
        putList("descriptions", descriptions)
        val actions = (n.actions.orEmpty().asSequence() + car?.actions.orEmpty().asSequence()).distinctBy { it.title?.toString() to it.getIcon() }
        putList("actionLabels", actions.mapNotNull { it.title }.distinct().asIterable())

        // Preserve additional route/ETA fields before spending the remaining budget on artwork.
        val portableExtras = readOptional { bundleObject(extras, depth = 0) }
        if (portableExtras != null && portableExtras.length() > 0) addField("extras", portableExtras, MAX_PRESENTATION - 32)

        for (view in viewPictures.filter { it.maneuver }) addDrawable("maneuver", view.drawable, view.name)
        addIcon("large", n.getLargeIcon())
        car?.largeIcon?.let { addBitmap("carLarge", it) }
        addParcelablePicture("bigLarge", readOptional { extras.get(Notification.EXTRA_LARGE_ICON_BIG) })
        addParcelablePicture("picture", readOptional { extras.get(Notification.EXTRA_PICTURE_ICON) }
            ?: readOptional { extras.get(Notification.EXTRA_PICTURE) })
        addIcon("small", n.smallIcon)
        if (car != null && car.smallIcon != 0) addIcon("carSmall", Icon.createWithResource(NavNotificationSelector.GOOGLE_MAPS_PACKAGE, car.smallIcon))
        for (view in viewPictures.filterNot { it.maneuver }) addDrawable("view", view.drawable, view.name)
        actions.take(MAX_ITEMS).forEach { addIcon("action", it.getIcon()) }

        if (truncated) json.put("truncated", true)
    }

    // Only portable scalar values are serialized. PendingIntents, binders, URI objects and
    // arbitrary Parcelables remain on Android. Standard fields already forwarded retain their slots.
    private fun bundleObject(bundle: Bundle, depth: Int): JSONObject {
        val result = JSONObject()
        for (key in bundle.keySet().sorted()) {
            if (depth == 0 && key in capturedKeys) continue
            if (result.length() >= 32) { truncated = true; break }
            if (key.length > 128) { truncated = true; continue }
            val value = readOptional { bundle.get(key) }
            val encoded = when {
                value is Bundle && depth < 2 -> bundleObject(value, depth + 1).takeIf { it.length() > 0 }
                value is Array<*> -> scalarArray(value.asSequence())
                value is List<*> -> scalarArray(value.asSequence())
                value is IntArray -> scalarArray(value.asSequence())
                value is LongArray -> scalarArray(value.asSequence())
                value is FloatArray -> scalarArray(value.asSequence())
                value is DoubleArray -> scalarArray(value.asSequence())
                value is BooleanArray -> scalarArray(value.asSequence())
                value is ShortArray -> scalarArray(value.asSequence())
                value is CharArray -> bounded(String(value, 0, minOf(value.size, MAX_TEXT_LENGTH))).also {
                    if (value.size > MAX_TEXT_LENGTH) truncated = true
                }
                else -> scalar(value)
            } ?: continue
            result.put(key, encoded)
            if (utf8Size(result) > MAX_EXTRAS_BYTES) {
                result.remove(key)
                truncated = true
                break
            }
        }
        return result
    }

    private fun scalar(value: Any?): Any? = when (value) {
        is CharSequence -> bounded(value)
        is Boolean, is Int, is Long, is Short, is Byte -> value
        is Float -> value.takeIf { it.isFinite() }
        is Double -> value.takeIf { it.isFinite() }
        is Char -> value.toString()
        else -> null
    }

    private fun scalarArray(items: Sequence<Any?>): JSONArray? {
        val result = JSONArray()
        for (item in items) {
            if (result.length() == MAX_ITEMS) { truncated = true; break }
            result.put(scalar(item) ?: return null)
        }
        return result
    }

    private fun bounded(s: CharSequence): String {
        var end = minOf(s.length, MAX_TEXT_LENGTH)
        // Notification.Builder can itself truncate a long Android 15 title in a surrogate pair.
        if (end > 0 && s[end - 1].isHighSurrogate()) end--
        if (end == s.length) return s.toString()
        truncated = true
        return s.subSequence(0, end).toString()
    }

    private fun addField(name: String, value: Any, budget: Int) {
        val cost = utf8Size(JSONObject().put(name, value)) - 1
        if (encodedSize + cost > budget) { truncated = true; return }
        json.put(name, value)
        encodedSize += cost
    }

    private fun putText(key: String, s: CharSequence?) {
        if (s != null) addField(key, bounded(s), MAX_TEXT_BYTES)
    }

    private fun putList(key: String, items: Iterable<CharSequence?>) {
        val values = JSONArray()
        for (s in items) {
            if (s == null) { truncated = true; continue }
            if (values.length() >= MAX_ITEMS) { truncated = true; break }
            values.put(bounded(s))
            if (encodedSize + utf8Size(JSONObject().put(key, values)) > MAX_TEXT_BYTES) {
                values.remove(values.length() - 1)
                truncated = true
                break
            }
        }
        if (values.length() > 0) addField(key, values, MAX_TEXT_BYTES)
    }

    private fun collectViews(n: Notification) {
        val layouts = listOfNotNull(n.bigContentView, n.contentView, n.headsUpContentView)
        if (layouts.isEmpty()) return
        val parent = FrameLayout(context)
        for (layout in layouts) {
            try { visit(layout.apply(context, parent)) } catch (_: RuntimeException) {
                truncated = true
                // Another slot can still provide text or an icon when a custom layout fails.
            }
        }
    }

    private fun visit(view: View) {
        if (view.visibility != View.VISIBLE) return
        if (view is TextView) view.text?.let { remember(remoteTexts, it) }
        view.contentDescription?.let { remember(descriptions, it) }
        if (view is ImageView && view.drawable != null) {
            val name = try { view.resources.getResourceName(view.id) } catch (_: Resources.NotFoundException) { null }
            val maneuver = name?.substringAfterLast('/') == "nav_notification_icon"
            if (viewPictures.size < MAX_IMAGES || maneuver && viewPictures.none { it.maneuver }) {
                viewPictures.add(ViewPicture(name, view.drawable, maneuver))
            } else truncated = true
        }
        if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
    }

    private fun remember(values: MutableSet<String>, value: CharSequence) {
        if (value.isEmpty()) return
        if (values.size < MAX_ITEMS) values.add(bounded(value)) else truncated = true
    }

    private fun addParcelablePicture(source: String, value: Any?) {
        when (value) {
            is Bitmap -> addBitmap(source, value)
            is Icon -> addIcon(source, value)
            null -> Unit
            else -> truncated = true
        }
    }

    private fun addIcon(source: String, icon: Icon?) {
        if (icon == null) return
        if (pictures.length() >= MAX_IMAGES) { truncated = true; return }
        try {
            if (icon.type == Icon.TYPE_URI || icon.type == Icon.TYPE_URI_ADAPTIVE_BITMAP) {
                val uri = icon.uri
                val authority = uri.authority
                if (uri.scheme != ContentResolver.SCHEME_CONTENT || authority == null ||
                    context.packageManager.resolveContentProvider(authority, 0)?.packageName != NavNotificationSelector.GOOGLE_MAPS_PACKAGE
                ) {
                    truncated = true
                    return
                }
                val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, info, _ ->
                    val (width, height) = dimensions(info.size.width, info.size.height)
                    if (width != info.size.width || height != info.size.height) truncated = true
                    decoder.setTargetSize(width, height)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                }
                addBitmap(source, image)
                return
            }
            if (icon.type !in setOf(Icon.TYPE_BITMAP, Icon.TYPE_ADAPTIVE_BITMAP, Icon.TYPE_RESOURCE, Icon.TYPE_DATA)) {
                truncated = true
                return
            }
            val resource = if (icon.type == Icon.TYPE_RESOURCE) {
                val pkg = icon.resPackage.ifEmpty { NavNotificationSelector.GOOGLE_MAPS_PACKAGE }
                try { context.packageManager.getResourcesForApplication(pkg).getResourceName(icon.resId) }
                catch (_: Resources.NotFoundException) { null }
                catch (_: android.content.pm.PackageManager.NameNotFoundException) { null }
            } else null
            // A notification can identify a resource by ID alone. Android then resolves it
            // against the context supplied to loadDrawable, which must be the posting app.
            val iconContext = if (icon.type == Icon.TYPE_RESOURCE && icon.resPackage.isEmpty()) {
                context.createPackageContext(NavNotificationSelector.GOOGLE_MAPS_PACKAGE, 0)
            } else context
            val drawable = icon.loadDrawable(iconContext)
            if (drawable == null) truncated = true else addDrawable(source, drawable, resource)
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            truncated = true
        } catch (_: IOException) {
            truncated = true
        } catch (_: RuntimeException) {
            // Missing resources or access to a Maps-owned URI can vary by Android version.
            truncated = true
        }
    }

    private fun addDrawable(source: String, drawable: Drawable, resource: String?) {
        if (pictures.length() >= MAX_IMAGES) { truncated = true; return }
        try {
            if (drawable is BitmapDrawable) {
                addBitmap(source, drawable.bitmap, resource)
                return
            }
            val w = drawable.intrinsicWidth.takeIf { it > 0 } ?: 48
            val h = drawable.intrinsicHeight.takeIf { it > 0 } ?: 48
            val (width, height) = dimensions(w, h)
            if (width != w || height != h) truncated = true
            val image = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            val bounds = Rect(drawable.bounds)
            try {
                drawable.setBounds(0, 0, width, height)
                drawable.draw(Canvas(image))
            } finally {
                drawable.bounds = bounds
            }
            addBitmap(source, image, resource)
        } catch (_: RuntimeException) {
            truncated = true
            // A single invalid drawable should not discard the rest of the frame.
        }
    }

    private fun dimensions(w: Int, h: Int): Pair<Int, Int> {
        val scale = minOf(1.0, MAX_DIMENSION.toDouble() / maxOf(w, h))
        return (w * scale).roundToInt().coerceAtLeast(1) to (h * scale).roundToInt().coerceAtLeast(1)
    }

    private fun addBitmap(source: String, original: Bitmap, resource: String? = null) {
        if (original.isRecycled || pictures.length() >= MAX_IMAGES) { truncated = true; return }
        try {
            val (width, height) = dimensions(original.width, original.height)
            if (width != original.width || height != original.height) truncated = true
            var image = if (width == original.width && height == original.height) original
                else Bitmap.createScaledBitmap(original, width, height, true)
            if (image.config == Bitmap.Config.HARDWARE) {
                val software = image.copy(Bitmap.Config.ARGB_8888, false)
                if (software == null) { truncated = true; return }
                image = software
            }
            val output = ByteArrayOutputStream()
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) { truncated = true; return }
            val entry = JSONObject().put("source", source).put("width", width).put("height", height)
                .put("png", Base64.encodeToString(output.toByteArray(), Base64.NO_WRAP))
            if (resource != null) entry.put("resource", resource.take(256))
            val cost = utf8Size(entry) + if (pictures.length() == 0) 13 else 1
            if (encodedSize + cost > MAX_PRESENTATION - 32) { truncated = true; return }
            encodedSize += cost
            pictures.put(entry)
            json.put("images", pictures)
        } catch (_: RuntimeException) {
            truncated = true
            // Hardware-only or otherwise inaccessible pixels leave other slots usable.
        }
    }

    private fun utf8Size(value: JSONObject): Int = value.toString().toByteArray(Charsets.UTF_8).size

    companion object {
        private val textFields = mapOf(
            Notification.EXTRA_TITLE to "title", Notification.EXTRA_TEXT to "text",
            Notification.EXTRA_TITLE_BIG to "bigTitle", Notification.EXTRA_BIG_TEXT to "bigText",
            Notification.EXTRA_SUB_TEXT to "subText", Notification.EXTRA_SUMMARY_TEXT to "summaryText",
            Notification.EXTRA_PICTURE_CONTENT_DESCRIPTION to "pictureDescription", Notification.EXTRA_INFO_TEXT to "infoText",
        )
        private val capturedKeys = textFields.keys + setOf(
            Notification.EXTRA_TEXT_LINES, Notification.EXTRA_LARGE_ICON, Notification.EXTRA_LARGE_ICON_BIG,
            Notification.EXTRA_SMALL_ICON, Notification.EXTRA_PICTURE_ICON, Notification.EXTRA_PICTURE,
        )
    }
}
