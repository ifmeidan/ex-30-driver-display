package com.ex30companion

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Base64
import android.widget.RemoteViews
import androidx.car.app.notification.CarAppExtender
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class MapsNotificationPresentationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    // Exercise the same background Looper that inflates custom layouts and reads pixels in service.
    private fun capture(notification: Notification): String {
        val thread = HandlerThread("test Maps capture").apply { start() }
        return try {
            val task = FutureTask { MapsNotificationPresentation.capture(context, notification) }
            Handler(thread.looper).post(task)
            task.get(10, TimeUnit.SECONDS)
        } finally {
            thread.quitSafely()
        }
    }

    @Test fun forwardsThePostedTextAndOriginalPixels() {
        val image = Bitmap.createBitmap(36, 36, Bitmap.Config.ARGB_8888)
        image.setPixel(16, 17, Color.WHITE)
        image.setPixel(17, 17, Color.argb(128, 255, 255, 255))
        val custom = RemoteViews("android", android.R.layout.simple_list_item_1).apply {
            setTextViewText(android.R.id.text1, "Keep right for Exit 399")
            setContentDescription(android.R.id.text1, "Right-hand exit")
        }
        val builder = Notification.Builder(context, "navigation")
            .setContentTitle("0.8 mi").setContentText("Exit 399 Shoreline Blvd")
            .setSubText("4 min · 1.6 mi · 1:12 PM ETA").setTicker("Next step")
            .setSmallIcon(android.R.drawable.ic_dialog_info).setLargeIcon(image)
            .setCustomBigContentView(custom).setSettingsText("Route settings")
            .setWhen(10500).setShowWhen(true).setNumber(7).setColor(Color.BLUE)
            .addAction(Notification.Action.Builder(null as Icon?, "Mute guidance", null).build())
        val car = CarAppExtender.Builder().setContentTitle("800 m").setContentText("Shoreline Blvd")
            .setLargeIcon(image).build()
        val notification = car.extend(builder).build()
        notification.extras.putCharSequence(Notification.EXTRA_SUMMARY_TEXT, "Route summary")
        notification.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, arrayOf("Turn right", null, "Then exit"))
        notification.extras.putBundle("optionalRouteFields", Bundle().apply {
            putInt("exit", 399)
            putFloatArray("distances", floatArrayOf(1.6f, 0.8f))
            putParcelable("platformIcon", Icon.createWithBitmap(image))
        })
        val presentation = capture(notification)
        val data = JSONObject(presentation)
        assertEquals("Exit 399 Shoreline Blvd", data.getString("text"))
        assertEquals("4 min · 1.6 mi · 1:12 PM ETA", data.getString("subText"))
        assertEquals("0.8 mi", data.getString("title"))
        assertEquals("800 m", data.getString("carTitle"))
        assertEquals("Shoreline Blvd", data.getString("carText"))
        assertEquals("Next step", data.getString("ticker"))
        assertEquals("Then exit", data.getJSONArray("textLines").getString(1))
        assertEquals("Mute guidance", data.getJSONArray("actionLabels").getString(0))
        assertEquals("Keep right for Exit 399", data.getJSONArray("renderedTexts").getString(0))
        assertEquals("Right-hand exit", data.getJSONArray("descriptions").getString(0))
        assertEquals(10500L, data.getLong("whenMillis"))
        assertEquals(Color.BLUE, data.getInt("color"))
        assertEquals(7, data.getInt("number"))
        val route = data.getJSONObject("extras").getJSONObject("optionalRouteFields")
        assertEquals(399, route.getInt("exit"))
        assertEquals(2, route.getJSONArray("distances").length())
        assertFalse(route.has("platformIcon"))
        val images = data.getJSONArray("images")
        val original = (0 until images.length()).map { images.getJSONObject(it) }.first { it.getString("source") == "large" }
        val bytes = Base64.decode(original.getString("png"), Base64.DEFAULT)
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        assertEquals(36, decoded.width)
        assertTrue(image.sameAs(decoded))
        assertEquals(presentation, capture(notification))
    }

    @Test fun boundsTextExtrasAndImagesWithoutCuttingASurrogatePair() {
        val road = "a".repeat(1023) + "🚗" + "x".repeat(3000)
        val image = Bitmap.createBitmap(240, 120, Bitmap.Config.ARGB_8888)
        val n = Notification.Builder(context, "navigation").setContentText(road).setLargeIcon(image).build()
        // The OS scales Notification.Builder's large icon for its own display density. Provide a
        // full-size BigPicture directly to exercise the bridge's independent thumbnail limit.
        n.extras.putParcelable(Notification.EXTRA_PICTURE, image)
        n.extras.putCharSequenceArray(Notification.EXTRA_TEXT_LINES, Array(40) { "\u0001".repeat(1024) })
        n.extras.putIntArray("extraNumbers", IntArray(80) { it })
        n.extras.putBundle("deep", Bundle().apply {
            putBundle("second", Bundle().apply { putBundle("third", Bundle().apply { putString("extra", "too deep") }) })
        })
        val raw = capture(n)
        val json = JSONObject(raw)
        assertTrue(raw.toByteArray().size <= 175 * 1024)
        assertTrue(json.getBoolean("truncated"))
        assertEquals("a".repeat(1023), json.getString("text"))
        assertTrue(json.getJSONArray("textLines").length() in 1..16)
        assertEquals(16, json.getJSONObject("extras").getJSONArray("extraNumbers").length())
        assertFalse(raw.contains("too deep"))
        val images = json.getJSONArray("images")
        val picture = (0 until images.length()).map { images.getJSONObject(it) }.first { it.getString("source") == "picture" }
        assertEquals(128, picture.getInt("width"))
        assertEquals(64, picture.getInt("height"))
    }

    @Test fun foreignAndNetworkIconUrisAreNeverResolved() {
        for (uri in listOf("https://example.invalid/navigation", "content://unrelated.invalid/navigation")) {
            val n = Notification.Builder(context, "navigation").setContentTitle("ETA")
                .setLargeIcon(Icon.createWithContentUri(uri)).build()
            val json = JSONObject(capture(n))
            assertEquals("ETA", json.getString("title"))
            assertFalse(json.has("images"))
            assertTrue(json.getBoolean("truncated"))
            assertFalse(json.toString().contains(uri))
        }
    }

    @Test fun customRouteTextSurvivesAnOversizedSetOfPictures() {
        val pixels = java.util.Random(7)
        val image = Bitmap.createBitmap(IntArray(128 * 128) { pixels.nextInt() or Color.BLACK },
            128, 128, Bitmap.Config.ARGB_8888)
        val bitmapIcon = Icon.createWithBitmap(image)
        val n = Notification.Builder(context, "navigation")
            .setContentText("Shoreline Blvd")
            .addAction(Notification.Action.Builder(bitmapIcon, "Mute", null).build())
            .addAction(Notification.Action.Builder(bitmapIcon, "Overview", null).build())
            .build()
        n.extras.putParcelable(Notification.EXTRA_LARGE_ICON_BIG, image)
        n.extras.putParcelable(Notification.EXTRA_PICTURE, image)
        val routeFields = Bundle().apply {
            repeat(14) { putString("detail$it", "r".repeat(1000)) }
            putString("eta", "14:32")
        }
        n.extras.putBundle("route", routeFields)
        val presentation = JSONObject(capture(n))
        assertEquals("14:32", presentation.getJSONObject("extras").getJSONObject("route").getString("eta"))
        assertTrue(presentation.getJSONArray("images").length() in 1..3)
        assertTrue(presentation.getBoolean("truncated"))
    }
}
