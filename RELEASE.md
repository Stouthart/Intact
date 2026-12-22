<!-- 2.1 - Copyright (C) 2026 Stouthart. All rights reserved. -->

# Release notes

Highlights per version, newest first.

## 2.1 - December 2026

- **A USB DAC:** where the music plays to a USB DAC, the top card shows it by its name rather than **No headphones connected**, also with Bluetooth off: **USB** where the codec stands, Play, Previous and Next, and the line of what plays to it with the volume, as `Direct 44.1 kHz · Vol 67%`. The Lock card, now titled **LDAC Lock**, which is for headphones, closes meanwhile and says **No headphones connected**, without its arrow, and opens again for them. Relayed to a USB DAC, the sound starts after half a second of silence, a quarter for headphones.
- **Allow access:** where Nearby devices was refused, the card says Intact needs it, with **Allow access**, which asks again, or opens Android's page for Intact once Android no longer asks, as in SoPlay.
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
- **Audio relay:** with the relay started over adb, the music app's sound plays past Android's mixer, on a direct output at the app's own rate, so a mixer fixed at 48 kHz no longer resamples music at 44.1 kHz. Its output is SoPlay's: a quarter of a second of silence first, and a stream Android lets go of opened anew.
- **Current codec:** the codec, its format and whether anything on the way resamples the music, with Play/Pause, Previous and Next for the music app.
- **Settings** from the gear in the head, with Appearance: System, Light or Dark.
