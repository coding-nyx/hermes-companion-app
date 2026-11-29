# Continuous voice

The phone has one application-owned `VoiceSessionController`. A non-exported,
non-sticky foreground `VoiceCallService` holds microphone/media ownership and a
renewed partial wake lock. The visible activity starts it after microphone
permission. Screens observe the controller; recreation and backgrounding do not
end the call. Call state, microphone readiness/mute, playback and agent work are
tracked separately. Notification actions are bound to the process nonce and call
ID; the lock-screen notification contains no conversation text.

A call pins the host, profile, persisted conversation and settings snapshot. With
no selected conversation it creates one through the existing submission path.
Changing the conversation or host ends capture. Calls never arm phone control or
approve pending actions. Process death, force-stop, microphone errors and audio
focus loss end the call. Reopening never starts capture automatically. An ended
call can be started explicitly in the same conversation with a new transport.

## Settings contract

The implementation ships in `hermes-plugin/dashboard`, mounted by Hermes’s supported enabled-plugin API loader. No Hermes core files are patched. All routes inherit native dashboard authentication and accept `profile`. The paths below are legacy relay aliases; their canonical prefix is `/api/plugins/hermes-companion/audio/`:

| Route | Contract |
| --- | --- |
| `GET /api/audio/settings` | Credential-free speech fields, schema choices, resolved providers, readiness and streaming/snapshot capabilities. |
| `PATCH /api/audio/settings` | `{"changes":{"tts.edge.voice":"en-US-AriaNeural"}}`; allowlisted mode, provider, model, voice, language and speed fields only. Returns confirmed settings. |
| `GET /api/audio/settings/voices?provider=edge` | Explicit provider voice catalog discovery; also supports configured ElevenLabs. |
| `POST /api/audio/settings/snapshot` | Returns an opaque, profile-bound call snapshot ID. |
| `DELETE /api/audio/settings/snapshot/{id}` | Releases the call snapshot. |

Fields come from Hermes configuration and dynamic provider schemas, including
declared custom providers. Credentials, commands and endpoints are excluded.
PATCH uses Hermes's existing configuration mutation lock, profile scope and
merge/save helpers. It preserves unrelated settings. `stt.provider=auto` removes
the explicit override to retain Hermes's native detection behavior.

STT, HTTP/streaming TTS and Live session creation accept the optional
`voice_snapshot` query parameter. Plugin-owned context-local config-read adapters span executor/producer
threads and contain only host-side speech configuration. Tokens expire after six
hours, are limited to 64 active snapshots and never cross profile homes. No raw
audio or snapshot is stored on disk. Saving settings affects future calls across
Hermes clients; an active call keeps its original configuration. Very long calls
must resume after snapshot expiration. Readiness checks configuration and installed
dependencies; an upstream outage can still prevent actual synthesis.

Older hosts returning 404/405 retain their configured speech endpoints and show
settings editing as unavailable. They cannot guarantee frozen host settings during
a call. Other errors fail visibly. The phone never requests full config or the
credential-bearing voice-config response.

## Hermes speech

One `AudioRecord` uses `VOICE_COMMUNICATION`, platform AEC/noise suppression when
available, a one-second record buffer, 300 ms pre-roll and 600/900/1400 ms
endpointing (default 900). Capture continues through silence, transcription, agent
work and playback. Explicit mute stops recording; it fences queued/in-flight STT.
Audio is bounded to 30 s per utterance (longer monologues are split) and cleared
after transcription.
Capture callbacks are posted to the main thread, never awaited, so a busy UI cannot
overrun the recorder. A dead recorder after a route change is rebuilt up to three
times before the call fails.

### Where the caller is transcribed

`SpeechBackend.HOST` ("Hermes voice") means the host speaks the replies. Who turns the caller's
speech into text is a second, separate setting, `TranscriptionSource`, stored as
`transcription_source` next to `speech_backend`:

