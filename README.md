<!-- 3.0 - Copyright (C) 2026 Stouthart. All rights reserved. -->

# Lock your headphones to LDAC at its best, and play any app past the mixer

A small Android app for music over Bluetooth that does two jobs. **LDAC Lock** sets your headphones' **LDAC** connection to its highest quality, or to a lower fixed one where the air is busy, and checks what the encoder actually runs. Android starts every LDAC connection at adaptive quality, which lowers the bit rate whenever the connection gets busy, and on Samsung phones a plain change of the quality setting doesn't even reach the encoder. With **Auto lock** on, that happens by itself as the headphones connect. **Audio relay** takes a music app's sound past Android's mixer: where the mixer runs at a fixed rate, as at 48 kHz for music at 44.1 kHz, Intact plays the app's sound on a direct output at the app's own rate, so it isn't resampled. Nothing leaves the device; no ads, no account, and nothing beyond Android itself: the app is about 175 KB.

<p align="center"><img src="docs/screenshot-legion.jpg" width="400" alt="Intact on a Lenovo Legion Tab held upright, in dark mode: Intact's padlock icon and its name in green, and the gear, in its head; Noble FoKus Prestige Encore, a headset at 100%; Current codec, LDAC with the Hi-Res badge, Previous, Pause and Next, 44.1 kHz 32-bit · Stereo, and under it Direct 44.1 kHz in green and Vol 73% in gray; Locked · quality not readable on this device, in gray beside a check; the LDAC Lock card, open, with LDAC 44.1 kHz 32-bit · 909 kb/s under its title, Auto lock on On, Recommended sample rate dimmed with 44.1 kHz chosen, Playback quality on 909 kb/s, Lock now, and Last lock 08:20 · took 4.4 s; the Audio relay card, closed, saying Relaying Spotify in green; and Lenovo's pen button at the screen's right edge"></p>

This is **version 3.0**. The [release notes](RELEASE.md) list what each version changed.

## What it sets

| Device                  | LDAC encoder                      | Intact sets                       | Why that rate                                                                                 |
| ----------------------- | --------------------------------- | --------------------------------- | --------------------------------------------------------------------------------------------- |
| Samsung Galaxy (One UI) | In the Bluetooth stack (software) | 44.1 kHz, 24-bit, 909 kb/s        | The mixer follows the codec, so music at 44.1 kHz isn't resampled at all                      |
| RedMagic                | In the audio chip (hardware)      | 48 kHz, 24-bit, 990 kb/s          | The mixer runs at a fixed 48 kHz, so LDAC at 48 kHz avoids a second resample back to 44.1 kHz |
| Lenovo Legion Tab       | In the audio chip (hardware)      | 48 kHz, 32-bit, 990 kb/s          | The mixer runs at a fixed 48 kHz, as RedMagic's does                                          |

These are the defaults, at LDAC's top quality: 990 kb/s at 48 and 96 kHz, 909 kb/s at 44.1 and 88.2 kHz. **Sample rate** in the LDAC Lock card sets 44.1, 48, 88.2 or 96 kHz instead; a rate the headphones don't offer falls back to 44.1 or 48 kHz. Mind the mixer: on Samsung it follows the codec, so above 44.1 kHz the phone resamples 44.1 kHz music; RedMagic's and Lenovo's stay at 48 kHz, so there any other rate adds a resample in the audio chip, unless the music plays past the mixer, as with **Audio relay**.

Where LDAC offers 32-bit but no 24-bit, the lock uses 32-bit instead, and the screen checks for that depth.

**Playback quality**, below it, sets the top quality (the default) or the one below it: 660 kb/s at 48 and 96 kHz, 606 kb/s at 44.1 and 88.2 kHz. That one is for places where the air is busy, such as an office full of headphones and Wi-Fi, and the top quality keeps dropping out. It's your choice: Intact never switches quality by itself. At 606 or 660 kb/s, 44.1 or 48 kHz is the better choice: 88.2 and 96 kHz spread the same bit rate over twice the frequency range.

