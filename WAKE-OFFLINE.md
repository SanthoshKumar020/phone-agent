# MACHI wake word + offline STT — engine decision & integration

Status today: wake runs on the SpeechRecognizer fallback loop
(online-biased). No offline engine is linked, no model files are in
the repo, and no API key exists anywhere in this codebase. This doc
is the argument for what to link first and the exact steps, so the
next build can flip `SherpaOnnxWakeEngine.availability()` to true
without redesigning anything. Code: `WakeWordManager.kt` (engines +
selection), `VoiceManager.kt` (mic sessions, partials, barge-in),
`VoiceLogic.kt` (mic FSM, stop/early-commit/wake-phrase logic).

## 1. The argument: sherpa-onnx KWS vs openWakeWord vs Porcupine

| | sherpa-onnx KWS | openWakeWord | Porcupine |
|---|---|---|---|
| Custom "hey machi" | Text file of BPE-tokenized phrases; **no training** | Train classifier on synthetic TTS + augmentation (~1h Colab-class work, then tuning) | Console: type phrase, download `.ppn` |
| Android | Kotlin API + AAR, streaming 16kHz | DIY: ONNX Runtime, 3-stage pipeline (melspectrogram → embedding → classifier, 80ms frames) | Official SDK |
| Size / CPU | Zipformer ~3.3M params, ~5MB int8 | ~200KB classifier + shared feature models (~3MB) | ~200KB–1MB, very low CPU |
| Licence / cost | Apache-2.0 stack, model zoo free | Code Apache-2.0; **pretrained heads CC-BY-NC-SA** — a paid MACHI must ship only a self-trained head, and shared feature-model licensing needs a careful read | Commercial; free tier is evaluation, not a shipping plan (verify current terms with Picovoice directly) |
| Key / account | None | None | Access key required, per-app |
| Failure mode | English BPE model on Tanglish-accented "machi": may need spelling variants + threshold tuning; false accepts possible | Synthetic-only training may miss the user's real voice/room until verifier/real samples added | Vendor lock-in + recurring cost; best accuracy of the three |
| Bonus | Same runtime later serves offline Tamil STT (IndicConformer), VAD, TTS — one native dependency for the whole offline stack | Classifier quality can beat KWS after tuning; tiny | — |

**Decision: sherpa-onnx KWS first.** It is the only option that is
free, commercial-safe, keyless, training-free, and reuses the same
runtime we need for offline Tamil STT. openWakeWord is the parallel
experiment if sherpa false-accepts on the K13 are unacceptable —
train our own head, never ship a pretrained CC-BY-NC-SA head in a
paid build. Porcupine only if MACHI revenue justifies a licence and
accuracy is still the blocker; do not build on its free tier.

Research basis: `~/workspace/research_notes/machi-ai-fast-agent-20261218-1955/report.md` §2–§3, §6.

## 2. Keyword file (template in repo)

Template: `app/src/main/assets/sherpa-kws/keywords.input.txt.template`
(phrases + boost/threshold/alias, **not** yet tokenized). sherpa
needs BPE tokens, generated with the model's own `bpe.model`:

```bash
pip install sherpa-onnx   # provides sherpa-onnx-cli
sherpa-onnx-cli text2token \
  --tokens <model-dir>/tokens.txt \
  --tokens-type bpe \
  --bpe-model <model-dir>/bpe.model \
  keywords.input.txt keywords.txt
```

(Confirm flag spelling with `sherpa-onnx-cli text2token --help` for
the installed version.) Output lines look like
`▁HE Y ▁MA CHI :2.0 #0.25 @HEY_MACHI` — tokens, `:boosting-score`,
`#trigger-threshold` (0–1, lower = easier), `@alias` returned to the
app. Do not hand-write tokens; a wrong token silently never fires.
Put the generated file at `assets/sherpa-kws/keywords.txt`.

Tuning: start `HEY MACHI :2.0 #0.25`, bare `MACHI` at a higher
threshold (`#0.4`) or drop it if false accepts appear. Measure on
the K13: false accepts/hour against Tamil+English TV/YouTube audio,
false rejects at 1m/3m, fan noise. Adjust `#` per phrase, not globally.

## 3. sherpa-onnx integration steps (the remaining work)

1. **Model**: download a sherpa-onnx KWS Zipformer model (the
   research report names `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01`,
   English, int8) from the sherpa-onnx model zoo / GitHub releases.
   Verify the archive contents; copy encoder/decoder/joiner `.onnx`
   (int8 variants), `tokens.txt`, `bpe.model` into
   `app/src/main/assets/sherpa-kws/`. Record source URL + sha256 in
   this file when done. Do not rename files to invented names —
   `SherpaOnnxWakeEngine.availability()` matches `encoder*`,
   `decoder*`, `joiner*`, `tokens.txt`, `keywords.txt`.
