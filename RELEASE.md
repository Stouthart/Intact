<!-- 3.0 - Copyright (C) 2026 Stouthart. All rights reserved. -->

# Release notes

Highlights per version, newest first.

## 3.0 - December 2026

- **From one output to another:** a move between two outputs the relay helps with, as from a DAC to headphones, is judged anew, also where the music app keeps the same player: the relay takes the app where the new output has a direct output for its rate, as where the one before had none, and gives it back to its mixer where it has none. LE Audio speakers and broadcasts count as well, and the card waits with **Waiting for Bluetooth, USB or wired audio**.
- **A DAC connected with Intact open:** Intact stays open as a USB DAC connects, and as it opens with one connected; 2.2 and 2.3 closed then.
- **Another app ends a pause's hold at once,** also one that asks not to be captured: the relay lets go of the paused app, which it kept for up to 30 seconds before, and looks for a free direct output as that one plays again.
- **Auto lock from one app to another:** it waits up to 10 seconds for the Bluetooth stream to sleep, 5 before, as another sound can keep it awake longer. A rate whose lock failed goes again once music at another rate has played; before, only after the headphones reconnected.

Upgrading from 2.3: start the relay again after the install, as after any install.

## 2.3 - December 2026

- **Quicker to a DAC:** a relay that starts again on the same USB DAC at the same rate, as after a pause, plays at once: the silence ahead of the sound goes first only where the output or its rate is new to it, and each time over Bluetooth. A silence cut short, as where Android lets go of the stream meanwhile, plays again in full at the next start.
- **A DAC by its own name:** the top card shows a DAC without its driver's word for what it does, as `Cayin RU7` for `USB-Audio - Cayin RU7 Playback`.

## 2.2 - December 2026

- **Only to headphones or a DAC:** the relay leaves music that plays to the built-in speaker on Android's mixer, and the card says **Waiting for headphones or a DAC** meanwhile. It notices a move between the speaker and headphones or a DAC also where the music app keeps the same player.
- **No more 8 kHz:** the relay takes an app only at a rate Android's capture lists. Before, music at 88.2 kHz could play at 8 kHz on a Legion Tab.
- **Headphones gone, music paused:** as the headphones disconnect during a relay, Android tells the music app, which pauses, as it does without the relay.
- **The relay keeps up with the app:** it takes an app whose track opens up to 5 seconds after the app says it plays, follows the player to the next track's rate, also after a pause, and leaves the app to Android where the device has no direct output at that rate. Where the sound has fallen behind, it catches up in one step, without a blip.
- **Relaying stays true:** the card looks again every five seconds as the app plays, so a change of the output's rate, as the headphones' codec set to another rate, shows within five seconds: **Relaying** in green only while the output is direct.
- **Gaps are counted:** where Intact's output runs out of sound while it relays, the card says how often, in orange after the app's name, as `Relaying Spotify · 2 underruns`. The count goes on across pauses and starts over where the relay starts again, as for another app or another rate.
- **Auto lock:** a rate that didn't hold isn't tried again on the same connection, the first lock after a restart goes to the rate the card shows, and the device stays awake for a lock, for 30 seconds at most, so music paused for it plays on.
- **A failed lock says where the headphones ended up,** as `ended on LDAC 44.1 kHz 24-bit · Stereo · 330 kb/s`.
- **In plain words:** `Relay not running`, `Pairing failed`, and `Not verified · checked after playback`, which fits on one line.
- **A steady screen:** the cards keep their place while a lock's result is read, and the output's line waits until what plays is read; a tablet turned, or a window resized, keeps the screen as it is; a tap on a notification comes back to the open screen; and a tablet turns with you after a split screen, too.
- **TalkBack** reads the LDAC Lock card without "collapsed" while the music plays to a USB DAC, as no tap opens it.
- **The size:** about 175 KB.

Upgrading from 2.1: start the relay again after the install, as after any install.

## 2.1 - December 2026

