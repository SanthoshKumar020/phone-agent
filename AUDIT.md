# MACHI AI Phase 1 Audit (existing Phone Agent)
Files inspected: MainActivity, AgentEngine, AgentAccessibilityService, AppLauncher, Core, LlmParser, VoiceManager, OverlayService, manifest, gradle.
Works: accessibility tap/type/scroll, app launch, WhatsApp/Zomato/ChatGPT flows with confirm, local Tanglish parser + optional LLM, TTS/STT ta-IN.
Bugs/risks: bubble primary UX (removed Phase2), no foreground service (ColorOS kills), duplicate mic risk bubble+activity, no wake word, light UI, overlay permission unnecessary, no state machine, speech timeout loops, API key plaintext prefs, QUERY_ALL_PACKAGES Play policy risk, no tests.
Phase2-3 fixes: dark MACHI UI, MachiService foreground mic type + notification stop, WakeWordManager keyword spotting fallback, Porcupine placeholder (needs user Picovoice key + hey-machi.ppn, not invented), mic handoff single owner, state enum.
Limits: screen-off/locked wake depends OEM/Android mic restrictions; fallback recognizer needs internet, not true offline Porcupine; test on Oppo K13 required.
