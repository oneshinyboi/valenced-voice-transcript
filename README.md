# Voice message transcription for Discord on Android

A [Valenced](https://valenced.app) plugin that transcribes Discord voice messages **on the device** and shows the result as a transcript you can listen along to: a scrollable panel where the current line lights up as it plays, and tapping a line jumps to that moment.

![Illustration of the transcript panel](docs/panel.svg)

There is no server, no account, and no upload. The audio is decoded locally, handed to Android's own speech recognition service, and the transcript is cached next to the audio for the next time you open it.

## Requirements

| | |
|---|---|
| Discord for Android | tested on **357.17 (stable)**; needs the [Valenced](https://valenced.app) client mod installed |
| Valenced | 1.3.x, plugin API 1.x |
| Android | 7.0+ (`minSdk 24`) |
| Speech recogniser | any `RecognitionService` that honours `EXTRA_AUDIO_SOURCE` |

That last row matters. The plugin feeds the voice message's audio straight into the recogniser instead of the microphone, which is a de-facto extension rather than a documented guarantee. **[Marmalade STT](https://f-droid.org/packages/app.marmalade.stt/)** is what this was built and tested against: install it from F-Droid, download a model (Parakeet works well), then set it as the system recogniser — Marmalade's setup does this for you.

## Install

### From a repository (recommended, gets updates)

1. Open Discord → **Settings → Valenced → Plugins** → gear icon.
2. Under **Repository URL**, enter `https://oneshinyboi.github.io/valenced-voice-transcript/index.json` and tap **Add repository**.
3. Back on the plugins list, tap **+**, find **Voice Message Transcription**, install, enable it.

### From a file

Download `app.voicetranscript@<version>.zip` from [Releases](../../releases), then **Settings → Valenced → Plugins** → gear → **Install from file**. No automatic updates this way.

## Using it

Open a channel with a voice message. A **♪** button appears above the message box.

- Tap **♪** to open the transcript for the newest voice message in the channel.
- Or just press play on the message: the panel opens by itself and follows the audio.
- Tap a line to jump there.
- The **play/pause** control in the panel drives whichever player is running, so it never fights Discord's own transport.
- The **×** closes the panel; the transcript stays cached.

The active line is marked with a coloured bar, a tinted row, a `▸` marker and brighter text. Its size and weight never change, so the text does not jump while you read.

## How it works

1. `plugin.jar` downloads the attachment, decodes the OGG/Opus with `MediaExtractor`/`MediaCodec`, downmixes and resamples to 16 kHz mono PCM16.
2. That PCM goes to `SpeechRecognizer` with `EXTRA_AUDIO_SOURCE`, so the recogniser transcribes the file rather than the microphone.
3. Word timings come from a local voice-activity pass over the same audio (the recogniser reports none), and words are grouped into lines on pauses and sentence ends.
4. The transcript is written to the app cache, keyed by attachment URL.
5. Seeking uses a second `MediaPlayer` owned by the plugin. Discord's voice-message player is a native view that exposes no seek to JavaScript, so tapping a line pauses it and resumes the same file at the requested offset, through the same audio route.

## Privacy

Audio is only as private as your recogniser.

- With a **local** engine (Marmalade, Vosk-based services, and similar) nothing leaves the device.
- With **Google's** speech service as the default recogniser, the audio is uploaded to Google for transcription. The plugin cannot change that; it only chooses which service receives the audio.

The plugin itself makes no network requests other than downloading the attachment from `cdn.discordapp.com`.

## Limitations

- The panel is an overlay above the message box, not a block inside the message bubble. Discord's message rows do not expose the message object to plugins, so there is no supported place to insert one.
- It reads Discord internals (`useMediaPlayerManagerStore`, the `jsx` runtime, `MediaPlayerManager`'s native module). A Discord update can move any of those and break the panel until it is updated.
- Discord's voice-message player is a native view. It exposes no seek to plugins, and it reports
  nothing while paused, so two things follow: a line click plays through the plugin's own player
  rather than moving the message's player, and a scrub made while the message is paused reaches the
  transcript as soon as playback resumes, not while you drag. The panel never allows two audible
  sources, and it keeps its own player parked at the position the client left, so pressing play
  afterwards continues from the right place.
- Transcription speed depends on the recogniser and model: roughly 3× faster than real time on a Nothing Phone (A024) with Parakeet Ultra, so a two-minute message takes about 35 seconds the first time.

## Building

You need JDK 25, the Android SDK (`compileSdk 36`), and Bun or Node for the JS half.

```sh
./gradlew packageVoiceTranscript   # -> build/dist/app.voicetranscript@<version>.zip
```

The Valenced plugin API is vendored under `libs/` (GPL-3.0, from the [Valenced](https://github.com/Valenced/valenced) repository) so a clone builds without registry credentials. To refresh it, run `./gradlew :core:publishToMavenLocal :android:api:publishToMavenLocal` in a Valenced checkout and copy `~/.m2/repository/app` into `libs/app`.

Releases are automated: bump `version` in `plugins/voice-transcript/manifest.json`, push to `main`, and the workflow builds the ZIP, publishes it to the `gh-pages` pool and regenerates `index.json`.

## Layout

```
plugins/voice-transcript/
  manifest.json                       plugin id, version, entry points
  js/index.tsx                        transcript panel, line grouping, both-player sync
  src/main/kotlin/app/voicetranscript/VoiceTranscriptPlugin.kt
                                      decode, recognise, cache, player
libs/                                 vendored Valenced plugin API
.github/workflows/                    release, index publishing, validation
```

## Licence

GPL-3.0. Built on the [Valenced plugin template](https://github.com/Valenced/valenced-plugin-template); the vendored API artifacts are from [Valenced](https://github.com/Valenced/valenced).
