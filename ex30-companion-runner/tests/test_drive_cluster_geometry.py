"""The gauge tracks, speed and parked information share the live dashboard's guides."""

import pytest

pytest.importorskip("PySide6.QtQuick")
from PySide6.QtCore import QObject, QPointF
from PySide6.QtTest import QTest

from tests.test_dashboard_layout import dashboard, visual_children


def center_x(item):
    return item.mapToScene(QPointF(item.width() / 2, 0)).x()


@pytest.mark.parametrize("day", [True, False])
def test_gauge_ticks_mirror_around_single_to_triple_digit_speeds(dashboard, day):
    view, root, data, _ = dashboard
    view.model.force_day = day
    data.update(aaos_stale=False, gear="D", blinker_left=True, blinker_right=True)
    cluster = next(c for c in visual_children(root) if c.property("shownSpeed") is not None)
    ticks = [c for c in visual_children(root) if c.property("frac") is not None]

    for speed in (8, 72, 188):
        data.update(speed=speed)
        view.model._tick()
        QTest.qWait(320)
        number = next(c for c in cluster.childItems() if c.property("text") == str(speed))
        center = center_x(number)
        assert center == pytest.approx(960, abs=0.5)
        assert number.property("font").pixelSize() == 224
        assert sorted(center_x(t) for t in ticks if t.isVisible()) == [660] * 13 + [1260] * 14
        indicators = sorted((c for c in visual_children(root) if c.property("dir") in (-1, 1)),
                            key=center_x)
        left, right = indicators
        assert left.mapToScene(QPointF(left.width(), 0)).x() <= center - number.width() / 2
        assert right.mapToScene(QPointF(0, 0)).x() >= center + number.width() / 2


def test_parked_information_is_centered_between_the_clock_and_footer(dashboard):
    view, root, data, _ = dashboard
    data.update(aaos_stale=False, gear="P")
    view.model._tick()
    assert QTest.qWaitForWindowExposed(view)
    panel = root.findChild(QObject, "parkedTripPanel")
    clock = next(c for c in visual_children(root) if c.property("now") is not None)
    footer = root.findChild(QObject, "rangeEmpty").parentItem()
    top = panel.mapToScene(QPointF(0, 0)).y()
    bottom = panel.mapToScene(QPointF(0, panel.childrenRect().height())).y()
    top_gap = top - clock.mapToScene(QPointF(0, clock.height())).y()
    bottom_gap = footer.mapToScene(QPointF(0, 0)).y() - bottom
    assert panel.isVisible() and top_gap > 20
    assert top_gap == pytest.approx(bottom_gap)
