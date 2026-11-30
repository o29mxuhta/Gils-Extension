# Transitous planner for Kav

An extension for [Kav](https://kavapp.link), the open-source transit app. Made and published by me, not by Kav.

[![Add to Kav](add-to-kav.svg)](https://kavapp.link/add-source?github=o29mxuhta/Gils-Extension)

To add this source by hand: in Kav open Settings, Extensions, Sources, the plus, and enter `o29mxuhta/Gils-Extension`.
The extension comes in off: switch it on. Needs Kav 5.2 or newer (API 5).

## What is here

| Extension | What it does |
|---|---|
| Transitous planner | Plans trips with [Transitous](https://transitous.org) (MOTIS 2) in a results tab of its own beside Kav's, using Israel's ministry timetable. Scheduled times only: no live times, fares or alerts. |
| Dev Key | For development purposes: a settings field for a Kav server key, kept only on the phone. |
| Extra Privacy (אקסטרה פרטיות) | Fewer requests to Kav's server from a line's page: route shapes are kept on the phone and drawn from there (offline too), and Kav doesn't ask for a line's live bus positions while the line has no more service today. Hooks Kav's own request method, so a Kav update can break it. Needs Kav 5.1 or newer. |
| Accessibility (נגישות) | One-handed map zoom: double-tap the map, keep the finger down on the second tap and slide up to zoom in or down to zoom out. Works by watching touches that start on a map and handing a pinch to Kav. Not yet tested on a device. Needs Kav 5.2 or newer. |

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
