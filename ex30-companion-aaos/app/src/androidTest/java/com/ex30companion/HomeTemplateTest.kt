package com.ex30companion

import android.content.res.Configuration
import androidx.car.app.model.Action
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class HomeTemplateTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val tr = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
        setLocale(Locale.forLanguageTag("tr-TR"))
    })

    @Test fun bothParkedDestinationsStayInTheHeaderAcrossHostVersions() {
        for (api in listOf(1, 6, 7, 8)) {
            val template = homeTemplate(tr, api, HomeLinks(false, false), {}, {})
            val header = requireNotNull(template.header)
            assertEquals(Action.APP_ICON, header.startHeaderAction)
            assertEquals("EX30 Companion", header.title.toString())
            assertTrue(template.pane.actions.isEmpty())
            val actions = header.endHeaderActions
            assertEquals(2, actions.size)
            assertTrue(actions.all { it.onClickDelegate?.isParkedOnly == true })
            assertEquals("Batarya", actions.first().title.toString())
            if (api >= 7) {
                assertEquals("Ekranı ayarla", actions.last().title.toString())
            } else {
                assertNull(actions.last().title)
                assertNotNull(actions.last().icon)
            }
        }
    }

    @Test fun allFourStatesShareOneStatusLineAndAStableTitle() {
        for (ble in listOf(true, false)) {
            for (wifi in listOf(true, false)) {
                val row = homeTemplate(tr, 7, HomeLinks(ble, wifi), {}, {}).pane.rows.single()
                assertEquals("Pi bağlantısı", row.title.toString())
                val status = row.texts.single().toString()
                assertFalse(status.contains('\n'))
                fun label(up: Boolean) = if (up) "Bağlı" else "Bağlı değil"
                assertEquals("BLE ${label(ble)} · Wi-Fi ${label(wifi)}",
                    status.replace(Regex("[\\p{Zs}]+"), " "))
            }
        }
    }
}
