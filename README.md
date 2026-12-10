# Key2notes

Turn piano recordings into MIDI — fully offline on your phone.

## Phase 1 (current)
- Record piano with the mic, or import an audio file (mp3, wav, m4a, …)
- On-device transcription with Spotify's [Basic Pitch](https://github.com/spotify/basic-pitch) model (Apache 2.0)
- Play the MIDI, share it, or save it to your phone

## Coming next
- Phase 2: sheet music view (treble + bass clef) and playback
- Phase 3: PDF / MusicXML export and a songbook of saved transcriptions

## Build
Every push to `main` runs GitHub Actions, which downloads the Basic Pitch model and builds a debug APK.
Get it from **Releases → debug-latest → Key2notes-debug.apk**.

The committed `app/debug.keystore` is a throwaway debug key so new builds install over old ones. It is not used for release builds.