| Settings › Speech | Backend | Source | Audio of the caller goes to |
| --- | --- | --- | --- |
| On this phone (default) | `HOST` | `PHONE` | nowhere: it is transcribed on the phone |
| Hermes host | `HOST` | `HOST` | `POST /api/audio/transcribe` on the host; Realtime voice, if the host offers it |
| Android voice | `SYSTEM` | ignored | Android's own recogniser |

A missing, unknown or old stored source reads as `PHONE`. Installs that predate on-device speech stored
only `speech_backend`, so they move to the phone without a stored value of their own; the persisted backend
values and their meaning are unchanged. The host is used only when the user chose it, never as a fallback.

The choice applies to **every** way of talking to Hermes: voice calls (including those started from the wake
word or a notification), the microphone in the composer, and Studio dictation. Dictation follows the same
rules as a call: with the phone as the source it records, loads the model while the person speaks,
transcribes when recording stops, and releases the model. It never builds a host connection, so it works with
no host connected.

**Realtime voice** streams the microphone to the host over WebRTC, so it is available only with Hermes host as
the source. When the phone is the source the call always uses the chained path (the phone transcribes, the host
writes and speaks the reply), even if the host advertises realtime. The Speech page says so under Hermes host:
"Realtime voice, if your host offers it, needs Hermes host."

On the phone, each endpointed utterance (the same 16 kHz mono PCM16 WAV the host would receive) goes through
an `UtteranceTranscriber`. The default model is NVIDIA Parakeet TDT 0.6B v2 (int8) run by sherpa-onnx. It is
downloaded once, on request (about 661 MB, from a pinned Hugging Face revision, each file checked against its
SHA-256, resumable, never written past its pinned size) into `noBackupFilesDir/stt/`, and removed from
Settings › Speech.

- **Mobile data.** If the active network is metered, the download first asks "You're on mobile data. Download
  661 MB anyway?" with Download and Wait for Wi-Fi. Nothing is requested until the person answers.
- **Phones the libraries are not built for.** The APK is universal, but the speech libraries are packaged for
  64-bit ARM only, so support is decided from the process, once, and remembered: the *primary* ABI
  (`Build.SUPPORTED_ABIS[0]`) must be `arm64-v8a` (an x86_64 phone or emulator that translates ARM apps lists
  `arm64-v8a` second and runs this process as x86_64, so it does not count) **and** loading the sherpa-onnx JNI library
  must succeed (the probe catches `Throwable`). Anything else: Settings shows "On this phone" disabled with
  "On-device speech needs a 64-bit ARM phone. Choose Hermes host or Android voice.", the download is not offered, and a
  call or dictation says the same. The stored choice is not changed and nothing falls back to the host. A missing
  native library at run time (`UnsatisfiedLinkError`, `NoClassDefFoundError`) is caught and reported the same way; it
  never ends the app.
- **Nothing here may crash the app.** Loading the model, downloading it and decoding all run in coroutines, and a
  coroutine that fails with nothing to catch it reaches the thread's uncaught-exception handler, which ends the app.
  Every such path catches `Throwable` (after `CancellationException`) and turns it into a notice. A load that runs
  beside recording never fails its parent: it returns what happened, and the failure is raised where it can be
  reported. `appScope` and the ViewModel's speech scope also carry a `CoroutineExceptionHandler` that logs, as a
  backstop for anything unexpected. Preference reads that find another type (a bad restore) fall back to the default,
  which for the source is the phone.
- **Permission order.** Voice and dictation ask about the speech model first and the microphone second, so nobody is
  asked for a microphone they cannot use yet.
- **Starting a call** opens the transcriber before the microphone or audio focus: the model is checked against
  its pinned SHA-256 (once, then remembered against each file's size and modification time; a changed file is
  deleted and the download offered again), then loaded on its own thread (a few seconds, "Getting speech ready…",
  in the ordinary text colour) and warmed with one second of silence. If the phone is the source and the model is
  not downloaded, the call does not start: the voice start sheet offers "Download speech model", dictation and
  starts from outside the app raise the same offer in a dialog, and nothing is sent to the host.
