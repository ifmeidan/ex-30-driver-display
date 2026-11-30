import csv
import io

import pytest

from shared.drive_logger import FIELDS, _format_row
from shared.vehicle_data import VehicleData


@pytest.mark.parametrize(
    ("stale", "nominal", "current", "expected"),
    [
        (False, 66_000, 64_100, ["66000", "64100", "1900"]),
        (False, 66_000, 64_080, ["66000", "64080", "1920"]),
        (False, 66_000, None, ["66000", "", ""]),
        (False, None, 64_100, ["", "64100", ""]),
        (False, None, None, ["", "", ""]),
        (True, 66_000, 64_100, ["", "", ""]),
    ],
)
def test_capacity_history_contains_only_observed_values(stale, nominal, current, expected):
    vehicle = VehicleData(
        aaos_stale=stale,
        nominal_pack_capacity_wh=nominal,
        current_pack_capacity_wh=current,
    )
    output = io.StringIO()
    writer = csv.writer(output)
    writer.writerow(FIELDS)
    writer.writerow(_format_row(vehicle))
    row = next(csv.DictReader(io.StringIO(output.getvalue())))
    columns = ("nominal_pack_capacity_wh", "current_pack_capacity_wh", "capacity_gap_wh")
    assert [row[name] for name in columns] == expected
