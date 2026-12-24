"""Check the parked panel against the high consumption reading seen in the car."""

import os

import pytest

os.environ.setdefault("QT_QPA_PLATFORM", "offscreen")
pytest.importorskip("PySide6.QtQuick")
from PySide6.QtCore import QCoreApplication, QEvent
from PySide6.QtGui import QFontDatabase, QGuiApplication
from PySide6.QtQml import QQmlEngine, QQmlExpression
from PySide6.QtQuick import QQuickItem

from config.display import DisplayConfig
from shared.vehicle_data import SharedVehicleData
from ui.modern.app import ModernDisplayApp


@pytest.fixture(scope="module")
def parked_panel(tmp_path_factory):
    app = QGuiApplication.instance() or QGuiApplication([])
    data = SharedVehicleData()
    data.update(aaos_stale=False, gear="P")
    view = ModernDisplayApp(DisplayConfig(fullscreen=False), data, rotated=False, skip_boot=True,
                            trip_state_path=str(tmp_path_factory.mktemp("parked") / "trip.json"))
    view.resize(1920, 480)
    view.show()
    view.model._timer.stop()
    view.model._tick()
    for field, value in dict(tripKm=123456, tripKwhUsed=3.6, tripRegenKwh=0.3).items():
        view.model._set(field, value)
    panel = view.rootObject().findChild(QQuickItem, "parkedTripPanel")
    assert panel is not None and panel.width() == 424
    theme, _ = QQmlExpression(QQmlEngine.contextForObject(panel), panel, "Theme").evaluate()
    yield app, panel, view.model, theme, theme.property("displayFont")
    view.close()
    view.deleteLater()
    QCoreApplication.sendPostedEvents(None, QEvent.Type.DeferredDelete)


@pytest.mark.parametrize("use_fixed_font,consumption", [
    (False, 119.3), (True, 119.3), (True, 9999.9), (False, -1.0),
])
def test_parked_rows_keep_their_labels_readings_and_units_separate(
        parked_panel, use_fixed_font, consumption):
    app, panel, model, theme, bundled_font = parked_panel
    family = (QFontDatabase.systemFont(QFontDatabase.SystemFont.FixedFont).family()
              if use_fixed_font else bundled_font)
    assert theme.setProperty("displayFont", family)
    model._set("tripEfficiency", consumption)
    app.processEvents()

    rows = [child for child in panel.findChildren(QQuickItem) if child.property("label")]
    assert len(rows) == 6
    for row in rows:
        label, reading, units = row.childItems()
        assert reading.x() - (label.x() + label.width()) >= 18
        for item in (label, reading):
            assert not item.property("truncated")
            assert item.property("contentWidth") <= item.width() + 0.5
        if row.property("label") == "Avg. consumption":
            assert reading.property("text") == ("—" if consumption < 0 else f"{consumption:.1f}")
            assert units.isVisible() == (consumption >= 0)
        if units.isVisible():
            assert units.x() - (reading.x() + reading.width()) == pytest.approx(5)
            assert units.x() + units.width() == pytest.approx(panel.width())
            assert units.y() + units.baselineOffset() == pytest.approx(reading.y() + reading.baselineOffset())
        else:
            assert reading.x() + reading.width() == pytest.approx(panel.width())


def test_precise_distance_and_aaos_fallback_are_visible(parked_panel):
    app, panel, model, _, _ = parked_panel
    model._set("consumptionFallback", True)
    model._set("preciseDistance", True)
    model._set("tripKm", 12.345)
    app.processEvents()
    rows = panel.findChildren(QQuickItem)
    assert any(row.property("text") == "SINCE LAST CHARGE · AAOS" for row in rows)
    assert next(row for row in rows if row.property("label") == "Distance").property("value") == "12.35"
    model._set("consumptionFallback", False)
    model._set("preciseDistance", False)
    model._set("tripKm", 123456)


def test_parked_capacity_comparison_fits_above_session(parked_panel):
    app, panel, model, theme, family = parked_panel
    theme.setProperty("displayFont", family)
    for key, value in dict(bmsKwh66=2.79576, bmsKwh69=2.92284, bmsAvg66=16.173,
                           bmsAvg69=16.908, bmsComparison=True).items():
        model._set(key, value)
    table = panel.findChild(QQuickItem, "parkedCapacityComparison")
    app.processEvents()
    assert table.isVisible() and table.parentItem().y() + table.y() + table.height() < 194
    assert [[cell.property("text") for cell in row.childItems()] for row in table.childItems()] == [
        ["Capacity", "Net kWh", "kWh/100 km"], ["66 kWh", "2.80", "16.2"], ["69 kWh", "2.92", "16.9"]]
    for row in table.childItems():
        assert row.width() <= panel.width()
        assert all(not cell.property("truncated") for cell in row.childItems())
    model._set("bmsComparison", False)
    assert not table.isVisible()