- **A USB DAC:** where the music plays to a USB DAC, the top card shows it by its name rather than **No headphones connected**, also with Bluetooth off: **USB** where the codec stands, Play, Previous and Next, and the line of what plays to it with the volume, as `Direct 44.1 kHz · Vol 67%`. The Lock card, now titled **LDAC Lock**, which is for headphones, closes meanwhile and says **No headphones connected**, without its arrow, and opens again for them. Relayed to a USB DAC, the sound starts after half a second of silence, a quarter for headphones.
- **Allow access:** where Nearby devices was refused, the card says Intact needs it, with **Allow access**, which asks again, or opens Android's page for Intact once Android no longer asks.
- **A steadier relay:** a route that won't start, or a capture that fails, is given up for that app until its playback changes, rather than Intact connecting anew every 2 seconds, with a gap in the sound each time.

Upgrading from 2.0: start the relay again after the install, as after any install.

## 2.0 - December 2026

- **Swiped away, Audio relay is closed:** swiping Intact away from the recent apps gives the relayed app back to Android's mixer and ends Audio relay's notification until Intact is opened again, with **Direct output** left on. Auto lock stays on: Android starts Intact only while the headphones are connected.
- **The app relayed last waits its turn:** where another app played meanwhile and still holds the direct output, as a paused one may, it is no longer routed at once, which put its sound on a mixer while the card said Relaying. It goes past the mixer once that app lets go, as any app does.
- **Relaying means direct:** Relaying shows in green only once Intact's output is direct; where that isn't confirmed, as where Android put it on its mixer all the same, the card adds **direct output not confirmed**, in orange, and where the output fails, Relaying goes until one opens.
- **Steadier relayed sound:** the relay's capture and Intact's output go before the screen's drawing and the device's other work. The relay reads the mixer's dump only as far as it needs, and one that keeps failing is tried every half second for 5 seconds, then every 10, also while the same track plays on.
- **Play keeps its place:** on a narrow screen or at a large font size, Previous and Next give way, then the **Hi-Res** badge, and a long codec name ends in an ellipsis: Play stays whole.
- **Large font sizes:** a choice in Lock's and Settings' rows that doesn't fit at the smallest size ends in an ellipsis, rather than lose its unit, or half a word, without a sign.
- **TalkBack** reads the head before the page, and Intact's name on Settings once.
- **A failed lock's reason** reads alike throughout, says "this device" on a tablet too, and a lock that fails without one no longer says `failed · Failed`. A lock Android doesn't let start says why in Intact's words, not Android's.
- **Safer:** a Bluetooth device's name can't pass for the encoder in the dump. A relay run as root checks both ends of a connection before it takes it for Intact's. The native player no longer reads past the end of Android's audio library as it looks up its names, and on an Android whose player it doesn't know, it tries once, not at each stream, which cost memory every time.
- **The volume:** after the output's rate, the headphones' media volume in gray, as `Direct 44.1 kHz · Vol 67%`; on Samsung by its fine volume. It follows the volume keys, and mute.
- **Buttons:** **Pair with Intact** and **Lock now** are as wide as their word, the last lock's line under it starts where it does, and Play is as large as Previous and Next.
- **A smaller app:** about 160 KB, from 165.

Upgrading from 1.0: start the relay again after the install, as after any install.

## 1.0 - December 2026

The first version: LDAC at its best on your headphones, and a music app's sound past Android's mixer.

- **Lock:** one tap sets the headphones' LDAC to its top quality, or to 606 or 660 kb/s where the air is busy, at the chosen or recommended sample rate, and checks what the encoder actually runs: by a detour via AAC where the phone encodes LDAC itself, by one change with playback paused where the audio chip does.
- **Auto lock:** as headphones paired with Intact connect, a lock follows by itself, and again where the music that plays needs LDAC at another rate. Where the lock needs the music paused, Auto lock pauses it and has it play on after, to the same headphones alone.
- **Audio relay:** with the relay started over adb, the music app's sound plays past Android's mixer, on a direct output at the app's own rate, so a mixer fixed at 48 kHz no longer resamples music at 44.1 kHz. Its output starts with a quarter of a second of silence, and opens anew a stream Android lets go of.
- **Current codec:** the codec, its format and whether anything on the way resamples the music, with Play/Pause, Previous and Next for the music app.
- **Settings** from the gear in the head, with Appearance: System, Light or Dark.
