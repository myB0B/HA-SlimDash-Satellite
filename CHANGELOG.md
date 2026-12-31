# Changelog

What changes in each stable version of SlimDash Satellite, the newest first. The test versions (`-dev`) have their own
notes on the [releases page](https://github.com/myB0B/HA-SlimDash-Satellite/releases).

## 0.6.3 (in development)

**New**
- *Screen · Brightness* sets the brightness by day from Home Assistant; 0 follows Android. Until now, only the *Screen* light did.
- The *Standby · Start now* button starts standby at once.
- *Wake · Light inverted* wakes the screen when the room gets dark, instead of when it lights up.
- *Dashboard · Page* (before: *Dashboard*) also offers each view of the dashboards, as *Standby · Dashboard* does. It is now in the configuration of the device, next to the address; its entity ID does not change on devices already added. The same list is in the local menu: *Screen dashboard*.

**Changed**
- The resolution of the camera also applies to its live view in Home Assistant, not only to the RTSP video. Still images and motion detection keep 640x480.
- *Sound · Level* appears in Home Assistant once the microphone has been enabled, and *Bluetooth · Devices heard* once the proxy has listened.
- The camera entities appear in Home Assistant once the camera has given a picture. The first time, turn it on in the local menu of the device.

**Fixed**
- After a page that is not of SlimDash, choosing a dashboard in the list works again.
- Sensors, battery and Bluetooth that Android declares but the device does not have no longer appear as "unknown" in Home Assistant, which removes the old entities by itself. This helps wall panels and TV boxes.
- A camera that Android declares but the device does not have no longer appears, nor *Battery · Power source* on a device without a battery.
- *Camera · Motion* is no longer "unknown" until the first movement.
- Devices connected by cable only are discovered by Home Assistant, find Home Assistant during the setup, and show their address in the local menu and in *Device · IP address*.
- A device whose network comes after the app, at boot, is announced as soon as it is connected.
- The speaker plays `https://` media on Android 4.4, and from servers whose certificate you accepted in the app. Thanks to [@rydzus](https://github.com/rydzus) ([#2](https://github.com/myB0B/HA-SlimDash-Satellite/issues/2)).
- On Android 4.4, the app reaches `https://` servers that accept only recent encryption (AES-GCM, TLS 1.3), for the speaker and the list of dashboards.
- During an announcement, the speaker shows as playing in Home Assistant, which reported an error before. Thanks to [@rydzus](https://github.com/rydzus) too.

## 0.6.2 (2026-12-21)

**New**
- The standby page has its own zoom: *Standby · Zoom* in Home Assistant, *Screensaver zoom* in the local menu. It follows the zoom of the dashboard until you set it.

**Fixed**
- With *Wake · Camera*, the delay before standby starts when *Camera · Motion* turns off. Before, the screen could go to standby at that very moment.

## 0.6.1 (2026-12-20)

**New**
- The local menu is divided into sections, with clearer names. It follows the changes made from Home Assistant.
- Numbers (zoom, delay, brightness, thresholds…) are set with a slider or typed, instead of chosen in a list.
- *App · Versions offered* chooses between the stable versions (default) and the test versions.
- The zoom can be set to the nearest 1 %.

**Fixed**
- The digits of the PIN are hidden while you type them.
- The zoom also applies to the standby page.
- The keypad no longer covers the number you type.
- A crash of the standby page no longer closes the app (Android 8 and later).

## 0.6.0 (2026-12-19)

First public version, for Android 4.4 and later.

- Shows SlimDash dashboards full screen, with standby, screensaver and kiosk options.
- Appears in Home Assistant as an ESPHome device: sensors, screen, speaker, messages, camera and live video.
- Tells when a new version is available; you download and install it yourself.
