# נגישות (Accessibility)

Personal extension for Kav 5.2 or newer (API 5, minKav 48). Answers Kav issue #152: one-handed map zoom.

Double-tap the map, keep the finger down on the second tap and slide: up zooms in, down zooms out (Settings › Extensions › נגישות can flip it, change how far one zoom level takes, or turn it off). The map zooms about the spot you touched.

## How it works

Kav's maps handle their own gestures and the extension API has no map camera, so this puts a see-through view over Kav's screen (`part.screen.overlay`). It takes a touch only when the touch starts over a map, and hands every event on to Kav unchanged. The second touch of a double tap is held back until it moves. Lifted or moved sideways, it goes to Kav as it was. Moved up or down, Kav gets a pinch made of two synthetic fingers around the touch, spread or closed as the finger slides. Touches that don't start over a map never reach it.

## Limits

- Not tested on a device or emulator. Built and verified with `kavx` only.
- It looks for the map as a visible surface under the finger. A double-tap-and-slide that starts on a card or list sitting over the map zooms the map instead of scrolling.
- One slide zooms about three levels at most; slide again for more.

## Build

```sh
kavx bundle . --out Gils-Extension.kavb
kavx verify Gils-Extension.kavb
```

GPL-3.0, see LICENSE.
