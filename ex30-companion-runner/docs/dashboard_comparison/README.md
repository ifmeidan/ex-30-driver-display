# Pi dashboard before and after

The top of each image shows the 1.0.9 runner at `aa97c7c`. The bottom shows the updated Pi dashboard. Both are 1920 × 480 Qt Quick captures with the same simulated inputs. The road name and arrow are illustrative. The car photographs and notification contents from the reported drive are private.

## Guidance

The incoming notification supplies a Turkish instruction, straight arrow, remaining time, remaining distance and ETA. On 1.0.9 the instruction ends in an ellipsis. The updated panel wraps the final words above the trip summary.

![Two dashboard captures showing the long instruction truncated on 1.0.9 and fully visible after the change](guidance.png)

## Parked trip

The replay supplies a 309 km vehicle range, 54,885 Wh of battery energy, a nominal capacity of 66,000 Wh and an example Volvo cluster response of 87% (`62 D9 01 57`). Version 1.0.9 used the energy ratio, about 83%. The updated runner reads the cluster percentage. The 10% range estimate uses that same 309 km range and the displayed charge. It changes from 40 km to 273 km in this replay. Both versions show the same trip consumption of 119.3 kWh/100 km after 3 km. The parked panel now reserves separate space for its label, value and units.

![Two parked dashboard captures showing the corrected charge percentage and readable average consumption row](parked.png)

## Additional guidance supplied by Maps

This example adds two synthetic notification lines for a following turn and an 85% charge estimate at arrival. The Pi displays those lines when the notification provides them. The first guidance example shows the same road without those fields. A car’s current charge and Maps’ prediction at the destination are separate readings.

![Two dashboard captures showing the optional following turn and arrival charge in the updated panel](extra.png)
