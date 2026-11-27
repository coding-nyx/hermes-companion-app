# On-device speech-to-text for Hermes voice

Status: **implemented, not yet verified on the S22** (2026-11-27, branch `revamp/stt-ondevice`).

Decision (user, 2026-11-27): lab is not capable of local models and its Whisper models are being purged, so the
phone transcribes. This replaced the WP-S0 go/no-go gate. Built: the `UtteranceTranscriber` seam, the Parakeet
transcriber (WP-S1); model download, Settings › Speech and the start-sheet notice (WP-S2); release packaging,
R8 rules and credits (WP-S3). Product behaviour is in `docs/protocol/voice.md` § Where the caller is transcribed.
Open: speed, memory, heat and accuracy on the S22 with real speech (WP-S4), Moonshine as a smaller second
model, and a multilingual model for Hindi. Original research status: 2026-11-26, branch `revamp/stt-research`.

## 1. Problem

In Hermes voice (`SpeechBackend.HOST`), `ContinuousSpeechCapture` endpoints each utterance (16 kHz mono PCM16 WAV, `VOICE_COMMUNICATION` with AEC and NoiseSuppressor, at most 30 s). `VoiceSessionController.runSpeech` then sends it to `POST /api/audio/transcribe` through `NativeSpeechTransport.transcribe`. On lab, Hermes transcribes with faster-whisper **base** on a 4-core CPU. The logs read "via local whisper (base, lang=en …)". The profile's `large-v3` setting never takes effect: the model isn't downloaded, and a 24 Nov attempt to run a bigger model was OOM-killed.