- **Decoding** runs one utterance at a time on a private thread, never Main or the IO pool. Clips under 0.3 s are
  treated as empty and not decoded. The model is closed when the call ends (the release queues behind a decode in
  flight, and every decode re-checks on that thread that the release has not run), so its roughly 1 GB is held only
  during calls. A result that arrives after the microphone was muted or the call ended is dropped.
- **Memory.** Loading is refused unless Android reports at least 1.5 GB available and not "low memory":
  "There isn't enough free memory to load speech. Close some apps, then try again."
- **Failures** follow the host path: one retry after 400 ms, then "Couldn't understand that. Say it again." and
  the call keeps listening; a native failure or running out of memory while decoding fails only that utterance.
  A model that cannot load ends the call with plain words that say how to repair it. Raw exception messages and
  file names are never shown.
- **Host readiness:** the host's `speech.available` flag also requires its own speech-to-text, so a host
  without any recognition reports it as unavailable. When the phone transcribes, that flag no longer blocks
  the call or shows a warning: only the replies need the host's voice, and they fall back to an installed offline
  Android voice. With the host as the source the flag still gates the call.
- **Privacy:** with "On this phone", the caller's *voice* never leaves the phone on any path above: calls,
  composer dictation and Studio dictation are transcribed locally, the host's transcription endpoint is not
  called, and Realtime voice (which streams the microphone) is not used. What the host receives is the *words*,
  as the message text, exactly as if they had been typed, and it synthesises the reply from the reply text. The
  copy says this precisely ("Your voice stays on your phone; only the words go to Hermes."). Two things are
  outside this setting: Android voice, which uses Android's own recogniser, and the always-listening wake-word
  detector (the "Keep awake during voice" switch on the Device tab), which uses Android's own recogniser and may use a
  network service. The Speech page says so in one line.

Speech detection (`ContinuousUtteranceDetector`):

- The room floor is the minimum frame energy over the last 1.5 s of non-speech. Steady
  noise is learned within that window; speech, which always dips between words, never
  raises it. The floor freezes during an utterance and while Hermes is audible.
- Onset needs 120 ms of frames above `max(300, 2.8 × floor)` within a 240 ms window.
  While Hermes is audible the onset bar doubles against echo residual, but only on the loudspeaker or earpiece
  (see Audio routes): on a headset the guard stands down.
- An utterance continues while frames stay above the largest of 180, 2.3 × floor,
  1.4 × the median room level (babble) and 0.12 × the utterance's own speech level
  (so reverb tails end the turn), raised 1.5× while Hermes is audible on the loudspeaker. Soft passages
  about 15 dB under the speech do not split a sentence. It ends after the pacing silence, or after four
  seconds with no dip (noise that arrived mid-utterance, which then seeds the floor). The silence is adaptive around
  the pacing setting: an utterance with 0.6 to 1 s of voiced audio waits 300 ms longer (a hesitation), one with over four
  seconds waits 200 ms less, always within 600 to 1,400 ms. Under 0.6 s ("stop", "yes", "no") and anything said over
  Hermes' voice keeps the plain setting. `adaptiveQuietMs` is the whole rule.
- An onset with under 200 ms of voiced frames is discarded as noise and not uploaded.

