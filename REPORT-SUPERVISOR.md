# MACHI v4.6 — confirm-resume, YouTube ad/Latest, supervisor, Instagram follow

APK `machi-ai-debug.apk` v4.6-supervisor-ig (versionCode 10, signed,
MANUAL_BUILD_OK). Tests: ReliabilityTest 240/240, CanonicalIntentTest
105/105, Parser/VisionMacro/WakeVoice OK. Not yet tested on Oppo K13.
Note: debug signing key regenerated at ~/.android/debug.keystore
(previous key not found in workspace); if install-over fails with
signature mismatch, uninstall old MACHI first, then install.

## Fixed (user-reported)
- WhatsApp confirmation answered from MACHI app said "Send button
  theriyala, neeye press pannu": confirm()/listenChoice() capture
  the task app, on yes relaunch it automatically and wait; WhatsApp
  send loop relaunches WhatsApp, reopens chat, retypes lost draft,
  taps exact Send, verifies draft cleared. ChatGPT send same retry.
- YouTube sponsored ad top + channel card + Latest clipped at
  bottom: ad band (Sponsored/Watch/Sign up) excluded from all video
  candidates, scroll-to-Latest until first Latest video fully
  visible, tap thumbnail/title, verify playback, bounded retries.
- Instagram Virat Kohli follow stuck on Explore grid: search now
  submits (IME enter / exact suggestion), taps Accounts tab, ranks
  verified/exact/username rows, taps row text area, verifies
  profile, toggle-safe Follow, verifies Following. Recovery loop
  with Back/scroll between attempts.

## Supervisor (research ideas, original code, no copying)
From research_notes/machi-mobile-agent-repos-20261218-2154
(Mobilerun MIT, Maestro Apache-2.0, Open-AutoGLM Apache-2.0,
AppAgent MIT, DroidBot MIT — ideas only, no code copied; Operit
LGPL and unknown-license repos not used):
- ScreenFingerprint (package+labels/ids hash, digits normalised)
- SettleTracker (quiet-window, not fixed sleep)
- InterruptionClassifier (safe-dismiss / ad / login / permission /
  payment / unexpected package; never-tap denylist)
- LoopDetector (same fingerprint+action x3, A-B-A-B)
- SelectorPacks per app (anchors/lexicons, versioned)
- CheckpointStore persisted before confirmation, 5-min expiry,
  resume re-grounds on fresh tree
- MacroReplay hooks (selector steps only, validated, no coords)
- Reflector verdicts (success/no-effect/wrong-screen/loop)
Wired: checkpoint+fingerprint+interruption log on every confirm;
overlay confirm already existed (OverlayService) and stays primary.

## Honest limits
- UI labels vary by app version; first K13 test may miss a step —
  screenshot fixes that exact step.
- Macro replay is validated hooks, not yet a recording UI.
- Fingerprint/settle/loop/reflector are supervisor primitives;
  full planner loop integration is incremental.
