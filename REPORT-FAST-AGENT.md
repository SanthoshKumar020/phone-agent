# MACHI AI — Fast Agent Improvements (research-driven)
Source: research_notes/machi-ai-fast-agent-20261218-1955/report.md (index confidence, no live K13 test yet)

## Implemented
- Fast accessibility: event-driven pruned snapshot cache (visible/interactive only, label hoisting, password redaction, own-package ignored), indexes by label/resourceId/description, 50ms debounce, settle-wait (quiet period) replacing fixed sleeps, pre-flight revalidation (label+bounds drift), ACTION_CLICK→clickable parent→60ms gesture, ACTION_SET_TEXT verify→paste fallback, ACTION_SCROLL + scroll-until with end detection.
- Contact disambiguation: normalize/honorific strip, phonetic fold + Levenshtein scoring, AUTO ≥0.92 & margin ≥0.08 else ASK top options by voice, alias learning. Needs Contacts permission.
- Stop/cancel interrupt anywhere ("machi stop/vendam"), generation counter cancels waits/confirms, TTS barge-in stopSpeaking, partial transcript hook.
- State machine: explicit FSM with allowed transitions, turn IDs, WAKE_VERIFY/ENDPOINTING/PAUSED_CALL states.
- ColorOS health dashboard: mic/accessibility/contacts/battery/notifications/overlay/service checks, fix guidance + deep links, last exit reason.
- Vision fallback hooks: AccessibilityService.takeScreenshot (API30+, canTakeScreenshot), Set-of-Mark numbered element list from pruned tree, tap-miss capture. No cloud VLM key configured — hook only, nothing sent.
- Routines/teach: save/run named multi-step routines by voice; undo last action; privacy dashboard (local log of what left device, clearable).
- Windows UIA-first: optional pywinauto, pruned tree, Invoke/Value/Scroll patterns, click/type/scroll/screen commands, coordinate last resort.
- QR pairing: machi://pair?ip=&code=&exp= payload (paste in app; camera scan not bundled), 300s TTL single-use, scopes, revoke, audit log (no secrets/typed text).
- Backend: 300s pairing, scope narrowing, revoke kills token+tasks, audit table.

## Tests
- Parser/contact Kotlin tests 19/19 PASS. Windows 39/39 OK. Backend 16/16 OK.
- APK v4.0-fast (versionCode 4) manual build MANUAL_BUILD_OK, signed, 1.7MB.

## Honest limits / morning test order
1. Install APK, allow restricted settings, accessibility ON, contacts allow, battery Don't optimise, health check button.
2. "Hey Machi YouTube open pannu" → "scroll pannu" → "machi stop".
3. "WhatsApp la <name> ku hi message pannu" (ambiguous name → should ask which).
4. "health check pannu", "privacy dashboard kaatu", routine teach/run, undo.
5. Laptop: pip install pywinauto qrcode, run agent, paste QR payload in app, "laptop la screen la enna irukku".
- Wake word still SpeechRecognizer fallback (internet, battery); sherpa-onnx KWS + IndicConformer Tamil are next (model downloads, not in APK).
- Vision VLM, camera QR scan, Tailscale/mTLS transport: hooks/docs only.
- Real K13/ColorOS + Windows UIA unverified until device test.
