# Transitous planner for Kav

An extension for [Kav](https://kavapp.link), the open-source transit app. Made and published by me, not by Kav.

[![Add to Kav](add-to-kav.svg)](https://kavapp.link/add-source?github=o29mxuhta/Gils-Extension)

To add this source by hand: in Kav open Settings, Extensions, Sources, the plus, and enter `o29mxuhta/Gils-Extension`.
The extension comes in off: switch it on. Needs Kav 5.2 or newer (API 5).

## What is here

| Extension | What it does |
|---|---|
| Open Sans | A theme: all of Kav's text in Open Sans Regular, with the family's own Hebrew letters for Hebrew and its Latin for English. |
| On my way (אני בדרך) | A button on the trip page that opens WhatsApp with a ready "on my way" message: the line you're on and how many stops are left, from the trip you're following. WhatsApp opens with the text ready; you pick who gets it and send it there. A fixed WhatsApp number and the message text can be set. Uses the phone's location to count the stops; no internet use. Not yet tested on a device. |
| Transitous planner | Plans trips with [Transitous](https://transitous.org) (MOTIS 2) in a results tab of its own beside Kav's, using Israel's ministry timetable. Scheduled times only: no live times, fares or alerts. |
| Scooter button (כפתור קורקינט) | A small floating scooter button over the navigation map while you follow a trip. One tap asks which app to open, Dott or Lime: it starts the app by its package name, which works even though Android hides other apps from Kav, then falls back to the app's Play Store page. Shows only while you follow a trip (a setting turns that off). No internet use; nothing is collected or sent. |
| Pay button (כפתור תשלום) | Brings Kav's Pay buttons back (trip page, each ride, Home, trip notification) by taking over paying: a tap opens the payment app you choose in its settings, Rav-Pass (default), egg or Zuzu, on its pay screen for the ride. Opens the app only: no ticket reading, nothing sent anywhere. Needs Kav 5.2 or newer. Not yet tested on a device. |
| Diesel buses only (אוטובוסי דיזל בלבד) | Hides routes that use a bus line whose buses on the road now are mostly electric (soft, default) or include an electric one (strict), for riders who want to avoid electric buses. Fuel type comes from the Ministry of Transport's open vehicle data (data.gov.il) by licence plate, for the live buses of each line. It cannot know which exact bus will come on a trip planned for later, and a line can have both kinds; a line not checked yet shows on the first search and is checked in the background. Only plate numbers are sent to data.gov.il. Not yet tested on a device. |
| Accessibility (נגישות) | One-handed map zoom: double-tap the map, keep the finger down on the second tap and slide up to zoom in or down to zoom out. Works by watching touches that start on a map and handing a pinch to Kav. Not yet tested on a device. Needs Kav 5.2 or newer. |
| Israel Railways boards (לוחות רכבת ישראל) | Train stop boards from Israel Railways' own timetable service, as stations of their own beside Kav's: each train's platform and delay in minutes. No map position (the railway gives only the last and next station). Kav's own train stops and live times are not replaced. Asks `rail-api.rail.co.il` with the public key its website sends, so it is Israel Railways' service you are using, not Kav's. Not yet tested on a device. |
| Israel Railways planner (מתכנן רכבת ישראל) | Plans train trips with Israel Railways' own timetable service in a results tab of its own beside Kav's: walks to the nearest stations, then the railway's trains between them, with changes at stations. Trains only, scheduled times only (live delays as the railway reports them). Asks `rail-api.rail.co.il` with the public key its website sends, so it is Israel Railways' service you are using, not Kav's. Not yet tested on a device. |
| Leave early (צא מוקדם) | A switch under a stop's line alerts: tells you when to leave to catch the next departure, by how long it takes you to walk there (set by hand or measured once from your location), plus extra minutes of your own, set once in the extension's settings, if you want the heads-up earlier. A notification a minute before you must leave, with Kav closed too, moved by the live time; filter by lines, days and hours. Nothing leaves the phone. Written from the idea of Kav pull request 123. |
| Manual plan (תכנון ידני) | Build a route yourself, line by line (Kav issue 129): add the lines you want to take, each with the stop you get on and the stop you get off at, and see the next departures of your line at the boarding stop and everything leaving the transfer stop, with live times where Kav has them. Show on the map marks the stops and links them on Kav's Live map; a line's row opens Kav's own line page. Or pick a line as the destination and get a route to any of its stops, not a specific one: its stops come from Kav's public weekly timetable file (downloaded from GitHub, refreshed about weekly), and the routes to them from Kav's own planner, so those searches go to Kav's server as any search does. The chain itself uses only what is on the phone. Open it from its row on Home or pin it as a tab. Not yet tested on a device. |

A search sends its start and end points and the time to `api.transitous.org`, and your phone's address as any request
does. It does not go to Kav's server. A route with a line or stop that has no ministry number is left out, not shown wrong.
The pace and "fewer changes" planner settings, arrive-by and the route types you pick are passed on.

It started as a pull request to Kav (ImNoammm/Kav#114) and is an extension at the maintainer's suggestion.

Problems go to this repository's issues, not to Kav.

## For developers

One folder per extension in `extensions/`: its `manifest.json` and Java or Kotlin under `src/`. The kit's `kavx` builds
them into one bundle (`.kavb`). `.github/workflows/check.yml` builds and checks them on every push; running
`.github/workflows/release.yml` from the Actions tab with a tag (or pushing one, `git tag v1 && git push origin v1`)
builds them again and attaches the bundle to a GitHub Release. Raise `release` and `version` in the manifest first.

## License

GPL-3.0. See [LICENSE](LICENSE).
