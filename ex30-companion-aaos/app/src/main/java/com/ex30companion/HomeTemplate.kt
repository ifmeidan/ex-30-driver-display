package com.ex30companion

import android.content.Context
import androidx.car.app.model.Action
import androidx.car.app.model.ActionStrip
import androidx.car.app.model.CarColor
import androidx.car.app.model.CarIcon
import androidx.car.app.model.Header
import androidx.car.app.model.Pane
import androidx.car.app.model.PaneTemplate
import androidx.car.app.model.ParkedOnlyOnClickListener
import androidx.car.app.model.Row
import androidx.car.app.versioning.CarAppApiLevels
import androidx.core.graphics.drawable.IconCompat

internal data class HomeLinks(val ble: Boolean, val wifi: Boolean) {
    companion object {
        // An available network or a GATT handshake alone doesn't establish a Pi link.
        // A navigation-only TCP session still counts, independently of the telemetry mode.
        fun from(mode: NetworkMode, navigation: Boolean, ble: Int?, wifi: BridgeWifi.Status?) =
            HomeLinks(
                ble = mode.usesBle && ble == R.string.ble_ok,
                wifi = mode.needsWifi(navigation) && wifi == BridgeWifi.Status.RECEIVER_CONNECTED,
            )
    }
}

@Suppress("DEPRECATION") // API 1–6 use the legacy header action strip.
internal fun homeTemplate(
    context: Context,
    carApiLevel: Int,
    links: HomeLinks,
    openBattery: () -> Unit,
    openSettings: () -> Unit,
): PaneTemplate {
    fun status(connected: Boolean) =
        context.getString(if (connected) R.string.display_connected else R.string.display_offline)

    // A stable row count and title allow the host to treat link changes as refreshes.
    val row = Row.Builder()
        .setTitle(context.getString(R.string.link_readings))
        .addText(context.getString(R.string.home_links, status(links.ble), status(links.wifi)))
        .build()
    val template = PaneTemplate.Builder(Pane.Builder().addRow(row).build())
    val title = context.getString(R.string.app_name)
    val battery = Action.Builder()
        .setTitle(context.getString(R.string.battery_title))
        .setOnClickListener(ParkedOnlyOnClickListener.create { openBattery() })
        .build()
    val settings = Action.Builder()
        .setOnClickListener(ParkedOnlyOnClickListener.create { openSettings() })

    if (carApiLevel >= CarAppApiLevels.LEVEL_7) {
        template.setHeader(Header.Builder()
            .setStartHeaderAction(Action.APP_ICON)
            .setTitle(title)
            .addEndHeaderAction(battery)
            .addEndHeaderAction(settings.setTitle(context.getString(R.string.set_up_display)).build())
            .build())
    } else {
        // Legacy action strips allow only one text label. Keep both destinations in the header.
        val gear = CarIcon.Builder(IconCompat.createWithResource(context, R.drawable.ic_display_settings))
            .setTint(CarColor.DEFAULT).build()
        template.setTitle(title).setHeaderAction(Action.APP_ICON)
            .setActionStrip(ActionStrip.Builder()
                .addAction(battery)
                .addAction(settings.setIcon(gear).build())
                .build())
    }
    return template.build()
}
