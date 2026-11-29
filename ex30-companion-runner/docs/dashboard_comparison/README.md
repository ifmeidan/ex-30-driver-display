# Pi dashboard before and after

The top of each image shows the 1.0.9 runner at `aa97c7c`. The bottom shows the updated Pi dashboard. Both are 1920 × 480 Qt Quick captures with the same simulated inputs. The road name and arrow are illustrative. The car photographs and notification contents from the reported drive are private.

## Speed and gauges

At 108 km/h the smaller speed digits leave more space between the number and each vertical gauge. On the 1920 px canvas the speed is centered at x = 960. The brake and power tracks now sit 300 px on either side, at x = 660 and x = 1260. The gear indicator stays in place.

![Daylight dashboard with the smaller speed numeral and symmetric brake and power gauges](driving-layout.png)

## Guidance

The incoming notification supplies a Turkish instruction, straight arrow, remaining time, remaining distance and ETA. On 1.0.9 the instruction ends in an ellipsis. The updated panel wraps the final words above the trip summary.

![Two dashboard captures showing the long instruction truncated on 1.0.9 and fully visible after the change](guidance.png)

## Parked trip

The parked panel reserves separate space for each label, value and unit. The 119.3 kWh/100 km reading fits beside its label, and the trip totals sit vertically halfway between the clock and footer.

![Two parked dashboard captures showing the centered trip totals and the improved average consumption row](parked.png)

## Additional guidance supplied by Maps

This example adds two synthetic notification lines for a following turn and an 85% charge estimate at arrival. The Pi displays those lines when the notification provides them. The first guidance example shows the same road without those fields. A car’s current charge and Maps’ prediction at the destination are separate readings.

![Two dashboard captures showing the optional following turn and arrival charge in the updated panel](extra.png)

## After the trip ends

Stock Google Maps on Android Automotive 15 can stay in driving mode after leaving a route. In this replay it keeps posting the status “Driving with Google Maps” without a maneuver, road instruction or ETA. The updated Pi clears the right side in D. In P, trip totals remain available regardless of the Maps state.

![Before and after the Pi receives a passive Google Maps driving status](trip-ended.png)
