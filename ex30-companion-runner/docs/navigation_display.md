# Google Maps on the drive screen

The right side of the Pi dashboard reads the current Maps notification. Its longest line ends 72 px from the right edge, mirroring the battery’s left margin. Each new notification supplies its own text and artwork. Street names and ETA appear as Maps wrote them, including the original units and locale. [Receiver fields](aaos_bridge.md#google-maps-notification-forwarding-nav-frames) · [Dashboard screens](modern_ui.md)

The Pi wraps long instructions in the guidance panel and keeps the trip summary below them. When the notification supplies additional guidance in its expanded fields, the panel can show two distinct detail lines, such as a following maneuver or the charge expected at arrival. [Before-and-after examples from the Pi dashboard](dashboard_comparison/README.md)

These six examples use notifications captured from stock Google Maps on public routes on a generic Android Automotive 15 emulator. Screenshots render those notifications in the production Qt dashboard alongside simulated vehicle readings.

| Maps update | Dashboard result |
|---|---|
| Freeway exit | The exit arrow and **0.6 mi** appear above **Exit 399 Shoreline Blvd**. The remaining trip and **2:06 PM ETA** sit below. [Screenshot](navigation_preview/freeway-exit.png) |
| Traffic circle | The supplied roundabout graphic appears with **500 ft** and **Rhode Island Ave NW**. [Screenshot](navigation_preview/circle.png) |
| City turn with text only | **300 ft** and **11th St NW** appear without an arrow. [Screenshot](navigation_preview/city-turn.png) |
| Destination approach | The pin and intersection appear together. **400 ft** stays on the trip-summary line with the ETA. [Screenshot](navigation_preview/destination.png) |
| Current road only | The drive panel goes blank when Maps posts only **US-101 S** or an app-status heading after exit. Repeated updates keep it blank. [Before and after](dashboard_comparison/trip-ended.png) |
| Notification removed | The panel clears. Turning off sharing, closing the session or missing renewals for 15 seconds also clears the receiver. [Screenshot](navigation_preview/guidance-ended.png) |

Guidance artwork comes from the current notification. A white transparent symbol gets a darker tint in daylight while preserving its shape and transparency. Night mode uses the supplied pixels. The app badge and notification-action images are excluded from the dashboard. The receiver retains the available notification fields in memory, including fields that do not fit this display.

## Live emulator check

On the Mac mini, stock Google Maps and Companion ran on generic Android Automotive 15. The emulator supplied the gear, vehicle readings and route through Companion to the production receiver and Qt window. Switching D → P → D showed guidance, then the parked summary, then guidance again.

| Stock Google Maps on AAOS 15 | Pi dashboard receiving the notification |
|---|---|
| ![Maps showing Exit 399 toward Shoreline Blvd](navigation_preview/aaos15-maps.png) | ![Qt dashboard in D receiving the exit, street and trip summary](navigation_preview/aaos15-runner.png) |

Both screens showed **0.9 mi** to Exit 399 and **4 min · 1.8 mi** remaining. At capture time, the Maps screen showed **3:36 PM** and its posted notification supplied **3:35 PM**. The Pi reproduced the notification’s three text fields and the supplied 48 × 48 arrow. The missing OBD readings appear as dashes.


On the updated runner, a stock Android Automotive 15 Maps test followed an active route through exit, a passive notification renewal, and a new route. Exit replaced guidance with the ongoing “Driving with Google Maps” notification. On the next update the Pi cleared all navigation text and artwork. It stayed blank through renewal and restored guidance and the original bitmap when the new route started. Removing the Maps notification also cleared the receiver.