Hold and merge: a transcript that reads as cut off is held for up to 1.5 s of quiet (`TurnMerge.HOLD_MS`). That means it
ends on a comma, dash, ellipsis or a hesitation ("um", "uh"), on a word like "and", "the", "about" or "to" (and, in a run
of more than three words, "so", "then", "that", "like", "well" or "from") with no closing full stop, or contains "um"/"uh"
without one. A sentence that ends with a full stop, question mark or exclamation mark is never held for what it
contains, and neither are backchannels ("mm-hmm", "uh-huh") or short commands and answers ("stop", "yes", "no", "cancel",
"pause"). The wait counts only quiet time: while the caller is speaking, an utterance is queued or a transcription is
running, the fragment keeps waiting, up to three times the hold in all. A continuation that arrives is joined to it
("Um, I was going to ask about, tomorrow's weather.") and sent once; otherwise the fragment is sent as it was
(`hold_expired` in the log). Muting or ending the call drops a held fragment. The control phrases "stop talking" and
"cancel the task" are matched on the single utterance before any merge and drop a held fragment. Barge-in still stops
audible playback on the first words, held or not.

Barge-in: an onset only ducks audible playback. It commits (stops the reply and
supersedes or steers the turn) once STT returns real words. A discarded onset, an
empty transcript, or a transcript of three or more words whose word pairs mostly
repeat the current reply (speaker echo) restores full volume and keeps the reply; that transcript filter, like the
raised onset bar, applies only on the loudspeaker or earpiece, so on a headset the caller can repeat Hermes' words.
Shorter transcripts are always treated as the caller. A turn paused on an approval
is never finished by the watchdog, and the watchdog is fenced to its own turn. Exact spoken stop-speech controls stop output;
explicit task-cancellation controls call native cancellation.

Turn failures do not end the call. STT is retried once for transient failures;
a failed transcription, a playback failure, a failed agent turn, a stalled send or
too many queued requests each show a turn notice in the dock and voice sheet and
return to listening. Slow transcription drops the oldest waiting utterance. A turn
whose stream ends without a completion event is finished by a 4 s watchdog. Audio
focus loss that allows ducking, and headset unplugging, keep the call; permanent or
exclusive focus loss, microphone errors and process death end it.

Spoken text is built from every non-reasoning assistant segment of the turn, with a
line break between segments separated by tool calls. A final that revises
already-sent speech keeps the streamed text instead of cutting off audio that is
still playing. The voice sheet shows what was heard and the reply as captions, a live
microphone level, and "Hearing you…" while the caller speaks. Host STT is followed by
the ordinary Hermes agent and full streaming TTS, with the same-provider HTTP compatibility fallback. When the
stream reports `fallback` or `unsupported`, the reply is spoken from the start one sentence at a time over HTTP with the
next sentence synthesized while the current one plays; the first sentence is the probe.

If host synthesis fails before any audio is received or handed to playback (the probe fails, the stream errors, or the
host is unreachable), the reply moves to the installed offline Android voice at once and is spoken sentence by sentence
as Hermes' text arrives, not after the whole reply. Every later reply in that call goes straight to the Android voice
without asking the host again; a new call tries the host first. The dock says "Hermes' voice is down, using your
phone's." while it speaks. Hermes recognition, the conversation, and the configured provider stay in place. A
failure after host audio has started ends that reply with a plain notice ("The voice cut out. It's in the chat."; the
text stays in chat) and is never replayed. One such failure leaves the next reply on the host voice; a second in a row
moves the next reply, and the rest of the call, to the Android voice. A host reply that completes clears the count. A partially played reply is never replayed, and stopping or interrupting the
turn cancels pending or active fallback. If the phone has no offline voice either, the dock says "No voice is available. It's in the
chat." and the next reply tries the host again.
Technical reasons (status codes, provider detail) go to the `VoiceCall` log only and never reach the screen.
The phone's text-to-speech engine is created the first time a reply needs it and reused for the rest of the call
(`SharedSpeechOutput`), so later replies in phone-voice mode do not pay its start-up time again; ending the call releases it.

Spoken turns are marked `voice_turn: true` on `prompt.submit` (live gateway socket) next to `surface` and
`voice_context`, so Hermes routes them to its fast voice-chat model with reasoning off. Typed messages never carry it.
A host that rejects the unknown field (`rpc_-32602`, or `rpc_4000` naming the field) gets one retry without it, and the
client remembers that for the connection; any other submit failure is surfaced, never retried as if it were that field.
The REST SSE fallback does not send it.

