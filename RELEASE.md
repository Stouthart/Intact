<!-- 1.0 - Copyright (C) 2026 Stouthart. All rights reserved. -->

# Release notes

Highlights per version, newest first.

## 1.0 - December 2026

The first version: LDAC at its best on your headphones, and a music app's sound past Android's mixer.

- **Lock:** one tap sets the headphones' LDAC to its top quality, or to 606 or 660 kb/s where the air is busy, at the chosen or recommended sample rate, and checks what the encoder actually runs: by a detour via AAC where the phone encodes LDAC itself, by one change with playback paused where the audio chip does.
- **Auto lock:** as headphones paired with Intact connect, a lock follows by itself, and again where the music that plays needs LDAC at another rate. Where the lock needs the music paused, Auto lock pauses it and has it play on after, to the same headphones alone.
- **Audio relay:** with the relay started over adb, the music app's sound plays past Android's mixer, on a direct output at the app's own rate, so a mixer fixed at 48 kHz no longer resamples music at 44.1 kHz. Its output is SoPlay's: a quarter of a second of silence first, and a stream Android lets go of opened anew.
- **Current codec:** the codec, its format and whether anything on the way resamples the music, with Play/Pause, Previous and Next for the music app.
- **Settings** from the gear in the head, with Appearance: System, Light or Dark.
