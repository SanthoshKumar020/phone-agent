# MACHI AI v4.0 — Skydive-level speed strengthening (19 Dec 2026)

6 workers argued/researched/built in parallel; coordinator integrated, fixed
WakeWordManager compile error, built APK, re-zipped, pushed.

## Skydive features -> MACHI feasible equivalents
- Live screen -> on-device overlay status pill + target highlight + numbered
  Set-of-Mark badges (no remote stream; that needs MediaProjection consent).
- Start before sentence ends -> streaming partials: speculative resolve
  (pre-warm tree/contact, never acts) + early intent commit for complete
  whitelist commands, skipping endpoint silence.
- Interrupt -> barge-in "machi stop/vendam", overlay Stop button, bubble
  tap-while-busy stops, generation counter cancels tasks.
- Overlay annotation -> status pill, amber target box + label, SoM badges.

## Workers
1. Speed accessibility: precomputed norms/token index (zero regex lookup),
   label hoisting, off-main-thread rebuild max-wait 120ms, predicate waits
   replacing settle chains in WhatsApp/Zomato/ChatGPT, scroll all scrollables.
2. Wake/STT: sherpa-onnx KWS chosen (Apache, no key/training) over
   openWakeWord/Porcupine; MicFsm single owner, barge-in echo guard,
   early commit, prefer-offline STT. Offline wake NOT running yet: needs
   sherpa AAR + model files (WAKE-OFFLINE.md steps, keyword template).
3. Vision/overlay: macro cache exact-label only, SoM clickable-first,
   screenshot typed refusals (FLAG_SECURE/password/blank), annotated bitmap.
   No VLM wired; hook ready for user's free key.
4. Windows UIA: UIA patterns -> Win32 messages -> click_input -> PyAutoGUI
   last; caches, polling wait, safety classify at UIA layer. 68 tests OK.
5. Security: replay nonce+timestamp, one-time confirm tokens (bare
   confirm:true no longer executes), injection guard, secret redaction,
   LAN-IP-only pairing, QR expiry. LAN HTTP only, trusted Wi-Fi.
6. Tests/reliability: 125 Kotlin reliability checks, windows 68/68,
   backend 33/33; 14 bugs found+fixed (scroll direction, confirmation
   negation, duplicate execution, terminal states, malformed input...).

## Build
APK v4.0-machi-skydive-speed, 1.7MB, signed, MANUAL_BUILD_OK.
Repo: https://github.com/SanthoshKumar020/phone-agent

## Honest limits
- Not tested on Oppo K13 / his Windows PC yet — morning test order:
  install, restricted settings, accessibility ON, battery Don't optimise,
  "Hey Machi YouTube open pannu", scroll, stop, WhatsApp confirm, laptop pair.
- Wake fallback online-biased until sherpa AAR+model land.
- No VLM, no remote live stream, LAN-only pairing, plain HTTP on LAN.
- Latency gains reasoned, not device-benchmarked.