## Requirements

- **Android 14** or newer, on a phone or tablet with a 64-bit ARM processor
- Headphones with **LDAC**
- **adb** on a computer, to grant one permission once (recommended, see [Installation](#installation)), and for [Audio relay](#audio-relay), to start the relay after each restart of the device
- To build it yourself: **JDK 21**, the **Android SDK** command-line tools with `platforms;android-37.0` and `build-tools;37.0.0`, and the **Android NDK**, whose compiler builds the app's one C file. The project brings its own Gradle.

Developed and tested on a **Samsung Galaxy S25 Edge** (One UI 9, Android 17), a **RedMagic Astra** (REDMAGIC OS 11, Android 16) and a **Lenovo Legion Tab** (ZUI 18.5, Android 17), with Noble FoKus Prestige Encore and FoKus Amadeus headphones. Other Samsung and RedMagic devices should work alike. On other devices Intact detects which kind of encoder they have and picks the matching method, but that is untested. So are Android 14 and 15: the method was worked out on Android 16 and 17, and an older Bluetooth stack may behave or report differently.

## Installation

Download `Intact-3.0.apk` from the [latest release] and open it on the device; Android asks to allow installing apps from that source first. Or install it from a computer with the device connected over USB or wireless debugging:

```bash
adb install Intact-3.0.apk
```

Then grant the one permission an app can't ask for itself:

```bash
adb shell pm grant nl.stouthart.intact android.permission.DUMP
```

`DUMP` lets Intact read the encoder's real state and tell a software encoder from a hardware one; [Permissions](#permissions) says why that matters.

### Building it yourself

```bash
git clone https://github.com/Stouthart/Intact.git
cd Intact
echo "sdk.dir=$ANDROID_HOME" >local.properties   # the SDK's location
./gradlew assembleDebug
adb install app/build.nosync/outputs/apk/debug/app-debug.apk
```

A release build, `./gradlew assembleRelease`, needs the release key, named in a `keystore.properties` beside the project, and stops without it.

The build looks for the NDK's compiler where Homebrew puts it on a Mac (`brew install --cask android-ndk`). Elsewhere, name the folder that holds the NDK's `clang` in `local.properties`:

```bash
echo "ndk.bin=/path/to/ndk/toolchains/llvm/prebuilt/linux-x86_64/bin" >>local.properties
```

`./gradlew test` runs the unit tests of the dump readers, the rate fallback and the quality names, the lock verdict, the wait for the stream to sleep after a pause, the wait for the codecs to be agreed on after a connection, when and at which rate Auto lock locks, when a saved detection still holds, which app the mixer plays where and at what rate, what plays to a USB DAC, who may connect to the relay, which app it takes and when it lets go of one, which rates it tells of, how often the output's rate is looked at again, when its count of underruns starts over, how the head's names share its width, and of the direct output's silence ahead of the sound and when it plays, of 16-bit samples packed as 24-bit, and of when an output is kept for the next stream, on the computer.

Your build is signed with your own debug key, the release APK with mine. Android won't update one with the other, so uninstall the downloaded app before installing your own build, and grant `DUMP` again afterward. For Audio relay, start the relay again too.

[latest release]: https://github.com/Stouthart/Intact/releases/latest

## Setup

1. Open **Intact** and allow **Nearby devices**. Refused, **Allow access** on the card asks again, or opens Android's page for Intact once Android no longer asks.
2. With the headphones connected, tap **Pair with Intact** and confirm the system dialog. Android lets an app change the headphones' codec only after this companion-device pairing, and tells it of their connections only then; repeat it for each pair.

On a Lenovo Legion Tab, also choose **LDAC** under Developer options › **Bluetooth audio codec**, with the headphones connected: without that, LDAC isn't available at all.

## LDAC Lock

Tap **Lock now**. Intact works on the headphones Android is playing to; with two pairs connected, the other is left alone. Headphones without LDAC are left alone too: the lock says **these headphones don't support LDAC** and changes nothing, rather than detour to a codec it couldn't come back from. Right after a connection Android drops a codec change until the headphones and the device have agreed on their codecs: the lock waits for that, up to 5 seconds, or says **headphones still connecting**.

- **Samsung (software encoder):** it switches to AAC and back to LDAC, at 44.1 kHz or the chosen **Sample rate**, with 32-bit and then 24-bit, each at the chosen **Playback quality**. The detour makes the phone reopen the stream, which a plain LDAC change doesn't do on Samsung, and the 32 → 24-bit step makes the stack pass the quality on. Music pauses for about a second and a half. Samsung resets LDAC on every connection: lock once per connection, or let Auto lock do it.
- **RedMagic (hardware encoder):** one LDAC change to 48 kHz or the chosen **Sample rate**, 24-bit, at the chosen **Playback quality**, and only with playback paused: a change while music plays leaves the audio chip silent, sometimes until the headphones reconnect. The Bluetooth stream stays awake for about 3 seconds after a pause, so a tap right after one waits for it to sleep, for up to 5 seconds, and then locks; with `DUMP`, which tells a paused app from a playing one. While music plays, or without `DUMP`, a tap only shows **Pause playback first**. The setting stays across reconnects.
- **Lenovo Legion Tab (hardware encoder):** one LDAC change to 48 kHz or the chosen **Sample rate**, at the chosen **Playback quality**, and only with playback paused, as on RedMagic, but at 32-bit, the depth its LDAC offers. It resets LDAC on every connection: lock once per connection, or let Auto lock do it.

The wait, up to 5 seconds after a tap and up to 10 for Auto lock, includes its playback reads. If playback can no longer be read, or the wait expires, no codec change is sent. With no music app to ask, as right after a restart, the lock waits the same way while Android reports nothing playing.

### Auto lock

With **Auto lock** on, Android tells Intact when headphones it is paired with connect, also while the app is closed, and locks follow by themselves:

- **As they connect:** a lock at **Sample rate**, unless their report says LDAC holds there already. It waits for the codecs to be agreed on and, on a hardware encoder, for the stream to sleep, as after the system's sounds right after a connection.
- **As the music's rate changes:** **Sample rate** follows the music that plays, as told under [The screen](#the-screen), and where LDAC runs at another rate, a lock goes there. A lock that failed at a rate isn't tried again while that music plays, as a lock may pause it; once music at another rate has played, it is.
- **The music pauses and plays on:** on a hardware encoder, Auto lock pauses the music app, with the key a headset's button sends, locks once the stream sleeps, which it waits for up to 10 seconds, and has it play on, to the same headphones alone: if they went meanwhile, the music stays paused rather than start on the speaker. An app that doesn't take that key, as some video apps, plays on, and its lock is given up after those 10 seconds: stop it yourself, tap **Lock now**, and play on.

While Auto lock is on, **Sample rate** shows where the music put it, dimmed: no tap moves it. A lock Android doesn't let start from the background says **not allowed in the background** under **Lock now**.

Swiping Intact away from the recent apps leaves Auto lock on: nothing of Intact runs while the headphones are away, as Android starts it only while they're connected. **Off** stops it.

## The screen

| Status line                                        | Meaning                                                                                                                  |
| -------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------ |
| `Locked · 909 kb/s`                                | The encoder runs at the last lock's rate, bit depth and quality, read from the encoder itself                            |
| `Not locked · 330 kb/s`                            | LDAC, but the encoder runs adaptive, or at another rate, bit depth or quality than the last lock's                       |
| `Locked · quality not readable on this device`     | Rate, bit depth and the reported quality match; the audio chip, on RedMagic and Lenovo, doesn't report what it runs     |
| `Not verified · not readable on this device`       | Samsung with `DUMP`: the encoder's state couldn't be read this time, so the quality is unknown; lock again               |
| `Not verified · needs the DUMP permission`         | Without `DUMP`, rate and bit depth match, but nothing reads the encoder or tells which one the device has; grant `DUMP`  |
| `… · checked 08:06`                                | While music plays: the encoder as read at that time, as Android still reports the same codec                             |
| `Not verified · checked after playback`            | While music plays, with no read for the codec Android reports now: it's read once playback stops                         |
| `Not locked`                                       | Another codec, rate or bit depth; on RedMagic and Lenovo also another reported quality                                   |

At the top, the headphones' name and kind, and their battery when they report it to the device, such as **Headset · 80%**, in orange from 15% down.

**Current codec** shows the codec, with **Hi-Res** for LDAC, and its rate, depth and channels; it shows once Android has a codec for the headphones. A line under the format names the rate the music plays at, and the mixer's where it differs, and its color says what that means beside LDAC's rate: green for no resample, orange for one that **Sample rate** avoids, gray for one nothing changes. Music above 96 kHz is gray with LDAC at the rate **Sample rate** moves to for it, as no setting does better. TalkBack reads the same in words. After the rate, in gray, the headphones' media volume, in percent of its range, such as `Direct 44.1 kHz · Vol 24%`; on Samsung of its fine volume, 150 steps rather than 15. It follows the volume as it changes, with `DUMP`.

On RedMagic and the Legion Tab the mixer runs at 48 kHz, whatever LDAC's rate. While music plays through it, the line names the rate its app hands it over at, and the mixer's where the two differ: `Audio 44.1 kHz · mixer 48 kHz` in gray with LDAC at 48 kHz, as the mixer resamples that music once whatever is set, and in orange with LDAC at another rate, which adds a second resample that setting 48 kHz avoids. Music at 48 kHz gets `Audio 48 kHz`, in green with LDAC at 48 kHz. With nothing playing the line is `Mixer 48 kHz` alone, in orange while LDAC is at another rate. While an app plays past the mixer on a direct output to the headphones, as Intact's own relay does, the line tells of that stream instead: `Direct 44.1 kHz`, in green with LDAC at that rate, in orange with LDAC at another. A direct output whose player is paused doesn't count.

On Samsung the mixer follows the codec, so with `DUMP` the line tells of the music that plays through it, at the rate its app hands it to Android: `Audio 44.1 kHz`, in green with LDAC at that rate, in orange with LDAC at another, as the mixer then resamples the music to LDAC's rate. A notification or a call beside the music doesn't count, nor, on any device, a sound loaded whole before it plays, such as a click or a game's effect. With nothing playing there is no line on Samsung.

Where the music plays to a USB DAC, the card shows the DAC instead, also with Bluetooth off: its own name, as `Cayin RU7` where Android calls it `USB-Audio - Cayin RU7 Playback`, **USB DAC** under it, **USB** where the codec stands, Play/Pause, Previous and Next, and while music plays, with `DUMP`, what plays to it: `Direct 44.1 kHz` in green on a direct or bit-perfect output, `Audio 48 kHz` in green through a mixer at the music's rate, `Audio 44.1 kHz · mixer 48 kHz` in gray where the mixer resamples it, as **Sample rate** changes nothing there. After the rate, the DAC's media volume as Android has it, in percent of its steps. The LDAC Lock card, which is for headphones, closes meanwhile and says **No headphones connected**, without its arrow; it opens again for them where it was open.

**Sample rate** follows the music this line tells of. On a direct output or through Samsung's mixer it moves to the music's rate by itself, where the headphones take LDAC at that rate, so the next lock leaves no resample. For music above 96 kHz, which LDAC doesn't carry, it moves to the highest rate of the same family that they take: 88.2 or 44.1 kHz for 176.4 and 352.8, 96 or 48 kHz for 192 and 384. Through RedMagic's or Lenovo's mixer it moves to the mixer's 48 kHz, the one rate that adds no resample there. Its label then reads **Recommended sample rate**, and reads **Sample rate** again once you pick a rate yourself, other headphones take over, or music plays at a rate the headphones don't take. With Auto lock off, it never locks by itself.

In the **Current codec** panel, a round **Play/Pause** button shows while a music app plays or waits, as a paused one does, with **Previous** and **Next** beside it where the row has room. Play comes first: where the row is short of room, on a narrow screen or at a large font size, the **Hi-Res** badge gives way to it, and a long codec name ends in an ellipsis. They send the keys a headset's buttons send, so Pause pauses before a lock where one needs that. With `DUMP` the button follows the app that gets the keys; without, it shows **Pause** only while something plays, as **Play** might start an app nobody meant.

Above **Lock now**, **Auto lock**, **Sample rate** and **Playback quality** each are a row of choices on one track, with a pill that slides to the one you tap: Sample rate's four rates, and Playback quality's two, which show their bit rate at the chosen rate, such as `909 kb/s` and `606 kb/s`. While a lock runs, the button says **Locking…**. Below, the last lock shows its time and how long it took, or in orange why it failed, or that playback needs pausing first. The **LDAC Lock** card closes with a tap on its title, leaving the line that tells what the next lock sets, such as `AAC → LDAC 44.1 kHz 24-bit · 909 kb/s`, and opens again with a tap anywhere on it; it's open when the app starts.

The head has Intact's icon and name, and the gear, which opens **Settings**. There, the head reads `Intact › Settings` where it fits whole, else `Settings`, and ends on a ✕; a tap on the ✕, the icon or the name, or Android's back, goes back. **Appearance** sets the app's look: **System** follows the device, **Light** and **Dark** set it for Intact alone. Its last line is the app's version and copyright.

## Audio relay

A music app that doesn't ask for a direct output goes through Android's mixer, and where the mixer runs at another rate, as at 48 kHz for music at 44.1 kHz, the music is resampled. **Audio relay** takes that app's sound past the mixer: Android's capture takes it at the app's own rate, and Intact plays it on a direct output at that rate.

Android lets no app move another app's sound, but the adb shell may. So the relay, which is part of Intact's own APK, runs as the shell. Start it from a computer, with the device connected over USB or wireless debugging:

```bash
adb shell 'CLASSPATH=$(pm path nl.stouthart.intact | cut -d: -f2) setsid app_process /system/bin --nice-name=intact-relay nl.stouthart.intact.Relay </dev/null >/dev/null 2>&1 &'
```

- **Once per restart:** the relay runs until the device restarts, also once adb is disconnected. Run the line again after each restart, and after each install of Intact, also of the same version: until then, the **Audio relay** card says **Relay not running**. A new relay asks the one that runs to end first, so the music plays on; one that is killed while it relays makes the music app pause, as Android tells it to.
- **The card** shows once the relay has run on the device, as the relay starts Intact when it starts. Where a device keeps apps from being started in the background, allow Intact to start automatically in the device's settings, or the card stays hidden. Set **Direct output** in it to **On**.
- **Which app:** the music app that plays through one of Android's mixers, where the device has a direct output for its rate. One that already plays direct is left as it is, as is one at a rate the device has no direct output for, and one whose direct output another app holds. When that app stops and another one plays, the relay takes that one at once. Only the app's music goes through Intact: its other sounds, such as a notification's, stay on its mixer. A system app that may route audio can also play system sounds, such as an announcement; those can go through Intact with its music. An app that asks Android not to let its sound be captured is left alone. The first time with another device, headphones or DAC, start with the volume low: a direct output leaves the volume to the hardware.
- **What it shows:** under the card's title, **Ready for a music app** in gray while the relay waits, **Waiting for Bluetooth, USB or wired audio** in gray while music goes elsewhere, as to the built-in speaker, where the relay takes no app, and **Relaying** and the app's name in green while it plays one past the mixer; **Current codec**'s line reads `Direct` and the rate. Where Intact can't confirm its output is direct, as where Android put it on its mixer after all because another app took the direct output a moment before, the card adds **direct output not confirmed**, in orange. It looks again every five seconds as the app plays, so a change of the output's rate, as the headphones' codec set to another rate, shows within five seconds. Where Intact's output runs out of sound while it relays, so there were gaps, the card counts the times after the app's name, in orange: `Relaying Spotify · 2 underruns`. The count goes on across pauses and starts over where the relay starts again, as for another app or another rate. Where Intact's output fails to open or play, the card says **Ready for a music app** again until one opens. A notification says the same, without the count, while **Direct output** is on, where Intact may notify.
- **16-bit:** Android's capture gives 16-bit samples, so music of 24 bits or float arrives at 16.
- **Output or rate changes:** the relay helps where music goes over Bluetooth (headphones, a speaker, LE Audio or a hearing aid), USB or a wire, not to the built-in speaker, HDMI or the earpiece. It notices a move between those and the speaker, and between two of them, as from a DAC to headphones, even if the music app keeps the same player: where the output the music moves to has no direct output for the app's rate, the app goes back to its mixer, and where it has one, as where the one before had none, the relay takes the app. Where Android lists the rates its capture takes, it relays only at those; where it lists none, at any rate, unchecked.
- **Pauses:** as Intact's output opens, a quarter of a second of silence goes first, half a second to a USB DAC, so headphones and DACs lock onto the stream unheard: each time over Bluetooth, and to a DAC only where the output or its rate differs from the last time, as the DAC holds on to a stream it knows, or where the last silence was cut short. After the app pauses, the relay keeps it for 30 s, and takes it again the moment it plays; once another app plays meanwhile, also one that asks not to be captured, it lets go at once. The device is kept awake only while the app plays, and in those 30 s. When the headphones go, Android tells the app, which pauses, as without the relay.
- **A stream Android lets go of plays on:** where Android drops Intact's stream, as when another app that held the direct output stops, Intact opens another and plays on, three times at most each time the relay takes an app; past that, it waits 2 seconds before it opens one again.
- **Off:** setting **Direct output** to **Off** gives the app back to Android's mixer at once. The relay listens on the device itself (127.0.0.1) and answers Intact alone.
- **Swiped away, it is closed:** swiping Intact away from the recent apps does the same as **Off**, and its notification goes, until Intact is opened again, with **Direct output** left on. The relay itself waits, doing nothing, as only the shell can start it.

## Permissions

| Permission                                       | Why                                                                                                                                                                                                                                                                                                                  |
| ------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Nearby devices (`BLUETOOTH_CONNECT`)             | Reading and changing the codec                                                                                                                                                                                                                                                                                       |
| Companion device pairing                         | Android lets an app change the headphones' codec only after you pair the app with them, and with Auto lock on, tells it when they connect and lets it start a lock from the background                                                                                                                               |
| Foreground service (`connectedDevice`)           | Keeps a lock running when you leave the app; where Intact may notify, it shows **Locking…** meanwhile                                                                                                                                                                                                                |
| `DUMP`, granted over adb                         | Reads the encoder's real state from `dumpsys bluetooth_manager`, and detects a hardware encoder, the mixer's rate and the rate of the music that plays, past the mixer or through it, to the headphones or a USB DAC; from `dumpsys audio` the headphones' media volume; and from `dumpsys media_session` whether the music app plays or waits. Without it, Intact can't verify the quality or tell which encoder the device has, so to be safe it changes nothing during playback |
| Network access                                   | For Audio relay alone: the connection to the relay, on the device itself (127.0.0.1), which Android allows only an app that may use the network                                                                                                                                                                     |
| Foreground service (`mediaPlayback`)             | While Direct output is on: Intact plays the relayed sound also with its screen closed                                                                                                                                                                                                                                |
| Notifications, asked as Direct output turns On   | Shows how Audio relay stands, such as **Relaying** and the app's name; Audio relay works without it                                                                                                                                                                                                                 |
| Wake lock                                        | Keeps the device awake while Intact plays the relayed sound; in the 30 s after the app pauses, the relay's capture does; and for the seconds a lock takes                                                                                                                                                           |
| Audio settings                                   | Asks Android's mixer for bit-perfect output to a USB DAC, for the relayed sound, where the direct output can't be used and the DAC offers it                                                                                                                                                                                      |

Nothing leaves the device: Intact connects to the relay on the device alone. `DUMP` only reads.

## Notes

- The codec calls are hidden Android APIs, reached by reflection: `getCodecStatus`, `setCodecConfigPreference` and `getActiveDevice`. They may change with an Android update; on a device without them, the lock says so instead of the app failing to start.
- Intact detects the device's encoder once per firmware build, and a lock detects it again after each restart, so switching hardware offload in Developer options is picked up. It keeps only a certain answer: a dump that timed out or came back incomplete is read again at the next lock. Each dump read gives up after 2 seconds.
- An app that sets codecs automatically, such as a codec switcher with an auto-switch, can undo a lock. Turn that off.
- While music plays, Intact doesn't read the encoder: on Samsung that read makes the audio skip. While the codec Android reports is the same, the screen shows the encoder as last read, with the time. It reads the encoder again once playback stops. Right after a lock it's still read, as the lock restarts the stream anyway.
- The **LDAC Lock** card is open when the app starts, the **Audio relay** card closed; an open card scrolls into view.
- The screen stays upright on a phone; on a tablet, from 600dp wide, it turns.
- Colors mean the same throughout: blue is what's chosen or on; green good news, such as a lock that holds, music that is relayed and the **Hi-Res** badge; orange, or red in light mode, a problem, such as **Not locked**, a failed lock, Bluetooth off or no headphones connected.
- The text is Roboto, asked for by its own name: a device's theme can put a font of its own under Android's default name. A device without Roboto shows its system font.
- Build output goes to `build.nosync` folders, which iCloud Drive doesn't sync.

### Device quirks

- **Samsung** lets the headphones set up each connection, and then ignores LDAC changes that keep the codec: hence the detour via AAC. Its reported quality setting can say 990 while the encoder runs adaptive, so Intact reads the encoder itself. Its mixer follows the codec, and its Bluetooth has no direct output: there Audio relay has nothing to do.
- **RedMagic** encodes LDAC in its Qualcomm audio chip, whose driver can't reconfigure a stream while it plays. Its mixer is fixed at 48 kHz, so music at 44.1 kHz is resampled once, unless Audio relay plays it past the mixer. RedMagic's DTS sound processing also runs in the audio path: turn **DTS Sound** off in Settings › Sound for an unaltered signal.
- **Lenovo's Legion Tab** encodes LDAC in its Qualcomm audio chip too, offers it at 32-bit rather than 24-bit, and resets it at every connection. Its mixer is fixed at 48 kHz, and Dolby Atmos runs in the audio path: turn **Dolby Atmos** off in Settings › Sound & vibration for an unaltered signal; the switch is grayed out while the speakers play.

## Credits

The icons are Google's Material Icons `check_circle`, `close`, `error`, `expand_more`, `headphones`, `pause`, `play_arrow`, `settings`, `skip_next` and `skip_previous`, under the Apache License 2.0.

## License

Copyright (C) 2026 Stouthart. All rights reserved.

_The source code in this repository is free for personal use. However, it is NOT published under a software license. This implies - as stated in the [GitHub Docs] - that standard copyright law applies, meaning the owner retains all rights to the source code and no one may reproduce, distribute, or create derivative works from this work._

[GitHub Docs]: https://docs.github.com/en/repositories/managing-your-repositorys-settings-and-features/customizing-your-repository/licensing-a-repository