The user speaks Indian English (phone locale en-IN). On the Svarah Indian-accent benchmark, Whisper base scores **13.6% WER**, against 8.3% for medium and 7.2% for large ([Svarah](https://github.com/AI4Bharat/Svarah), [paper](https://arxiv.org/abs/2305.15760)). That gap is the accuracy the user is missing.

**Decision (user):** no STT model on lab. Transcribe on the phone, a Galaxy S22 (SM-S901E, Snapdragon 8 Gen 1, 8 GB RAM, Android 16). Everything else in the loop stays as it is: endpointing, barge-in, echo filtering, the agent turn and host TTS.

## 2. The seam in today's code

Utterances already arrive as complete WAV buffers, and the loop calls one function per utterance (`VoiceSessionController.transcribe(transport, wav)`, with a 45 s timeout and one retry). So an **offline, whole-utterance** recogniser fits without touching capture, endpointing or the reply path. Streaming partials aren't needed: the UI shows "Hearing you…" from the level meter, not from partial text.

## 3. Options

| Option | Accuracy evidence | Latency on the S22 | Size and RAM | Licence | Fit |
| --- | --- | --- | --- | --- | --- |
| **A. Android on-device `SpeechRecognizer`**, fed our audio through `RecognizerIntent.EXTRA_AUDIO_SOURCE` (API 33+; present in our compileSdk 35 jar, with encoding, rate and channel extras, `checkRecognitionSupport` and `triggerModelDownload`) | Google's recogniser, IN model, scored 20.7% WER on Svarah in 2023, worse than Whisper base. en-IN isn't listed as an on-device locale for ML Kit's basic mode | Fast (on-device) | 0 MB in the APK; Google downloads the pack | Platform | Cheap to try, but unproven: whether the on-device recogniser honours `EXTRA_AUDIO_SOURCE` isn't documented. Letting it own the mic instead would conflict with our `AudioRecord`, AEC and barge-in during playback |
| **A′. ML Kit GenAI Speech Recognition** ([docs](https://developers.google.com/ml-kit/genai/speech-recognition/android)) | Advanced mode (Gemini Nano) isn't available on SM8450 / S22. Basic mode is option A | n/a | n/a | Alpha API | Not viable on this phone |
| **B1. NVIDIA Parakeet TDT 0.6B v2, int8, via sherpa-onnx** ([model](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v2), [int8 export](https://huggingface.co/csukuangfj/sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8)) | Open ASR leaderboard average **6.05% WER**, better than Whisper large-v3. Robust to noise and telephony audio. No published Indian-accent figure; trained on 120k h including YouTube-scale data. Outputs punctuation and capitals | Not published for this chip. One vendor reports RTF 0.12 on Android with NNAPI for the v3 int8 export ([soniqo](https://soniqo.audio/guides/parakeet/android)). FastConformer scales with utterance length, with no 30 s padding | **661 MB** model download (encoder 652 MB, decoder 7 MB, joiner 2 MB). Expect about 1–1.5 GB RAM while loaded | CC-BY-4.0 (attribution required) | **Recommended**, subject to the S0 benchmark |
| **B2. Moonshine base, int8, via sherpa-onnx** ([model](https://huggingface.co/UsefulSensors/moonshine-base), [int8 export](https://huggingface.co/csukuangfj/sherpa-onnx-moonshine-base-en-int8)) | Beats Whisper base.en on the Open ASR leaderboard. Weak on unseen accents: tiny scored 25.9% WER on L2-ARCTIC ([fine-tune card](https://huggingface.co/lucascho/moonshine-tiny-accent-ONNX)) | Built for low latency on variable-length input | **287 MB** download, 61M params, a few hundred MB RAM | MIT | **Fallback** if B1 is too slow or too large |
| **B3. Whisper small / small.en int8** (sherpa-onnx or whisper.cpp) | About 10% WER expected on Svarah, between base (13.6%) and medium (8.3%) | **Too slow**: 7.8 s p50 for a 7 s clip on a vivo X300, a newer and faster SoC, with ExecuTorch on CPU ([Arm](https://developer.arm.com/ai/models/hugging-face/Arm/whisper-small-int8-xnnpack-executorch/whisper-small-int8-pte)). Whisper pads every input to 30 s | About 250–400 MB | MIT / Apache-2.0 | Rejected for live calls |
| **B4. Whisper medium or large-v3-turbo on the phone** | Best Svarah accuracy (7–8%) | Several times slower than small on CPU | 0.8–1.5 GB | MIT | Rejected (latency, RAM) |
| **B5. Whisper on the Hexagon NPU (Qualcomm AI Hub / QNN)** | Same as Whisper | Decoder step about 10–18 ms on the S22 NPU ([AI Hub](https://aihub.qualcomm.com/jobs/jp1je9kkp)); encoder not measured on 8 Gen 1 | Per-SoC compiled models | Mixed | Too much per-device engineering for one release; keep as a later option |
| **C. Samsung's own recogniser** | Undocumented; the phone's default `voice_recognition_service` is Google's | – | – | – | Not a separate option |

**Runtime:** sherpa-onnx (Apache-2.0) has both models behind one Kotlin API: `OfflineRecognizer`, plus `OfflineTransducerModelConfig` with `modelType = "nemo_transducer"`, or `OfflineMoonshineModelConfig`. Models load from file paths (no `AssetManager` needed), and `createStreamWithHotwords` exists for contextual biasing. I verified this against the v2.0.1 AAR.
- The Android AAR is published on GitHub releases, not Maven Central (the group returns 404 there). Pin **v2.0.1** (2026-10-26, SHA-256 `a8d09d1d…0ee7`). v2.0.2 and v2.0.3 are under two weeks old.
- arm64 native libraries total **31 MB**: onnxruntime 22.2 MB, the JNI layer 4.6 MB and the C API 4.3 MB. The full AAR is 49 MB across 4 ABIs.

## 4. Recommendation

1. **Parakeet TDT 0.6B v2 int8 on sherpa-onnx**, downloaded on first use, with **Moonshine base int8** as the smaller fallback in the same code path. Either is one config switch.
2. **Gate the choice on a one-day benchmark on the S22 (WP-S0)**, measuring both models plus option A against the current host `base` on the user's own voice. Accept the winner only if:
   - WER is at most half of the `base` baseline on the user's set;
   - transcription p95 is at most 1.2 s for utterances up to 8 s, after 5 minutes of continuous use (thermal);
   - peak RSS increases by no more than 1.5 GB.
3. **Keep host STT as an explicit, selectable fallback**, never a silent one. The user chose no model on lab, and silently sending audio to the host would contradict that.

## 5. Architecture

```kotlin
/** Turns one endpointed utterance (16 kHz mono PCM16 WAV) into text. Blank means nothing intelligible. */
interface UtteranceTranscriber : AutoCloseable {
    suspend fun transcribe(wav: ByteArray): String
}
class HostTranscriber(private val transport: SpeechTransport) : UtteranceTranscriber   // today's path, unchanged
class OnDeviceTranscriber(private val model: InstalledSpeechModel) : UtteranceTranscriber // sherpa-onnx
```

- **Plug point:** `VoiceSessionController.runSpeech` builds the transcriber when the call starts. The existing `transcribe(...)` helper calls `transcriber.transcribe(wav)`, keeping the timeout, and the retry only for `HostTranscriber`. Echo filtering, barge-in, the dropped-oldest queue and `timings.transcribed()` stay as they are.
- **Threading:**
  - Use one dedicated single-thread dispatcher (`newSingleThreadContext("stt")`) so decodes never overlap.
  - sherpa-onnx `numThreads = 4` targets the big cores.
  - Decoding is CPU-bound, so it must never run on Main or the IO pool. The capture loop keeps posting utterances into the existing channel.
- **Lifetime:**
  - Load the recognizer when the call starts. Show "Getting speech ready…" while preparing, then warm it up with one second of silence.
  - Close it on call end, so the 1–1.5 GB is held only during calls.
  - On `onTrimMemory(RUNNING_CRITICAL)` during a call, keep the model but end the call with a clear notice instead of crashing.
- **Audio preprocessing:** pass PCM16 → float32 samples straight to `OfflineStream.acceptWaveform(samples, 16000)`. There's no re-encode, and the WAV header is stripped.
- **Model storage:**
  - Location: `noBackupFilesDir/stt/<model-id>/<revision>/` (excluded from backup).
  - `ModelManager` downloads each file from a pinned Hugging Face revision URL, checks its SHA-256, and atomically renames a temp directory into place.
  - Download state is not-installed / downloading(progress) / ready / failed. It runs under WorkManager, resumable and on unmetered networks by default.
  - It needs about 1.4 GB free during the download, and "Remove speech model" deletes it.
- **First run:**
  - Settings › Speech shows "On this phone" with "Download (660 MB)".
  - Starting a voice call without the model shows "Speech isn't set up on this phone yet. Download it in Settings" with a direct action. It does not fall back to the host.
  - (As built: the start sheet, the dictation dialog and starts from outside the app all offer the download; see voice.md.)
- **Packaging (as built):**
  - The AAR is fetched by the `fetchSherpaOnnx` Gradle task into `app/libs/` (gitignored) and refused if its SHA-256 differs; it is a normal dependency of every variant. The release APK is universal: it adds 31.7 MB (57.0 → 88.7 MB) because only the speech libraries are packaged, and only for arm64-v8a (the other CPUs' copies are excluded). The rest of the app still runs on any CPU. On a phone that is not 64-bit ARM, Settings shows "On this phone" as unavailable, the model is not offered, and nothing falls back to the host. R8 keeps `com.k2fsa.sherpa.onnx.**` because its native code finds those classes by name.
  - Original plan: add the AAR as a local file dependency (`app/libs/sherpa-onnx-2.0.1.aar`, with its checksum recorded).
  - Original plan, not done: ABI splits or `abiFilters arm64-v8a`. Instead `packaging.jniLibs.excludes` drops the other CPUs' speech libraries, so the app grows by about 31 MB instead of 49 MB and stays universal. `hermesDeviceAbi` still builds a single-CPU APK for a wireless install.
  - The existing `hermesDeviceAbi` property already supports device-only debug builds.
- **Licences:** Parakeet is CC-BY-4.0, so add an attribution line to Settings › About / open-source licences ("Speech recognition: NVIDIA Parakeet TDT 0.6B v2, CC-BY-4.0"). sherpa-onnx and onnxruntime need their Apache-2.0 / MIT notices.

### Settings copy (Settings › Speech)

| Option | One-line description |
| --- | --- |
| On this phone (new, the default once downloaded) | Your voice is turned into words on this phone. Only the words are sent to Hermes. |
| Hermes host | Your Hermes host turns speech into text. Realtime voice, if your host offers it, needs Hermes host. |
| Android voice | Android's built-in speech. You take turns speaking. |

The value row reads "On this phone", "Hermes host" or "Android voice". When the model is missing, it reads "On this phone · not downloaded".

## 6. Risks

1. **Latency on the 8 Gen 1 is unmeasured** for both models. The only Android figure is a vendor claim. WP-S0 exists to measure it.
2. **Indian-accent accuracy for Parakeet is unpublished.** Measure it on the user's voice; Moonshine's accent weakness is documented.
3. **RAM:** 1–1.5 GB on top of the app, WebRTC and the TTS player, on an 8 GB phone with Samsung's aggressive background killing. Unload after calls and test with apps in the background.
4. **Thermals:** sustained 4-thread decoding during long calls. Measure p95 after 5 and 15 minutes.
5. **Code-switching:** both models are English-only, so Hinglish words will be transliterated or dropped. Whisper handles this better but is too slow on the phone. Flag it to the user.
6. **Download size:** a 661 MB first-run download, hosted on Hugging Face. Pin by revision and SHA; if Hugging Face is unreachable, the download fails clearly and can be retried.
7. **Audio front end:** `VOICE_COMMUNICATION` plus a second `NoiseSuppressor` may over-process speech for ASR. AEC is still needed for speakerphone barge-in. Compare in WP-S0 with and without the extra NS.
8. **The sherpa-onnx AAR isn't on Maven Central,** so we vendor a pinned binary and record its checksum.
9. **Option A behaviour on Samsung:** whether `EXTRA_AUDIO_SOURCE` is honoured by the on-device recogniser is unknown. If it isn't, A is out (letting it own the mic breaks barge-in).

## 7. Test plan

- **Accuracy set (the user's voice):** a debug-only "Speech test" screen records 40 prompted utterances and saves the WAVs to app-private storage, with reference text. The prompts cover:
  - bot and host names (knight, ash, coder, lab, hub-11);
  - technical words (gateway, journalctl, Tailscale, pull request);
  - numbers and times;
  - short commands ("no, stop", "yes", "continue");
  - 10 free-form sentences.
  Record in a quiet room and with a fan or TV, on speakerphone and earpiece. The set never leaves the phone unless the user exports it.
- **Benchmark harness (WP-S0):** run each WAV through every engine: host `base` as baseline, Parakeet v2, Moonshine base, and option A if it accepts injected audio. Report WER (normalised for case and punctuation), p50/p95 latency, peak RSS and battery-temperature delta, warm and after 5 and 15 minutes of looping.
- **Unit tests:**
  - `UtteranceTranscriber` contract with fakes (blank, error, cancellation);
  - `ModelManager` checksum, atomic install, resume and delete;
  - settings mapping;
  - the call never falls back to host STT silently.
- **Device tests:** the existing `VoiceTurnDeviceTest` with the on-device transcriber, and the S22 acceptance checklist items in `docs/reviews/2026-11-26-release-revamp.md` (quiet and noisy rooms, barge-in, echo, headset).

## 8. Work packages

| WP | Scope | Estimate |
| --- | --- | --- |
| WP-S0 | Debug speech-test screen, benchmark harness, run on the S22, pick the engine (Parakeet vs Moonshine vs A) | 1–1.5 days |
| WP-S1 | `UtteranceTranscriber` seam, `OnDeviceTranscriber` (sherpa-onnx), call integration, preparing state, memory handling, tests | 1.5–2 days |
| WP-S2 | `ModelManager` (pinned download, SHA, WorkManager, delete), Settings › Speech options and copy, first-run notice | 1.5 days |
| WP-S3 | Packaging (vendored AAR, arm64 ABI filter/splits, licences screen with CC-BY attribution), size check | 0.5–1 day |
| WP-S4 | S22 acceptance, quiet and noisy, 15-minute call | 0.5 day |

## 9. Open questions for the user

1. Is a one-time 661 MB download (Parakeet) acceptable, or should the default be the 287 MB Moonshine with Parakeet optional?
2. Do you mix Hindi into English when talking to the bots? If so, the English-only models will struggle on those words.
3. Should "Hermes host" stay available as a manual option for other hosts that do have a good STT model, or be hidden?
