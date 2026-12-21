# Screensaver Agenda

![The agenda card over a photo screensaver: three race weekend sessions across Saturday and Sunday, each with a date block, an accent bar, its time and a countdown](docs/screenshot.png)

A [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) plugin that shows upcoming events from one or more Home Assistant calendars in a corner, along an edge or in the center of the screensaver, over the Immich slideshow or any other mode.

> [!NOTE]
> This plugin was created with assistance from AI (Claude Code). Every change is tested and reviewed. See [Tested devices](#tested-devices) for the hardware it has run on.

## Installation

### Community Plugins (Recommended)

Screensaver Agenda is listed in [Community Plugins](https://kiosksatellite.com/plugins/). Use the button below to open it in your Kiosk Satellite and install it.

[![Install in Kiosk Satellite](https://kiosksatellite.com/img/badges/plugin-add.svg)](https://kiosksatellite.com/redirect/plugin/?repository=jtscott/ks-screensaver-agenda)

Or search for `Screensaver Agenda` in **Settings > Plugin Manager > Browse plugins** in Kiosk Satellite.

### Manual

1. Open **Settings > Plugin Manager** in Kiosk Satellite and turn on **Enable Plugins**.
2. Choose **Add plugin**, paste `https://github.com/jtscott/ks-screensaver-agenda` and choose **Preview**.
3. Review the plugin and choose **Trust and install**.

Then open the plugin's settings and add your calendars under **Calendars**.

## Support

If this plugin is useful to you, you can support its development here:

[![Sponsor on GitHub](https://img.shields.io/badge/Sponsor-GitHub-EA4AAA?logo=githubsponsors&logoColor=white)](https://github.com/sponsors/jtscott) [![Donate with PayPal](https://img.shields.io/badge/Donate-PayPal-00457C?logo=paypal&logoColor=white)](https://www.paypal.com/donate/?hosted_button_id=N34GTJYSF8WDW)

## Requirements

> [!WARNING]
> **Version 2.5.0 is the last that works with Kiosk Satellite before 2026.11.1**, and 2.3.0 the last before 2026.10.35. From 2.6.0 the card follows the Clock screensaver's Night colors, so Kiosk Satellite 2026.10.40 and later refuse to install or update to it on an older release. Update Kiosk Satellite first, or stay on 2.5.0.

**Kiosk Satellite 2026.11.1 or later.** Native overlays arrived in 2026.10.13, list settings and `visibleWhen` in 2026.10.23, plugin calls to Home Assistant in 2026.10.25, plugin choices in list rows, which the Calendar picker uses, in 2026.10.35, and the Clock screensaver's Night colors for plugins (`screensaver.appearance`) in 2026.11.1. From 2026.10.36 the picker also shows a hint before the calendars are listed. KS 2026.10.32 added a built-in **Up next** screensaver widget that covers the rest of today. This plugin adds the coming days.

**The kiosk's calendars need a Kiosk Satellite release after 2026.12.16** (`getCalendars` and `calendars.state`), and following a profile switch at once needs one after 2026.12.27 (`user.state`). On older releases **Calendars from: The kiosk's calendars** shows the calendars chosen below, and the status says so.

**Hiding during Now Playing needs Kiosk Satellite 2026.11.10 or later.** That release added the `nowPlaying` appearance field. Earlier versions keep showing the agenda over the player. The minimum KS version remains 2026.11.1.

## Tested devices

| Model | Codename | Android | Supported firmware fingerprint | Kernel | Status |
| --- | --- | --- | --- | --- | --- |
| Meta Portal 10-inch (2nd generation) | omni | 10 | `Facebook/omni_prod/omni:10/QKQ1.210213.001/3051355900018050:user/prod-keys` | 4.9.227-perf+ | Tested |

Running it on something else? Open an issue or a pull request with your device's row. With ADB connected, this prints the codename, Android version, firmware fingerprint and kernel:

```sh
adb shell 'getprop ro.product.device; getprop ro.build.version.release; getprop ro.build.fingerprint; uname -r'
```

## How it works

- **The plugin reads the calendars itself.** It runs `calendar.get_events` for each calendar in **Calendars**, one call per calendar, through Kiosk Satellite's own Home Assistant connection (the `ha` capability). It needs no token and no helper sensor. It reads at start, when the calendar list or **Days ahead** changes, and when the card appears with the screensaver or **Show preview**. While the screensaver or preview shows, it also reads every 10 minutes on a Home Assistant `time_pattern` trigger, since plugins have no timer of their own. It unsubscribes once both have ended, so an idle kiosk makes no calls beyond the reads at start and on settings changes.
- **Or it follows the kiosk's calendars.** With **Calendars from** set to **The kiosk's calendars**, the plugin reads the calendars under KS's **Settings > Calendar** (`getCalendars`) and follows them (`calendars.state`): their order, chip names and colors, leaving out a calendar its chip hides and, while another profile or Guest is active, a personal calendar kept private under **Settings > Users & Roles**. It takes the first 6. It reads no calendar until KS answers, so the calendars chosen below never show first. A calendar that leaves, or a chip that hides one, takes its events off the card at once; only a new calendar is read again, and a color or name change just redraws. A profile switch reads the list again (`user.state`). If KS's answer fails or times out, the plugin tries again, waiting 1 s, then 2, 4 and up to 30 s. With no calendars to show, the card hides.
- **One calendar's limits stay its own.** KS caps each answer at 32 KB. A calendar whose events (descriptions included) go over shows an error in the plugin's status naming that calendar, and the others still show.
- **Auto-refresh needs an admin Home Assistant user.** Home Assistant only lets admin users subscribe to triggers. If Kiosk Satellite signs in as a non-admin user, the plugin's status says "Auto-refresh stopped", and the card updates only when the screensaver or preview starts or a calendar setting changes.
- **It shows one native overlay** while the screensaver runs and hides it when the screensaver ends.
- **It hides during Now Playing** when KS supplies the visibility flag described above, including while a paused player remains on screen or the player shares the screen. Background playback alone does not hide the agenda. Its refresh trigger stops while hidden and resumes with a calendar read when the player closes. **Show preview** still shows the card.
- **Alarms.** On KS 2026.11.30 or later, the agenda hides during the kiosk alarm’s sunrise and ringing phases. Snooze or Stop lets it return when the screensaver is still active, unless KS reports hidden widgets, a blank screen or Now Playing. If the first alarm read fails, the plugin reports that it is waiting and retries until KS supplies a phase. **Show preview** overrides this. On earlier KS versions, keep the agenda clear of the alarm controls. KS does not report when **Skip** appears before an alarm on the Clock or Weather Mood face. Position the card clear of **Skip** if you use it. KS 2026.11.36 also does not report the Black screensaver’s **Hide all extras** setting.
- **Taps.** By default taps pass through the agenda to KS. With **When tapped**, a tap on the card can open KS’s calendar or a selected launcher app. Taps outside the card follow KS’s dismissal settings. With **Only chosen people dismiss it** enabled, an outside tap leaves the screensaver up.
- **It stays current on its own.** The card redraws on each minute, so countdowns and finished events stay right between reads.
- **It dims with the Clock at night.** While the Clock screensaver shows its Night colors, the card's white text, icons and every calendar's color take the night text color, on glass in the Flip style's card color or the night background, at the same **Background opacity**. White and the calendar colors come back when night ends. If the Clock's **Hide widgets and At a Glance** clears its face at night, or the screen is blanked (Night mode's black screen-off, or the screen-off timer), the card hides too and stops its refresh trigger, then reads the calendars again when the widgets or the screen come back; **Show preview** still shows it.

The layout follows [Calendar Card Pro](https://github.com/alexpfau/calendar-card-pro) (see [Credits](#credits)). Each day gets a date block (Wed / 21 / OCT). Each event gets an accent bar in its calendar's color and shows:
- its calendar's icon, if set
- its title
- its time with a clock icon: "6:30 PM - 8:00 PM" or "All day", then its calendar's name, if set
- how far off it is, on the right: now, in 5 hours, tomorrow, in 2 days

All-day events come first. An overnight or multi-day event appears once, under today. Every one of these parts can be switched off under **Display**.

## Settings

| Setting | Default | Notes |
| --- | --- | --- |
| Calendars from | Chosen below | **Chosen below** reads the calendars in **Calendars**. **The kiosk's calendars** follows **Settings > Calendar** instead, as under [How it works](#how-it-works). Needs a Kiosk Satellite release after 2026.12.16 |
| Calendars | None | Up to 6 calendars. The **Calendar** picker lists only your Home Assistant calendars, up to 200 by name, read while the settings page is open; **Refresh** reads them again. Each has a **Name** (after the time, e.g. "6:30 PM - 8:00 PM · Alice"), an **Icon** (before the title), a **Color**, and a **Hide events** list of title filters. An empty name or icon shows nothing. With **The kiosk's calendars**, a row for one of them adds its name (otherwise its chip name shows), icon and **Hide events** filters; its color is not used, and a row for a calendar KS does not show is ignored |
| Title | Family | Empty for none |
| Days ahead | 3 | Today included |
| Maximum events | 5 | |
| When there are no events | Hide the card | Or a message: No upcoming events, All done for today, Nothing planned, Enjoy your free time, or **Custom** with your own **Message**. It shows when nothing is left within Days ahead, such as after today's last event, and only once every calendar has been read for the current settings, so a pending or failed read never passes for an empty calendar |
| Show location | Off | On its own line under the time |
| Date column | On | Off shows a Today / Tomorrow / date heading above each day instead |
| Date alignment | Center | Left, Center or Right. Shown while Date column is on |
| Accent bar | On | One per event, in its calendar's color |
| Show end time | On | |
| Clock icon | On | Also the location's map pin |
| Relative time | On | now, in 5 hours, tomorrow, in 2 days |
| Title lines | 2 | 1 keeps each title on one line, ending in "…" when it does not fit. 2 or 3 let long titles wrap first |
| Text sizes | 12 / 15 / 34 / 13 / 13 / 17 / 14 / 14 sp | Title, weekday, day number, month, day heading, event title, time and location, relative time. Each shows only while its text does. Size scales them all |
| Clock format | 12-hour | |
| Position | Top left | Where this card sits: a corner, the middle of an edge, the center, or **Custom**. It is not a Kiosk Satellite widget, so **Settings > Screensaver > Widgets** does not place it. Pick a spot those widgets leave empty |
| X, Y | 24, 24 dp | Shown for **Custom**: the card's distance from the left and top edges of the screen, such as just under the clock widget. Kiosk Satellite keeps the card on screen. Typed number fields on Kiosk Satellite 2026.10.35 or later, sliders before |
| Size | 100% | |
| When tapped | Wake the screen | Or **Open Kiosk Satellite's calendar**, or **Open an app** |
| App | None | Shown for **Open an app**: the apps under **Settings > App Launcher > Apps** that Kiosk Satellite lets plugins open, listed while the settings page is open. Needs Kiosk Satellite 2026.10.39 or later |
| Maximum width | 0 (no limit) | The widest the card may be, in dp of screen. Long titles wrap within **Title lines** and end in "…", and the time line shortens |
| Background opacity | 55% | 0 draws text only |

**Show preview** and **Hide preview** (plugin actions) display the card without the screensaver, for placing it.

With **The kiosk's calendars**, the plugin's status says:

| Status | Meaning |
| --- | --- |
| Reading the kiosk's calendars… | Waiting for KS's answer. Nothing shows yet |
| 4 events from 3 calendars from Kiosk Satellite | Read and following KS. "6 of 8 calendars" when KS shows more than 6 |
| Kiosk Satellite shows no calendars | Every calendar is off or hidden by its chip, or none is set up. The card hides |
| The kiosk's calendars need Kiosk Satellite after 2026.12.16; showing the calendars chosen below | An older KS. The rows under **Calendars** show instead |

### Hide selected events

Open a calendar under **Calendars**, then **Hide events > Add filter**. Add up to 16 rules per calendar. An event is hidden when **any** rule matches its title; other calendars keep their own rules. Existing calendars have no filters until you add them.

| Match | Text example | Hides titles such as |
| --- | --- | --- |
| Prefix | `Private:` | `Private: Dentist` |
| Prefix | `personal-` | `personal-shopping` |
| Suffix | `-personal` | `Dentist-personal` |
| Contains | `[private]` | `Dentist [private] tomorrow` |
| Prefix | `🔒` | `🔒 Dentist` |
| Contains | `👦` | `School trip 👦` |

Use your own words, punctuation or emoji. Matches ignore letter case; brackets and other characters are literal, not regular expressions or wildcards. For a tag, include its brackets, such as `[private]`. Spaces at the ends are ignored, repeated spaces and line breaks match a single space, and a blank rule does nothing. Text and emoji presentations of the same symbol match (for example, `❤` and `❤️`); skin tones and joined emoji stay distinct when included in the filter.

A short marker can match part of a longer word or emoji sequence: Contains `👦` also matches `👨‍👩‍👦`. Use a full tag or emoji when you want a more specific rule.

Filters apply to the screensaver and preview, before **Maximum events**, so hidden events do not take another event's place. Editing a filter updates the card from its cached answers without reading the calendars again. If every event is hidden, **When there are no events** decides whether to hide the card or show a message. A message still needs successful answers covering every selected calendar and **Days ahead**.

## Data and privacy

The plugin reads the alarm phase locally from KS, and with **The kiosk's calendars** the calendar list under **Settings > Calendar** and when the active profile changes (the `host.read` capability). It keeps none of it beyond memory. It uses the existing KS connection and account for Home Assistant. While its settings page is open, it renders one template that lists your calendar entities for the Calendar picker. It sends `calendar.get_events` for the calendars you list and, while the screensaver or preview shows, one `time_pattern` trigger subscription for the 10-minute refresh. It makes no network connections of its own, stores nothing outside Kiosk Satellite's plugin settings, and sends no data anywhere else.

**Hide events only affects this plugin's card and preview.** Home Assistant still sends the full calendar answers, which stay in memory so changing a filter can restore events. Filters do not reduce KS's 32 KB answer limit. Kiosk Satellite's own calendar, including the calendar opened by **When tapped**, and other dashboards can still show those events.

## Credits

- [Calendar Card Pro](https://github.com/alexpfau/calendar-card-pro) by Alex Pfau inspired the card's layout: the date column, the accent bars and the countdowns. No code is shared; this plugin draws natively on Android.
- [Kiosk Satellite](https://github.com/jxlarrea/kiosk-satellite) by Javier Larrea, whose [plugin SDK and tools](https://github.com/jxlarrea/kiosk-satellite-plugins) (Apache-2.0) are in `sdk/` and `tools/`.

## Development

Needs JDK 17+, Python 3 and an Android SDK with platform 35 and build-tools.

Maintenance follows a two-week cycle; see [MAINTENANCE.md](MAINTENANCE.md) for its scope and rules.

```sh
export JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home
export ANDROID_HOME=$HOME/Library/Android/sdk
python3 tools/test.py
python3 tools/build.py --android-platform 35
```

For testing a local build, install `dist/screensaver-agenda-<version>.zip` with **Plugin Manager > Developer Tools > Install from ZIP**, on the kiosk or in the remote admin. Then enable it.

### Checks on a device for 2.7.3

- With preview off on KS 2026.11.30 or later, enable the plugin while a test alarm is already ringing. The alarm controls should remain visible and tappable. Snooze, let it ring again and stop it. Check that the cards return only when the screensaver is still active and otherwise allows them. Repeat with sunrise enabled and with the Clock’s night widgets hidden.
- During a test alarm, start and end **Show preview**. Only the explicit preview should put cards over the alarm.
- Compare an outside tap with **Only chosen people dismiss it** off and on (KS 2026.11.32+). With the lock on and no chosen person present, an outside tap must leave the screensaver up. Check both a pass-through agenda and one set to open the calendar. Record how KS handles the calendar action while locked.

### Checks on a device for 2.7.1

- Turn on **Launch Now Playing when music starts playing**, let the screensaver open for the music, then stop playback from Home Assistant. KS closes the player and ends the session: the card must not appear on the way back to the dashboard.
- With a Clock screensaver running, start music so Now Playing takes over, then pause it and wait for KS to put the player away: the card must come back over the Clock. Repeat at night with **Hide widgets and At a Glance** on: it must stay hidden. Closing the player with its own button ends the screensaver instead, and the card must not appear on the way out.
- At night with the Clock's widgets showing, dismiss the screensaver: the card must go without turning white first.

### Checks on a device for 2.7.0

- Add several **Hide events** rules to one calendar: Prefix `Private:`, Suffix `-personal`, and Contains `[private]` or an emoji. Save and reopen its editor to check that all rules remain. Matching timed and all-day events must disappear from the screensaver and preview, while another calendar with no rules keeps its events.
- With **Maximum events** at 1, hide the earliest event and check that the next allowed event appears. Remove the filter and check that the original returns immediately. Hide every event and check both **Hide the card** and an empty-agenda message.

- Turn **Date column** off with a short day heading and long event titles. Titles must use the event column's width, with **Accent bar** both on and off. Repeat with **Maximum width** at 0, 400 and 2500, and **Size** at 100% and 200%; turn Date column back on to check alignment.
- On KS 2026.11.10 or later, open Now Playing over an active screensaver. The agenda must hide and return when the player closes. With Now Playing controls on, pause playback: the agenda must stay hidden while the paused player remains visible, then return when KS closes it after its pause timeout. With controls off, pausing can close the player and restore the agenda. Music playing in the background must not hide it.
- Enable the plugin while Now Playing is already open. Only **Show preview** should show the card. End the preview, close the player into a night Clock with widgets hidden, then dismiss the screensaver; the card must stay hidden throughout.

Releases are built by GitHub Actions: publishing a GitHub release tagged `vX.Y.Z` runs `.github/workflows/build.yml`, which tests, builds and attaches the manifest, ZIP and checksum. The tag sets the version.

`sdk/` and `tools/` come from the official [kiosk-satellite-plugins](https://github.com/jxlarrea/kiosk-satellite-plugins) repository (Apache-2.0), last refreshed 2026-12-20. `tools/community_plugins.py` adds one change: it checks each DEX file's declared size and reads at most its declared size, so a small compressed JAR cannot expand in memory before it is refused, and it refuses a forged size or broken data as an invalid JAR. To refresh again, copy its `sdk/` and `tools/` over these, keep that change and its test, and set the test list in `tools/test.py` back to `agenda.ks.AgendaTest`.
