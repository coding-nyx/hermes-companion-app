# Speech lab: on-device speech-to-text probe (WP-S0)

Status: built 2026-11-26 on `revamp/stt-probe`. Debug builds only; release builds contain neither the screen nor sherpa-onnx.
Decision doc: [on-device-stt.md](on-device-stt.md).

## What it is

A debug screen on the phone that:

1. Shows 40 fixed prompts and records you reading each one, using the same microphone front end as a Hermes voice call: `VOICE_COMMUNICATION`, 16 kHz mono PCM16, echo cancellation, and the extra noise suppressor unless you turn it off.
2. Downloads an on-device model on first use and transcribes every recording on the phone. It scores word error rate (WER) against the prompt, latency, real-time factor, memory and battery temperature.
3. Optionally sends the same recordings to your connected Hermes host, which today is Whisper `base` on lab. This gives the baseline on identical audio.
4. Exports everything as one zip through the share sheet. Nothing is uploaded unless you share it, or turn on "Compare with host".

Models: **Parakeet TDT 0.6B v2** (default, 661 MB) and **Moonshine base** (287 MB, the fallback). Both are pinned by Hugging Face revision and per-file SHA-256 in `SpeechModels.kt`. Adding a model, for example a multilingual one later, is one more entry there.

## Steps for you

1. Install a debug build from `revamp/stt-probe` on the S22. Its device-only variant is smaller:
   `./gradlew :app:assembleDebug -PhermesDeviceAbi=arm64-v8a`, then install `app/build/outputs/apk/debug/app-debug.apk`.
2. Open **More › Settings**, scroll to **Developer** and tap **Speech lab**. The row only exists in debug builds.
3. Under **On-device model**, tap **Download** for Parakeet. Stay on Wi-Fi, because it's 661 MB. The screen stays awake while it downloads.
   - If it stops, tap **Resume download** and it continues from where it left off.
   - Each file is checked before use; a bad file is deleted and you're told.
4. **Record the prompts.** Tap **Record**, read the line the way you'd say it to a bot, then tap **Stop**.
   - Under 0.3 s isn't kept; 30 s is the maximum, the same as in a call.
   - **Record again** replaces a take.
   - Do as many as you can. All 40 is best, and at least 20 gives a fair number.
   - Use a normal room, holding the phone as you would in a voice call.
5. Optional extra sets, recorded the same way:
   - **Noisy:** with a fan or TV on, re-record a few prompts.
   - **Noise suppression check:** turn off **Extra noise suppression**, then re-record a few prompts. That take is labelled "no extra noise suppression".
6. **Run the benchmark:**
   - Turn on **Compare with host** so lab's Whisper `base` is scored on the same audio.
   - Leave **Use 4 threads** on.
   - Tap **Run benchmark**. A first run of 40 prompts takes a few minutes. Results appear under each prompt and as summary lines.
7. Optional, for the speed bar: turn on **Run for 5 minutes**, turn **Compare with host** off, and run again. It loops your recordings for five minutes and then measures one more pass while the phone is warm.
8. Optional: select **Moonshine base**, download it and run once, to compare.
9. Tap **Share results** and send the zip to yourself. It contains:
   - `recordings/` (WAV plus reference text);
   - `results.csv`;
   - `summary.txt`.

You can leave and come back at any point. Recordings and results are saved as they happen. **Stop** ends a run and keeps what was measured.

## How we read the results

`summary.txt` has one line per engine for the latest run:

```
parakeet-tdt-0.6b-v2-int8: WER 4.1% (12/290 words) over 40 · p50 410 ms · p95 780 ms · p95 ≤8 s 720 ms · RTF 0.14 · peak PSS 1310 MB · pass 1 p95 760 ms → pass 9 p95 840 ms
host: WER 11.0% (32/290 words) over 40 · p50 1650 ms · p95 2400 ms · …
```

(The numbers above are illustrative.)

Go/no-go, from the decision doc:

| Bar | Where to read it |
| --- | --- |
| WER at most half of the host baseline | `WER` on the model line vs the `host` line |
| p95 at most 1.2 s for utterances up to 8 s, after 5 minutes of use | `p95 ≤8 s` on the last pass of a **Run for 5 minutes** run (`pass N p95`) |
| Peak memory increase at most 1.5 GB | "Memory (PSS): before load … after load …" and `peak PSS` |

`results.csv` has one row per utterance per engine per pass:

```
prompt,engine,run,pass,errors,reference_words,wer,latency_ms,duration_ms,rtf,peak_native_mb,peak_pss_mb,battery_c,elapsed_ms,text,error
```

- **Prompts:** `prompt` is `p01`–`p40`. The reference text is in `recordings/pNN.json` (`reference`, `durationMs`, `extraNoiseSuppression`).
- **Comparisons:** to compare noise suppression on and off, or quiet and noisy, filter rows by the recording's metadata.
- **Hard prompts:** sort by `wer` per engine to see which prompts each engine gets wrong (names, numbers, technical words).
- **Thermals:** `battery_c` and `elapsed_ms` show heating over a 5-minute run.

**WER normalisation** (`WordErrorRate.kt`) treats these pairs as the same:
- "5:30 pm" and "five thirty p.m.";
- "2,500" and "two thousand five hundred";
- "14th" and "fourteenth";
- "4 8 1 9" and "four eight one nine";
- "hub-11" and "hub 11";
- "Don't" and "dont".

It's deliberately simple and applied identically to every engine, so comparisons are fair. Absolute numbers can read slightly high when an engine writes a number in a form not covered.

## Notes and limits

- **Phones only:** sherpa-onnx ships for arm64 in this build. On an x86 emulator the screen works for recording, but the benchmark reports that native code is missing for this CPU.
- **Memory:**
  - `peak PSS` is sampled every 200 ms during each decode. It can miss a very short spike, but it shows the sustained cost.
  - `peak_native_mb` is the native heap only. ONNX Runtime's memory-mapped weights show up in PSS, not there.
- **Host comparison:**
  - It uses today's call path (`POST /api/audio/transcribe`) with your current host and profile.
  - It doesn't freeze speech settings with a snapshot, so a settings change during a run would change the baseline.
- **Build:**
  - The sherpa-onnx AAR (`app/libs/sherpa-onnx-2.0.1.aar`, 49 MB) is gitignored. Gradle's `fetchSherpaOnnx` downloads it from the GitHub release on first build and refuses it unless its SHA-256 matches.
  - `hands-recorder` separately uses sherpa-onnx 2.0.3. Consolidate the version in WP-S3.
- **Scope:** nothing here changes voice calls. WP-S1 adds the `UtteranceTranscriber` seam to the call loop once the numbers pick the engine.