Model text is cleaned for speech by `VoiceTextFilter.cleanForSpeech`: markdown, code and bare URLs are dropped or
shortened, dashes and parentheses become commas, list markers go, emoji and symbols are removed or spoken (`&`, `%`,
`->`), number ranges become "to", and underscores inside identifiers become spaces. The first sentence of a reply starts
at its first comma once six or more words precede it. After 1.2 s of silence following a request, one soft low tone
plays on the call route (`ThinkingCue`); it does not repeat, and does not play once Hermes is audible, after a stop, or
while the caller speaks.

Reply playback prebuffers about 200 ms (or until the reply ends, or 250 ms pass) into a 300 ms `AudioTrack` buffer so a
jittery link does not start and stall.

The Android speech backend restarts recognition after a missed phrase up to four
times within the 60 s inactivity window before pausing the microphone.

Platform echo cancellation still requires physical speaker/headset acceptance;
synthetic tests cannot prove zero echo submissions.

## Audio routes

Where call audio plays is owned by `CallAudioRouter` (`core-voice`, `AudioManagerRouter` over `AudioPort`), which
replaces the old speaker on/off flag. It uses `AudioManager.getAvailableCommunicationDevices()`,
`setCommunicationDevice()`/`clearCommunicationDevice()`, an `AudioDeviceCallback` and the communication-device
listener, all on the main thread, and never throws: a platform that refuses reads as "no devices" or a failed switch.
Everything that plays or records during a call follows the router: the chained path (`VoiceAudioSession`), the
system-recogniser engine, read-aloud, and the realtime peer (the WebRTC audio module is told the route's microphone
through `setPreferredInputDevice`).

- **Automatic choice** (before the caller picks): a Bluetooth headset with a microphone, then a wired or USB headset
  with one, then a hearing aid, then wired headphones without a microphone, then the loudspeaker. The earpiece is
  never chosen automatically (this is an assistant, not a phone call). Bluetooth headphones that Android does not
  offer as a communication device (A2DP only) are listed for a manual pick as "<name>, phone mic"; the platform's
  default output plays and the phone's microphone listens. The echo guards stay on for this route until it is
  verified on a device, and on API 33+ the route is read back (`getAudioDevicesForAttributes`): if voice playback
  actually went to the earpiece or speaker, the route is not called Headphones and the call falls back.
- **Threading**: the router does all its work on the main thread. The realtime peer acquires and releases audio on
  its own worker, so the router hops to main for every call (bounded wait; a caller that gave up is not served
  late) and coalesces device callbacks into one evaluation.
- **A failed first switch never strands the call**: a route the platform refuses, or accepts but never completes
  (2 s, 4 s for Bluetooth), is skipped and the next candidate in the automatic order is applied, ending at the
  speaker; the request that stalled is overridden, not left to land later. Only if every route fails is Android
  handed the call back.
- **Manual pick** holds for the rest of the call. Choosing "Choose automatically" returns to the rules. A pick that
  disappears returns to the rules.
- **Headset arrives**: the call moves to it at once and says "Now using <device>." **Headset leaves**: the call waits
  1.2 s in case the link flaps; a device that returns in that window changes nothing (no notice, no recorder
  rebuild), otherwise the call is put on the speaker and says "Headset disconnected. Now on the speaker." Neither
  ends the call. The notice is announced once, never for a switch that failed.
- **A failed switch** shows "That didn't connect. Audio stays on <route>." on the call screen and the dock (and
  "Connecting to <device>…" while pending), for a few seconds, and is not retried until the device list changes.
  The picker stays open while a switch is in progress.
