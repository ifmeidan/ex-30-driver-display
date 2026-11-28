# Navigation UI draft

The proposed 1920 × 480 drive screen puts the next Maps instruction to the right of the speedometer. The current Qt dashboard uses Inter Variable and shows trip statistics in that space. The runner already exposes the current Maps notification in memory through `shared.navigation_display()` when started with `--aaos-nav`. [Current Qt dashboard](modern_ui.md#current-drive-screen) · [Receiver API](aaos_bridge.md#google-maps-notification-forwarding-nav-frames)

## Route examples

These draft renders pair sample vehicle readings with notifications captured from Google Maps on public routes replayed in the generic Android Automotive 15 emulator. The distance, street or intersection, trip summary, ETA and artwork come from each notification. The day layout gives the Maps symbol a darker color for contrast.

### Freeway exit

Maps supplied the exit arrow, **0.6 mi** to Exit 399 Shoreline Blvd, and a **2:06 PM** ETA. The remaining trip distance appears on the smaller line beneath the street.

![Freeway exit draft showing the exit arrow, 0.6 mi, Exit 399 Shoreline Blvd, and a trip summary](navigation_preview/freeway-exit.png)

### Traffic circle

At Logan Circle, Maps supplied the roundabout symbol and **500 ft** to Rhode Island Ave NW. The circle and its exit direction are visible in the original Maps artwork.

![Traffic circle draft showing the Maps roundabout artwork, 500 ft, and Rhode Island Ave NW](navigation_preview/circle.png)

### Destination approach

Near 11 St NW & Q St NW, Maps supplied a destination pin and the intersection. **400 ft** is the remaining trip distance in the summary. The draft keeps that value with the ETA.

![Destination approach draft showing the Maps pin, intersection, remaining distance, and ETA](navigation_preview/destination.png)

## Layout measurements

- The battery starts 72 px from the left edge. The navigation block’s longest line ends 72 px from the right edge. Its symbol, distance, road and summary scale together to 95% of the reference design.
- The dashboard lettering uses **Volvo Novum Regular**. The range icons start on the same vertical guide as the battery. The odometer shares the trip row’s baseline, 32 px numerals and 20 px units.
- The outside-temperature value and thermometer sit to the left of the clock. Both readings use 27 px type. Battery temperature uses the battery-overheat symbol in a muted color beside the value.

## When Maps sends fewer fields

Each notification replaces the entire previous cue. A city-turn capture with **300 ft** and **11th St NW** illustrates the text-only layout. When Maps later sends only a road name such as **US-101 S**, the draft shows just that name and clears the previous arrow and ETA. When guidance ends, the navigation area clears. This presentation uses the fields and artwork supplied by Maps without classifying maneuvers.
