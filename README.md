# Key2notes

Turn piano recordings into MIDI — fully offline on your phone.

## Phase 1 (current)
- Record piano with the mic, or import an audio file (mp3, wav, m4a, …)
- Two on-device models: Google Magenta's Onsets and Frames piano model (default, cleaner for piano) and Spotify's [Basic Pitch](https://github.com/spotify/basic-pitch) (both Apache 2.0)
- Sensitivity slider, overtone "ghost note" removal, and optional beat snapping (tempo detection + 16th-note quantize)
- Play the MIDI, share it, or save it to your phone

## Phase 2 (current)
- Sheet music view (treble + bass clef, key and tempo detection) rendered offline with [OpenSheetMusicDisplay](https://github.com/opensheetmusicdisplay/opensheetmusicdisplay) (BSD-3-Clause)
- Playback cursor that follows the MIDI

## Karaoke tab
- Pick an MP3 → backing MIDI split into bass / chords / lead with your choice of General MIDI instruments and drum style (presets: Banda, Pop, Acoustic, Ballad, Piano lang), with optional vocal reduction for stereo files
- Paste lyrics and tap-sync each line while the song plays
- Save / share as a standard karaoke file (.kar)

## Coming next
- Phase 3: PDF / MusicXML export and a songbook of saved transcriptions

## Build
Every push to `main` runs GitHub Actions, which downloads the Basic Pitch model and builds a debug APK.
Get it from **Releases → debug-latest → Key2notes-debug.apk**.

The committed `app/debug.keystore` is a throwaway debug key so new builds install over old ones. It is not used for release builds.