- **Nearby devices**: Android may hide Bluetooth devices from apps without `BLUETOOTH_CONNECT`, so the picker offers
  "Allow nearby devices" whenever it is not granted, with a plain explanation. After a permanent refusal it offers
  "Open settings" instead, and the list refreshes when the app resumes. Declining leaves wired, speaker and phone
  routes working.
- **Read-aloud is not a call**: it takes media focus only (`ReadAloudAudioSession`), never `MODE_IN_COMMUNICATION`
  or the router, and plays with media attributes, so a Bluetooth headset plays over A2DP and otherwise the speaker.
- **Capture** (`ContinuousSpeechCapture`): a headset or Bluetooth microphone is preferred only when such a route is
  selected; the speaker, earpiece, headphones and mic-less wired routes keep the platform's default microphone and
  its echo cancellation. The recorder is rebuilt, with the learned room floor discarded, only when the microphone
  actually changes (speaker to earpiece keeps it), without the audio-server restart wait. The echo guards
  (`echoRisk`) apply on the loudspeaker, earpiece and A2DP-only headphones, and the transcript filter uses the
  route from when the utterance began. The system-recogniser engine restarts listening on a route change.
- **UI**: the call screen's Speaker control became a route control (symbol and one word for the current route) that
  opens the picker (Phone, Speaker, each headset; selected, connecting, unavailable and explained states); the
  in-chat dock has the same control as a sheet.

Physical acceptance on the S22 covers Bluetooth SCO latency and Samsung's routing quirks, which no emulator or
unit test models.

## Realtime delegation

Native WebRTC transports microphone/playback and host GPT-Live owns acoustic
interruption. Host credentials stay on the host. A call becomes ready only after
both transport connection and the Live `session.started` event. Model/voice changes
apply at session creation on the next call.

Captions have event identity and timestamps. Delegations have identity and an
offset; a bounded ledger assembles relevant spoken context. Captions alone never
submit a task. A delegation waits briefly for usable context and is claimed in an
encrypted local journal before the existing submission path runs it. Verified
Hermes answer text returns with the original delegation ID. Approvals/tools/task
ownership remain with Hermes. The local text-only call transcript seeds later calls
alongside permitted visible conversation history and is erased on conversation
deletion. Disconnect stops capture and playback; explicit resume creates a new
transport without resending earlier commands/results.

Outbox rows persist call/turn identity, supported `surface`/`voice_context` metadata
and whether a submission steered existing work. Normal acknowledgement and
uncertain-delivery reconciliation remain in charge. Uncertain steering is never
retried as a new command. Late audio/callbacks are fenced by call/input generation.
The Room migration preserves existing queued messages and pins.

## Diagnostics and acceptance

`VoiceTimings` records microphone readiness, endpointing, STT, first Hermes text,
first audio callback and local stop duration separately, without transcript text. All lines are `name=value` under the
`VoiceTiming` logcat tag: `end_of_speech_to_first_audio_ms` (the endpoint wait plus the time to the first audio
callback), `playback_underruns` and `prebuffer_ms` per reply, `inter_chunk_gap_ms` for each audible silence between
audio chunks (silence still covered by buffered audio is not counted), `held_merged_parts` and `hold_expired`, and a
`summary` line at the end of each call with turn count, underruns and p50/p90 of end-to-audio and gap. Targets measured
from these on the S22: end of speech to first audio p50 at most 2.5 s and p90 at most 4 s for a turn without tools (5 and
8 s with tools), gap between sentences p50 at most 250 ms and p90 at most 600 ms, no more than one underrun per ten
replies, and the adaptive wait within 700 to 1,400 ms plus a hold of at most 1.5 s.
Callback timing is not an acoustic interruption measurement. Required physical
acceptance includes sustained silence, locked screen, real speech/echo, wired and
Bluetooth routes, interruptions, approvals, long-running work, disconnect and phone
calls. Realtime acceptance additionally requires an operator-configured credential.
No credential provisioning or unattended paid Live sessions are part of rollout.
