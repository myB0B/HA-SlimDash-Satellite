# SlimDash Satellite

![SlimDash Satellite: old phones and tablets become Home Assistant dashboards](logodoc.jpg)

**Turn an old Android tablet or phone into a wall dashboard and a real Home Assistant device.**

SlimDash Satellite is the Android companion of [SlimDash](https://github.com/myB0B/HA-SlimDash), the Home Assistant
app (add-on) that publishes light versions of your dashboards for old devices. It does two things:

1. **It shows a SlimDash dashboard full screen**, with standby, night mode, kiosk options and automatic recovery.
2. **It makes the device a Home Assistant device**: battery, light, motion, camera, speaker, screen and settings appear
   as entities through the ESPHome integration.

It runs on **Android 4.4 and later**, so devices the official Companion app no longer supports get a second life.

> **Beta.** Version 0.6.2. Tested on a Samsung Galaxy Tab 3 7.0 (Android 4.4.2) and a Xiaomi Redmi 9A
> (Android 11, MIUI). Other devices should work, but have not been tried.

## Contents

- [How it works](#how-it-works)
- [Requirements](#requirements)
- [Installation](#installation)
- [First start](#first-start)
- [Updates](#updates)
- [Adding the device to Home Assistant](#adding-the-device-to-home-assistant)
- [The local menu](#the-local-menu)
- [Dashboard](#dashboard)
- [Kiosk](#kiosk)
- [Screen, standby and night](#screen-standby-and-night)
- [Waking the screen](#waking-the-screen)
- [Camera and live video](#camera-and-live-video)
- [Sound](#sound)
- [Messages on the screen](#messages-on-the-screen)
- [Bluetooth proxy](#bluetooth-proxy)
- [Battery care](#battery-care)
- [Entity reference](#entity-reference)
- [HTTPS and certificates](#https-and-certificates)
- [Permissions, privacy and security](#permissions-privacy-and-security)
- [Xiaomi devices (MIUI)](#xiaomi-devices-miui)
- [Troubleshooting](#troubleshooting)
- [Known limits](#known-limits)
- [Repository layout](#repository-layout)
- [Building](#building)
- [License](#license)

## How it works

```
Home Assistant ── SlimDash (port 8099) ──── dashboard page ────▶ SlimDash Satellite (full screen)
       │                                                                  │
       └──── ESPHome integration ◀── encrypted, port 6053 ── sensors, camera, speaker, settings
```

- The app speaks the **ESPHome native API**. Home Assistant connects to the device, as it does to any ESPHome device:
  no MQTT, no custom integration, and **no Home Assistant token stored on the device**.
- There is nothing to flash or compile in ESPHome. The ESPHome Device Builder is not needed.
- The connection is encrypted with a key made by the app.
- The app has no account, no cloud, no advertising and no statistics. It only goes out to the Internet to look for its
  own [updates](#updates), which you can turn off.

## Requirements

| | |
|---|---|
| Android | 4.4 (API 19) or later |
| Home Assistant | with the ESPHome integration (included in Home Assistant) |
| SlimDash | installed, with at least one dashboard published |
| Network | the device and Home Assistant on the same local network, by Wi-Fi or by cable |

Network ports:

| Port | Direction | Use |
|---|---|---|
| 8099 TCP | device → Home Assistant | SlimDash pages |
| 6053 TCP | Home Assistant → device | ESPHome API |
| 5353 UDP | multicast (mDNS) | discovery, in both directions |
| 8554 TCP | viewer → device | live video, only while the camera is on |
| 443 TCP | device → GitHub | updates of the app (optional) |

Some functions depend on the Android version or the hardware. What a device cannot do is left out: a tablet without a
proximity sensor, for example, has no proximity entity.

| Function | Needs |
|---|---|
| Dashboard, sensors, standby, speaker, messages | Android 4.4 |
| Swallowing the swipe that opens the notification shade | Android 4.4 to 7.1 |
| Closing the notification shade as soon as it opens | Android 11 or earlier |
| Bluetooth proxy | Android 5 and Bluetooth Low Energy |

## Installation

1. Download the APK of the [latest version](https://github.com/myB0B/HA-SlimDash-Satellite/releases/latest), and open it on
   the device. From a computer, you can also run `adb install` with the APK file.
2. Android asks you to allow installation from this source: accept it.
3. Open **SlimDash Satellite**.

The app is not on the Play Store, which no longer accepts apps made for Android 4.4.

On Android 4.4, the browser of the device can no longer open GitHub. Download the APK on a computer, then copy it to the
device by USB or with `adb`.

**Uninstalling erases everything**, including the ESPHome key: after a new installation, the device is a new one for Home
Assistant.

## First start

An assistant opens, with one subject per page. **Back** and **Next** are always at the bottom, and you can change
everything later.

1. **Welcome.** Choose the language of the app.
2. **Connect to SlimDash.** The app looks for Home Assistant on the network. Pick it, or type its address (for example
   `192.168.1.10`; the port 8099 is added). If you set `access_key` in SlimDash, the app then asks for it.
3. **Choose the dashboard** from the list SlimDash publishes. With *Another one*, type its name: the end of its address,
   `kitchen` in `http://192.168.1.10:8099/kitchen`.
4. **Name the device**, as Home Assistant will show it.
5. **Protect the settings** with a PIN (optional, 4 to 8 digits). Set one if visitors or children can reach the device.
6. **Keep the app running** (Android 6 and later). The page lists the Android settings this device needs, ticks the ones
   already in order, and opens the others:
   - *Autostart*, on Xiaomi devices;
   - *Display over other apps*, on Android 10 and later: without it, the dashboard does not come back by itself after a
     restart, unless the app is the [home screen](#kiosk);
   - *No battery optimisation*: without it, Android may stop the app after a while.
7. **Add it to Home Assistant.** The page shows the **ESPHome encryption key**, as text and as a QR code. The device can
   already be found by Home Assistant: see [below](#adding-the-device-to-home-assistant). *Use another key* makes a new
   one, or takes one you have.

## Updates

The app looks on GitHub for a new version once a day, and tells you about it. **It never downloads or installs anything
by itself.**

- **In Home Assistant**, *App · Update* shows the installed version, the new one and what it brings. Its **Install** button
  only downloads the update to the device, which then shows a message.
- **On the device**, the *App updates* section of the local menu has a button that looks for a new version, then downloads it, then installs it.

The installation is always done by hand, on the device: press *Install version…* in the *App updates* section of the local menu, and confirm. The
first time, Android asks you to allow SlimDash Satellite to install apps. Settings and key are kept.

**On Xiaomi devices**, press **Open** at the end of the installation, not *Done*: MIUI removes the *Autostart* permission
at each update, so the app cannot start again by itself. Then allow it again: local menu, *Kiosk mode*, *Start the app at
boot*.

To stop the daily search, turn off *App · Check for updates*. You can still look for a version from the local menu, or
install an APK yourself over the installed app.

This works on Android 4.4 too, although the system can no longer connect to GitHub: the app brings what is missing.

The [changelog](CHANGELOG.md) tells what changes in each version.

### Test versions

*App · Versions offered* (*Type of versions* in the local menu) chooses what the app looks for:

- **Stable** (default): the versions published from the `main` branch;
- **Dev**: also the test versions published from the `dev` branch, such as `0.6.3-dev3`. They are newer and less tested.

Android does not go back to an older version. When you return to *Stable*, the device keeps its test version until a newer
stable one is published.

## Adding the device to Home Assistant

1. Open **Settings > Devices & services**. The device appears as discovered, under `slimdash-<name>`.
2. Select **Add** and enter the encryption key. Scanning the QR code with your phone saves you typing it.

If it is not discovered, add the **ESPHome** integration by hand with the device's IP address and port 6053. The top of
the local menu shows this address, for Wi-Fi as for a cable.

**Give the device a fixed IP address** in your router: the live video and the manual setup use it.

### Names and languages

The app is in **English and French**, and follows Android unless you choose a language in the local menu. The names of
the entities follow the language of the app. Entity names start with their family (*Screen*, *Standby*, *Wake*…), so
related settings stay together in Home Assistant.

The values of lists (*Black screen*, *Portrait*…), the log and the names of actions stay in English in every language,
so that your automations keep working.

Home Assistant builds an entity ID when it first sees the entity, from its name **at that time**. The examples below use
a device named *Kitchen* added in English; yours may differ.

## The local menu

**Tap the top left corner 5 times within 3 seconds.** If you set a PIN, it is asked for; after 5 wrong PINs, the menu
stays locked for one minute.

Almost everything can be set from Home Assistant too. The menu is for what must be done on the device, and for when the
network is down.

The first page shows the address and the version of the device, *Reload the dashboard* and *Standby now*. The settings are in
sections; one that your device cannot use is not shown, nor is the wake-up by a sensor that never gave a value. Numbers are set
with a slider, or typed in the field beside it. Changes made from Home Assistant appear at once.

| Section | Contents |
|---|---|
| Dashboard shown | Screen dashboard (a dashboard, a view or another address) · Change the SlimDash server · Dashboard zoom · Certificate of the server (HTTPS only) |
| Display and brightness | Screen rotation · Brightness · Brightness at night and on the screensaver · Night hours |
| Standby | What standby shows · Allow turning the screen off · Delay before standby · Screensaver dashboard · Screensaver zoom |
| Automatic wake-up | Someone comes close · The device moves · The room lights up · Noise · The camera sees movement, with their thresholds |
| Camera and video | Enable the camera · Camera used (front or back) · Address, sound, resolution and FPS of the video |
| Microphone and Bluetooth | Measure the noise level · Relay Bluetooth to Home Assistant |
| Kiosk mode | Block the Android bars · Set the app as the Android home screen · Start the app at boot (Xiaomi only) · Leave kiosk mode |
| Device and connection to Home Assistant | Device name, ESPHome key and PIN · App language · Open the Android settings · Restart the app |
| App updates | New version of the app · Check for updates every day · Type of versions (Stable or Dev) |

**Leave kiosk mode** allows swipes again and gives Android its own home screen back. Home Assistant stays connected. Open
the app again to come back.

## Dashboard

- **Changing the dashboard:** use the *Dashboard · Page* list in Home Assistant, or *Screen dashboard* in the local menu. The
  list has every dashboard, then each of its other views as *dashboard · view*.
- **Another page:** type its address in *Dashboard · Address*, or choose *Other address…* in the local menu. The page must start with `http://` or `https://`; it does not have to be a SlimDash page.
- The access key of SlimDash is never sent to Home Assistant. If you type the address of a dashboard of the same
  SlimDash, the app adds the key by itself.
- **New dashboards** appear in the list within 15 minutes, or after a restart of the app.
- **Zoom** goes from 50 to 200 %, for the dashboard; the standby page follows it until you set its own zoom. **Rotation** can follow Android, follow the sensor, or be fixed, upside down included.
- **When SlimDash is unreachable**, the app shows a waiting page and tries again by itself, after 5 seconds at first,
  then up to every 60 seconds. It also tries at once when the network is back.
- **Auto reload** reloads the page at a regular interval. It is off by default; it helps old devices that slow down
  after days. *Clear cache and reload* is there for a page that stays outdated.
- *Screen · Capture* is a camera entity that gives a picture of the page shown, handy to check a device from afar.

Show another dashboard when the alarm is armed:

```yaml
triggers:
  - trigger: state
    entity_id: alarm_control_panel.home
    to: armed_away
actions:
  - action: select.select_option
    target:
      entity_id: select.kitchen_dashboard_page
    data:
      option: Security
```

## Kiosk

- The page takes the whole screen, with no Android bars. The screen stays on.
- The app starts with the device and after an update, and starts again if it crashes. After several crashes within a
  minute, it stops trying.
- **Block swipes** keeps the notification shade closed. Up to Android 7.1 the swipe is swallowed (from Android 6, this
  needs the permission to display over other apps). From Android 8 to 11 the shade is closed as soon as it opens. From
  Android 12, apps can no longer do this.
- **Home screen** declares the app as a launcher: the Home button comes back to the dashboard, and Android shows it at
  startup. Android asks which home screen to use.

This keeps honest users on the dashboard. It is not a locked kiosk for a public place: Android's own full lock (Device
Owner mode) is not supported.

## Screen, standby and night

The device appears as a **light** named *Screen*: turning it on shows the dashboard, turning it off starts standby, and
its brightness is that of the screen. Two more entities do the same: *Screen · Brightness* sets the brightness by day (0
follows Android), and the *Standby · Start now* button starts standby. If the camera wakes the screen, a movement in front
of it soon ends this standby.

### Standby modes

| Mode | What you see | Good to know |
|---|---|---|
| **Black screen** (default) | A black page at the lowest brightness | Wakes at once; sensors and camera go on. The backlight stays slightly on with an LCD screen. |
| **Screensaver** | Another page, at the dim brightness | A dashboard or a view of SlimDash, or any address. Without a page, the screen is black. |
| **Screen off** | Nothing: the screen is really off | Saves the most. First use *Allow turning the screen off* in the local menu. |

For the screensaver, choose a page in *Standby · Dashboard*. The list has every dashboard, then each of its other views
as *dashboard · view*: a tablet can show a weather view in standby and come back to its usual page when touched. For any
other page, type an address in *Standby · Address*. Both select the screensaver mode.
*Standby · Zoom* sets the zoom of this page; until you change it, it follows *Screen · Zoom*.

**Screen off** needs Android's *device admin* permission. The app uses it only to turn the screen off, and gives it back
when you choose another mode. If you use that mode, set Android's screen lock to *None*. Without the permission, the
screen is black instead.

**Standby · Timeout** is the time without a touch before standby, in seconds: 5 to 14400 (4 hours), or 0 for never. What
wakes the screen starts this time again. With *Wake · Camera*, the screen stays on while *Camera · Motion* is on, and the
time starts when it turns off.

**The power button** works as usual: Home Assistant sees the screen go off. A screen turned off this way stays off when
a sensor detects something. The button, Home Assistant, a message or the end of the night turn it on again.

### Night

With *Night · Enabled*, the device goes to standby at the start time (22:00 by default) and wakes at the end time
(07:00). In between, a touch wakes it at the **dim brightness** (10 % by default), and it goes back to standby after the
timeout, or after 60 seconds if you set none.

## Waking the screen

A touch, Home Assistant and a message always wake the screen. The first touch only wakes it: it does not press a button
of the page. These sources can be added, all **off by default**:

| Source | Wakes when | Setting |
|---|---|---|
| Proximity | a hand or a person comes close, usually a few centimetres | |
| Vibration | the device is touched or moved | |
| Light | the light rises above a level: someone turned the lamp on | threshold, 1 to 10000 lx (50); can be inverted |
| Camera | something moves in front of the camera | sensitivity, 1 to 100 % (50): higher detects more |
| Sound | the sound gets louder than a level | threshold, 20 to 90 dB (65) |

With *Wake · Light inverted*, the screen wakes when the light falls below the threshold instead: someone turned the lamp
off, or night comes. A fall in the 3 seconds after standby starts does not count, as it can come from the screen itself.

*Wake · Camera* turns the camera on by itself; it appears in Home Assistant with the other camera entities, once
[the camera has given a picture](#camera-and-live-video). *Wake · Sound* needs *Sound · Microphone enabled* to be on. Android asks for
the permission on the device the first time.

Wake the screen from a motion sensor you already have:

```yaml
triggers:
  - trigger: state
    entity_id: binary_sensor.kitchen_motion
    to: "on"
actions:
  - action: light.turn_on
    target:
      entity_id: light.kitchen_screen
```

## Camera and live video

**The first time**, turn the camera on in the local menu of the device (*Camera and video*), and allow it if Android asks.
Its entities appear in Home Assistant once it has given a picture, because some wall panels declare a camera they do not
have. From then on, Home Assistant can turn it on and off.

The camera is **off by default**. *Camera · Enabled* turns on three things together:

- **motion detection**: *Camera · Motion* stays on for 10 seconds after the last motion;
- **pictures** for Home Assistant, in the *Camera* entity;
- **live video** for other programs, at:

```
rtsp://<device address>:8554/video
```

The **resolution** applies to this video and to the live view of the *Camera* entity in Home Assistant, while one of them is
open: the picture stops for a moment when the camera changes size. The rest of the time, for motion detection and still
images, the camera stays at 640x480.

While the video is being watched, the screen shows a red **● Camera live**.

| Setting | Values |
|---|---|
| Lens | front (default) or back, when the device has both; also used for motion detection |
| Resolution | 320x240, 640x480 (default), 1280x720, 1920x1080, among those the camera has |
| FPS | 1 to 15 (10) |
| Sound | off by default; sends the sound of the microphone with the video |

Open the video in **VLC** (*Media > Open network stream*), **Frigate**, or Home Assistant's **Generic Camera**
integration. A web browser cannot open it. Format: H.264 video and AAC sound, over TCP or UDP, for 3 viewers at most.

> **The video has no password.** Anyone on your local network can watch while the camera is on, and listen while its
> sound is on. Do not open port 8554 to the Internet. Tell the people who live there.

Advice:

- Start with 640x480. High resolutions are heavy for old devices: if the picture is jerky, lower the resolution or the
  FPS.
- A delay of one or two seconds often comes from the player. In VLC, lower the *network caching*; below 500 ms, the
  picture may stutter.
- From Android 11, camera and microphone go on with the screen off only if the app has been on the screen since it
  started.

## Sound

**Speaker.** The *Sound · Speaker* media player plays sounds, music from the Home Assistant media library and speech.
An announcement pauses the music, which then goes on. The volume is Android's media volume.

```yaml
action: tts.speak
target:
  entity_id: tts.piper
data:
  media_player_entity_id: media_player.kitchen_sound_speaker
  message: The washing machine is done.
  language: en_US
```

Set `language` to one your speech engine has: without it, the voice may be that of another language.

**Sound level.** *Sound · Microphone enabled* (off by default) gives the sound level in dB. It is not calibrated: use it
to compare, not to measure. Only the level is worked out; the sound is neither recorded nor sent.

## Messages on the screen

Two actions show a message over the dashboard, and wake the screen. Replace `kitchen` with the name of your device, in
lower case, with `_` instead of spaces and dashes.

```yaml
action: esphome.slimdash_kitchen_show_message
data:
  title: Doorbell
  message: Someone is at the door.
  duration: 30
```

```yaml
action: esphome.slimdash_kitchen_clear_message
```

- `title`, `message` and `duration` are all required. `title` can be empty: `""`.
- `duration` is in seconds. With `0`, the message stays until someone touches it.
- A new message replaces the one shown. *Message · Shown* tells whether one is on the screen.

## Bluetooth proxy

The device can pass the Bluetooth advertisements it hears to Home Assistant, as an ESPHome Bluetooth proxy does. It
extends the range of Home Assistant to the room where the device hangs. Use it for:

- sensors that broadcast their values: thermometers, hygrometers, plant sensors…
- presence and room location of tags, watches and phones, with an integration made for it.

The device **only listens**. Devices that need a connection, such as locks or button pushers, do not work through it.

To use it, turn on *Bluetooth · Proxy*, in Home Assistant or in the local menu. Android requires the **location to be on
and allowed** for Bluetooth scans. The app never reads the position. It needs Android 5 and Bluetooth Low Energy; the
entities are missing on other devices. *Bluetooth · Devices heard* counts those heard in the last minute.

## Battery care

A battery kept full and warm for months tends to swell. If the charger is on a smart plug, the supplied
[blueprint](blueprints/automation/slimdash_satellite_charge.yaml) keeps the battery between two levels.

| Setting | Default |
|---|---|
| Start charging at | 20 % |
| Stop charging at | 80 % |
| Stop charging above (optional temperature sensor) | 40 °C |
| Charge when not heard from for | 15 min (0: never) |

To install it, copy the file to `config/blueprints/automation/slimdash_satellite/` in Home Assistant, reload the
automations, then create an automation from it in **Settings > Automations & scenes > Blueprints**.

**A swollen battery is dangerous.** Stop using a device whose screen lifts or whose back bulges.

## Entity reference

Names are given in English and French. The *ID* is fixed in the app and never changes with the language; it appears in
ESPHome tools, not in Home Assistant.

Entities marked * exist only if the device has the hardware. Android sometimes declares a sensor or a battery that is not
there (wall panels, TV boxes…), so the sensors and the battery appear in Home Assistant with their **first value**, and
stay from then on. In the same way, *Sound · Level* appears once the microphone has been enabled, and *Bluetooth · Devices
heard* once the proxy has listened. The **camera** entities appear once the camera has given a picture: see
[Camera and live video](#camera-and-live-video). Home Assistant removes the entities that the app no longer lists.

### Screen and dashboard

| English | French | Type | ID | Notes |
|---|---|---|---|---|
| Screen | Écran | light | `screen_light` | on: dashboard, off: standby |
| Screen · On | Écran · Allumé | binary sensor | `screen` | |
| Screen · Capture | Écran · Capture | camera | `screen_capture` | picture of the page |
| Screen · Rotation | Écran · Rotation | select | `rotation` | Follow Android, Auto-rotate, Portrait, Landscape, Portrait (upside down), Landscape (upside down) |
| Screen · Brightness | Écran · Luminosité | number | `brightness` | 0 (as Android) to 100 %, by day |
| Screen · Zoom | Écran · Zoom | number | `zoom` | 50 to 200 % |
| Dashboard · Page | Dashboard · Page | select | `dashboard` | dashboards and their views |
| Dashboard · Address | Dashboard · Adresse | text | `url` | any `http://` or `https://` address |
| Dashboard · Current address | Dashboard · Adresse affichée | sensor | `current_url` | |
| Dashboard · Shown | Dashboard · Affiché | binary sensor | `dashboard_shown` | off when another app is in front |
| Dashboard · Reload | Dashboard · Recharger | button | `reload` | |
| Dashboard · Auto reload | Dashboard · Rechargement auto | number | `auto_reload` | seconds: 0 (never) or 10 to 86400 |
| Dashboard · Clear cache and reload | Dashboard · Vider le cache et recharger | button | `clear_cache` | |
| Message · Shown | Message · Affiché | binary sensor | `message_shown` | |

### Standby, night and wake

| English | French | Type | ID | Notes |
|---|---|---|---|---|
| Standby · Start now | Veille · Mettre en veille | button | `standby_now` | same as turning *Screen* off |
| Standby · Mode | Veille · Mode | select | `standby_mode` | Black screen, Screensaver, Screen off |
| Standby · Dashboard | Veille · Dashboard | select | `standby_dashboard` | None, dashboards and their views |
| Standby · Address | Veille · Adresse | text | `screensaver_url` | page of the screensaver |
| Standby · Zoom | Veille · Zoom | number | `standby_zoom` | 50 to 200 %; follows *Screen · Zoom* until set |
| Standby · Timeout | Veille · Délai | number | `standby_timeout` | seconds: 0 (never) or 5 to 14400 |
| Standby · Dim brightness | Veille · Luminosité réduite | number | `dim_brightness` | 1 to 100 % |
| Night · Enabled | Nuit · Activée | switch | `night_mode` | |
| Night · Start | Nuit · Début | time | `night_start` | |
| Night · End | Nuit · Fin | time | `night_end` | |
| Wake · Proximity * | Réveil · Proximité | switch | `wake_on_proximity` | |
| Wake · Vibration * | Réveil · Vibration | switch | `wake_on_motion` | |
| Wake · Light * | Réveil · Lumière | switch | `wake_on_light` | |
| Wake · Light threshold * | Réveil · Lumière, seuil | number | `wake_light_threshold` | 1 to 10000 lx |
| Wake · Light inverted * | Réveil · Lumière, inversée | switch | `wake_light_inverted` | wakes when the light falls below the threshold |
| Wake · Camera * | Réveil · Caméra | switch | `wake_on_camera_motion` | turns the camera on |
| Wake · Camera, sensitivity * | Réveil · Caméra, sensibilité | number | `motion_sensitivity` | 1 to 100 % |
| Wake · Sound * | Réveil · Son | switch | `wake_on_sound` | |
| Wake · Sound threshold * | Réveil · Son, seuil | number | `wake_sound_threshold` | 20 to 90 dB |

### Camera, sound and Bluetooth

| English | French | Type | ID | Notes |
|---|---|---|---|---|
| Camera * | Caméra | camera | `camera` | |
| Camera · Enabled * | Caméra · Activée | switch | `camera_enabled` | |
| Camera · Motion * | Caméra · Mouvement | binary sensor | `motion` | |
| Camera · Lens * | Caméra · Objectif | select | `camera_lens` | Front, Back |
| Camera · Resolution * | Caméra · Résolution | select | `webcam_resolution` | |
| Camera · FPS * | Caméra · FPS | number | `webcam_fps` | 1 to 15 |
| Camera · Sound * | Caméra · Son | switch | `camera_sound` | |
| Sound · Speaker | Son · Haut-parleur | media player | `speaker` | |
| Sound · Microphone enabled * | Son · Micro activé | switch | `sound_sensor` | |
| Sound · Level * | Son · Niveau | sensor | `sound_level` | dB, not calibrated |
| Bluetooth · Proxy * | Bluetooth · Proxy | switch | `bluetooth_proxy` | |
| Bluetooth · Devices heard * | Bluetooth · Appareils entendus | sensor | `bluetooth_devices` | in the last minute |

### Sensors and battery

| English | French | Type | ID | Notes |
|---|---|---|---|---|
| Sensor · Light * | Capteur · Lumière | sensor | `illuminance` | lx |
| Sensor · Proximity * | Capteur · Proximité | binary sensor | `proximity` | |
| Sensor · Vibration * | Capteur · Vibration | binary sensor | `moved` | |
| Sensor · Pressure * | Capteur · Pression | sensor | `pressure` | hPa |
| Sensor · Temperature * | Capteur · Température | sensor | `temperature` | °C, air |
| Sensor · Humidity * | Capteur · Humidité | sensor | `humidity` | % |
| Battery * | Batterie | sensor | `battery` | % |
| Battery · Charging * | Batterie · En charge | binary sensor | `charging` | |
| Battery · Power source * | Batterie · Alimentation | sensor | `power_source` | AC, USB, Wireless, Battery, Other |
| Battery · Temperature * | Batterie · Température | sensor | `battery_temperature` | °C |
| Battery · Voltage * | Batterie · Tension | sensor | `battery_voltage` | V |
| Battery · Health * | Batterie · Santé | sensor | `battery_health` | Good, Overheat, Dead, Over voltage, Failure, Cold |

### Device and app

| English | French | Type | ID | Notes |
|---|---|---|---|---|
| Device · Wi-Fi signal * | Appareil · Signal Wi-Fi | sensor | `wifi_signal` | dBm |
| Device · IP address | Appareil · Adresse IP | sensor | `ip_address` | |
| Device · Uptime | Appareil · Durée de fonctionnement | sensor | `uptime` | s |
| Device · CPU load * | Appareil · Charge CPU | sensor | `cpu_load` | %, when Android lets apps read it |
| Device · Free memory | Appareil · Mémoire libre | sensor | `ram_free` | MB |
| Device · Free storage | Appareil · Stockage libre | sensor | `storage_free` | GB |
| Device · Android version | Appareil · Version Android | sensor | `android_version` | |
| App · Version | Application · Version | sensor | `app_version` | |
| App · Update | Application · Mise à jour | update | `app_update` | Install only downloads: see [Updates](#updates) |
| App · Check for updates | Application · Rechercher les mises à jour | switch | `check_updates` | once a day |
| App · Versions offered | Application · Versions proposées | select | `update_channel` | Stable or Dev: see [Test versions](#test-versions) |
| App · Restart | Application · Redémarrer | button | `restart` | |
| App · Block swipes | Application · Bloquer les balayages | switch | `block_swipes` | |
| App · Home screen | Application · Écran d'accueil | switch | `launcher` | |

## HTTPS and certificates

SlimDash is normally reached over plain `http://` on the local network. If yours is behind an HTTPS proxy, type its full
address, for example `https://slimdash.example.com`.

If Android does not recognise the certificate (self-signed, or too recent for an old Android), the app shows its details
and its SHA-256 fingerprint and asks you. Accept it only if it is your server.

- The choice is made on the device only, for that server and that certificate.
- If the certificate changes, the app refuses it and asks again.
- To review or forget it, use *Certificate of…* in the local menu.

The speaker uses these accepted certificates too. Android 4.4 lacks the encryption that recent servers want, so there the
app makes the HTTPS connections of the speaker and of the search for dashboards itself, up to TLS 1.3. The pages are still
loaded by Android's own web view: if one does not open over HTTPS, use `http://`.

## Permissions, privacy and security

| Permission | Why | When |
|---|---|---|
| Network, Wi-Fi, start at boot, permanent notification | Show the dashboard, stay connected to Home Assistant | Always |
| Display over other apps | Block swipes (up to Android 7.1), show the dashboard after a reboot (Android 10 and later) | Optional |
| Device admin | Turn the screen off | Only for the *Screen off* mode |
| Install apps | Open Android's installer for an update you downloaded | Only when you install an update |
| Camera | Motion, pictures, live video | Only when you turn the camera on |
| Microphone | Sound level, sound of the video | Only when you turn them on |
| Location, nearby devices | Required by Android for Bluetooth scans | Only for the Bluetooth proxy |

- Camera, microphone and Bluetooth are **off until you turn them on**. One exception: if Android already allows the camera
  (always the case before Android 6), the app opens it for a few seconds at most when it starts, to check that it exists.
  That picture is neither kept nor sent, and this stops once the camera has worked.
- Nothing is recorded on the device. The app sends nothing about you or your home outside your network. To look for an
  update, it asks GitHub for the latest version, as a browser would: GitHub sees your Internet address and the name of
  the app. Pages you choose to display from the Internet follow their own rules.
- Android refuses an update that is not signed with the same key as the installed app.
- The connection to Home Assistant is encrypted (Noise protocol). The PIN is stored as a salted hash, not in clear.
- Anyone who administers your Home Assistant can turn on the camera and the microphone of the device, once Android has
  given the app the permissions. Keep this in mind for a bedroom.
- The live video has no password and is not encrypted: see [Camera and live video](#camera-and-live-video).
- Old Android versions no longer get security updates. Keep these devices on a trusted or isolated network, and do not
  use them for anything else. If you isolate them, leave the [ports](#requirements) open between them and Home Assistant.

## Xiaomi devices (MIUI)

MIUI limits apps more than plain Android does. In the settings of the app, allow:

- **Autostart**: otherwise the dashboard does not come back after a reboot. The local menu opens the right page.
  **MIUI removes it at each update of the app**: allow it again afterwards.
- **Show on lock screen** and **Display pop-up windows while running in the background**, under *Other permissions*:
  otherwise the dashboard may stay behind the lock screen.
- **Battery saver: no restrictions.**

**MIUI can reset the first two when the app is updated.** Check them after each update. If a lock page still has to be
swiped away, set the screen lock to *None*.

## Troubleshooting

| Problem | Try this |
|---|---|
| The device is not discovered | Check that both are on the same network, and that the router does not isolate Wi-Fi devices or block multicast. A device connected by cable only needs version 0.6.3 or later. Otherwise add ESPHome by hand with the IP address and port 6053. |
| Home Assistant refuses the key | Open *Device name, ESPHome key and PIN* in the local menu and enter the key shown there. A new installation makes a new key. |
| "SlimDash is unreachable" | Check that SlimDash is started, and open the same address in a browser of the same network. |
| "Access denied by SlimDash (HTTP 403)" | Check `access_key` and `allowed_networks` in the options of SlimDash. |
| The list of dashboards is empty | Type the name of the dashboard. It is the end of its address. |
| The page is outdated or badly drawn | Press *Clear cache and reload*. Old Android versions have an old web engine: see the rendering options of SlimDash. |
| The dashboard does not come back after a reboot | Allow *Display over other apps*, or make the app the home screen. On Xiaomi, allow *Autostart*. |
| The device becomes unavailable at night | Take the app out of battery optimisation, and keep Wi-Fi on during sleep in Android's Wi-Fi settings. |
| "Screen off" gives a black screen | Use *Allow turning the screen off* in the local menu. |
| Motion is hard to detect | Raise *Wake · Camera, sensitivity*, and give the room some light. |
| The camera picture is black or missing | Check that the camera is on and allowed, that nothing covers it, and that the right lens is selected. |
| The video does not open | Use VLC, not a browser. Check that the camera is on, and that no more than 3 viewers are connected. |
| "This did not work" when looking for an update | The device needs access to the Internet, and the right date and time. |
| The voice has the wrong accent | Set `language` in `tts.speak`. |
| A sensor or the battery is missing in Home Assistant | It appears with its first value. If it never does, Android gives the app no value for it. |
| The battery shows although the device has none | Its Android makes up a complete battery, which the app cannot tell from a real one: disable the entities in Home Assistant. |
| The camera entities are missing in Home Assistant | Turn the camera on once in the local menu, and allow it. |
| A button is "unknown" | Home Assistant shows this until the button is pressed for the first time. |
| Few or no Bluetooth devices | Turn on the location of the device, and allow it for the app. |
| You forgot the PIN | Uninstall the app and install it again: its settings are erased. |

**Log.** The ESPHome integration can show the app's log in Home Assistant: open the device's integration entry, choose
to subscribe to logs from the device, and enable debug logging. With a computer:

```
adb logcat -s SlimDashSatellite
```

When you report a problem, give the model, the Android version and the version of the app. Remove addresses and keys from
the log first.

## Known limits

- No voice assistant (Assist) on the device.
- No full kiosk lock (Device Owner mode).
- Updates are installed by hand, on the device.
- The app cannot stop the charge by itself: this takes a smart plug.
- On some devices, the system stops Bluetooth scans when the screen goes off. The app starts them again, after a gap
  that was about 20 seconds in our tests.
- The web engine is that of the device. On Android 4.4 it is frozen at Chromium 30; pages that are not made for such
  old engines will not work.

## Repository layout

| Path | Contents |
|---|---|
| `app/` | The Android app (Kotlin, no AndroidX interface library) |
| `esphome-api/` | The ESPHome native API server: protocol, encryption, entities. Plain Kotlin, usable without Android |
| `CHANGELOG.md` | What changes in each version |
| `blueprints/` | The Home Assistant blueprint for battery charge |
| `tools/test_client.py` | A test client that connects as Home Assistant does |
| `tools/make_icons.py` | Makes the app's icons from `logo.jpg` |

## Building

You need **JDK 21** and the **Android SDK** (platform 36, build tools 36.1.0). Android Studio is not required.

1. Make a file `local.properties` at the root with the path of your SDK:

   ```
   sdk.dir=/path/to/Android/Sdk
   ```

2. Build:

   ```
   ./gradlew :app:assembleDebug
   ```

The APK is in `app/build/outputs/apk/debug/`. On Windows, an optional `build.root` in `local.properties` moves the
build folder elsewhere, for example out of a synchronised folder.

`assembleRelease` makes the smaller published version. It is signed only if `local.properties` has a line
`signing.properties=/path/to/signing.properties`, a file that gives `storeFile`, `storePassword`, `keyAlias` and
`keyPassword`. An APK you sign with another key cannot replace the published one: uninstall it first.

In a fork, add `-PupdateRepo=owner/name` so that the app looks for updates in your repository.

To test the ESPHome server without an Android device, start the demo server, then the client:

```
./gradlew :esphome-api:runDemo -PdemoArgs="16053 plain"
pip install aioesphomeapi
python tools/test_client.py 127.0.0.1 16053 --commands
```

## License

SlimDash Satellite is free software under the **GNU Affero General Public License v3 or later**.

Copyright (C) 2026 myB0B

It comes with no warranty, to the extent permitted by law.

Third-party libraries, each under its own license:

| Library | Use | License |
|---|---|---|
| [JmDNS](https://github.com/jmdns/jmdns) | discovery on the network | Apache 2.0 |
| [ZXing](https://github.com/zxing/zxing) | QR code of the key | Apache 2.0 |
| [Bouncy Castle](https://www.bouncycastle.org) | encryption, HTTPS on Android 4.4 | MIT-style |
| [AndroidX MultiDex](https://developer.android.com/build/multidex) | support of Android 4.4 | Apache 2.0 |
| [desugar_jdk_libs](https://github.com/google/desugar_jdk_libs) | support of old Android versions | GPL v2 with Classpath Exception |
| [Kotlin](https://kotlinlang.org) standard library | language | Apache 2.0 |

SlimDash Satellite is an independent project. It is not affiliated with Home Assistant, ESPHome, or the Open Home
Foundation.
