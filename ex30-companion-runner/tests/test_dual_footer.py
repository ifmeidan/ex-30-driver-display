"""The BMS test comparison must fit without displacing the gear or distance."""

from tests.test_dashboard_layout import dashboard, left, QObject, QTest, QPointF


def test_dual_footer_preserves_units_and_fallback(dashboard):
    view, root, data, _ = dashboard
    data.update(aaos_stale=False, gear="D", odometer=999999, speed=45)
    model = view.model
    model._tick()
    model._set("tripKm", 999999.)
    model._set("bmsComparison", True)
    model._set("bmsAvg66", 16.17)
    model._set("bmsAvg69", 16.91)
    QTest.qWait(100)
    dual = root.findChild(QObject, "bmsComparisonReadings")
    normal = root.findChild(QObject, "averageConsumption")
    distance = root.findChild(QObject, "distanceSinceCharge")
    assert dual.isVisible() and not normal.isVisible()
    assert left(dual) >= 1101
    assert left(dual) + dual.width() < left(distance)
    assert [(col.property("caption"), col.property("reading")) for col in dual.childItems()] == [
        ("66 kWh", "16.2"), ("69 kWh", "16.9"), ("BMS", "kWh/100 km")]
    model._set("bmsAvg66", 9999.9)
    model._set("bmsAvg69", 0.)
    QTest.qWait(25)
    for col in dual.childItems():
        caption, reading = col.childItems()
        assert caption.mapToScene(QPointF()).y() >= 390
        assert caption.y() + caption.height() <= reading.y()
        for text in (caption, reading):
            assert text.property("contentWidth") <= col.width() + 0.5
    model._set("isCharging", True)
    assert not dual.isVisible() and not normal.isVisible()
    model._set("isCharging", False)
    model._set("bmsAvg69", -1.)
    model._set("consumptionFallback", True)
    assert not dual.isVisible() and normal.isVisible()
    assert "AAOS" in normal.property("unit")
    model._set("bmsComparison", False)
    model._set("bmsAvg69", 10.)
    assert not dual.isVisible() and normal.isVisible()
