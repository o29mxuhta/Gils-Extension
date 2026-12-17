# Israel Railways position estimate for Kav

Enable the opt-in test extension, then open **Israel Railways** under **Live**. No train number is required. Tap a mark or an interval to see its details. Zoom and pan, switch to **Reports only**, or refresh manually. The extension does not change Kav's Live map.

- A teal dot is the last usable position reported by a train, not a current location. The detail shows when it was reported. The map does not extrapolate that point.
- A dotted purple stretch means the train is scheduled to travel between the two stations. It is neither a position report nor evidence the train is running. A number appears only when the route, service day and first departure match a unique public train number in a recent report. In dense areas, tap a mark to see its number.
- Stale or conflicting position reports can leave no teal marks. Unavailable data does not mean no trains are running. The map is schematic; straight lines do not trace the railway tracks.

The app requests bounded Israel Railways timetable and feed windows from [Open Bus Stride](https://open-bus-stride-api.hasadna.org.il/docs) on opening and manual refresh only. The map stays in the extension; its embedded renderer loads no third-party resources. Station timings originate from [Ministry GTFS](https://gtfs.mot.gov.il/gtfsfiles/). Coastline derived from [Natural Earth](https://www.naturalearthdata.com/downloads/10m-physical-vectors/10m-coastline/), public domain. Install only if you are comfortable with native Kav extensions running with full app access.