2. **AAR**: add the sherpa-onnx Android AAR from the same release
   (or build with the repo's `build-android.sh arm64-v8a`) as a
   Gradle dependency — this is a `build.gradle.kts` change, outside
   the wake/voice file scope of the change that wrote this doc.
   Pin the version; check the Kotlin keyword-spotter example **in
   that release** for exact class/config names before wiring
   (`KeywordSpotter`, `KeywordSpotterConfig`, transducer model
   config with encoder/decoder/joiner/tokens, `keywordsFile`,
   score/threshold). The availability probe already checks for
   `com.k2fsa.sherpa.onnx.KeywordSpotter`; correct it if the pinned
   AAR differs.
3. **Audio loop** (in `SherpaOnnxWakeEngine.start/stop`, replacing
   the stub): one `AudioRecord`, 16kHz mono PCM16,
   `VOICE_COMMUNICATION` source (AEC path) — try `UNPROCESSED` only
   if wake accuracy suffers. Dedicated thread,
   `THREAD_PRIORITY_URGENT_AUDIO`. Feed float samples to the
   spotter stream (`acceptWaveform`), decode while ready, read
   result keyword; on detect, reset the stream, release the mic via
   `MachiMic` (acquire `MicOwner.WAKE` for the whole loop so command
   listen/TTS preempt it exactly like the fallback engine), and emit
   `WakeEvent(alias, trailingCommand = "", …)`. Trailing command is
   empty for KWS (it spots a phrase, not a transcript) — the service
   then speaks "Sollu machi" and listens, as today. Keep a 1.5–2s
   pre-roll ring buffer if we later want one-breath commands.
4. **Barge-in keywords**: the template also lists `MACHI STOP` /
   `MACHI VENDAM` aliases. A second spotter stream (or same stream,
   alias-routed) during TTS gives true offline barge-in, replacing
   the SpeechRecognizer stop-listener in `VoiceManager`, which has
   no guaranteed AEC and is gated to long replies for that reason.
5. **Survival**: mic foreground service must start while the app is
   visible (Android 14+ while-in-use rule; already the flow via
   MainActivity Start button). ColorOS battery/auto-launch
   exemptions are user settings — HealthCheck already guides them.
6. **Verify on K13** (not emulator): wake latency, FA/hr, FR at
   distance, battery %/hour standby, behaviour after ColorOS kills
   and reboots the app (one-tap resume, no silent resurrection).

## 4. openWakeWord, if sherpa disappoints

Train a `hey_machi` classifier with the openWakeWord training
notebook: positives from multiple TTS voices including Indian
English / Tamil-accented, negatives from the standard corpus plus
recordings of the user's home, RIR/noise/pitch augmentation. Ship
`melspectrogram.onnx`, `embedding_model.onnx`, `hey_machi.onnx`
under `assets/openwakeword/` + ONNX Runtime dependency; pipeline is
80ms/1280-sample frames through the three models, threshold tuned
for <0.5 false accepts/hour. `OpenWakeWordEngine.availability()`
already probes for exactly these files. Licence check before any
paid release: self-trained head only.

## 5. Offline STT (next, same runtime)

Wake is only half of "offline". Command STT today is
SpeechRecognizer ta-IN with `EXTRA_PREFER_OFFLINE` + on-device
recognizer when the phone has the pack — a hint, not a guarantee.
The research recommendation is sherpa-onnx + AI4Bharat
IndicConformer per-language Tamil CTC int8 (~140–198MB, download on
demand, sha256-verified, not in the APK) with transliteration to
Tanglish and hotword biasing for app/contact names. That slots
behind `VoiceManager.listen()` without changing callers: same
partial/result callbacks, real streaming partials, and early commit
already implemented on top.

## 6. What is implemented now (no model needed)

- Engine abstraction + availability-driven selection with logged
  skip reasons; MainActivity shows the active wake engine.
- Mic FSM single-owner (`MachiMic`): wake < barge-in < speak <
  command listen preemption, turn IDs drop stale callbacks, wake
  auto-resumes when the mic frees.
- Streaming partials → speculative hook + early intent commit for
  complete whitelist commands (never slot-filling commands).
- Barge-in stop ("machi stop/vendam/niruthu") during long TTS,
  echo-guarded against our own spoken text.
- Wake phrase fires from partials in the fallback engine, trailing
  command preserved; network-error backoff in standby.
