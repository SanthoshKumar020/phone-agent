# MACHI v4.4 — Tanglish intent + SanRemes harness

APK `machi-ai-debug.apk` v4.4-tanglish-harness (versionCode 8,
signed, MANUAL_BUILD_OK). Tests: CanonicalIntentTest 105/105,
ReliabilityTest 201/201. Not yet tested on Oppo K13.

## Fixed (user-reported)
- "Instagram open panni vj siddhu vlogs page follow kudu" said
  Puriyala → canonical schema parser (app+entity+action, any word
  order) + Instagram follow/like, YouTube subscribe/like,
  toggle-safe (already Following/Subscribed/Liked never re-taps).
- "Notes open panni plus icon click panni adhula hi machi nu type
  pannu" → generic multi-step AppFlow (tap plus/new/compose/search
  icon incl. FAB fallback, then type).
- "Gmail open panni recent gmail ena message iruku nu sollu
  parthu" → read-recent flow speaks sender/subject/snippet lines.
- Calling asked user to press dial → resolve number, confirm once
  (masked), ACTION_CALL with CALL_PHONE permission, else dialer +
  automatic call-button tap. Never asks user to press dial.
- Bare "Puriyala" banned everywhere: echo heard + one question +
  numbered options/examples; app-not-installed offers
  1) Play Store 2) website 3) cancel.

## SanRemes harness taken (detail: SANREMES-HARNESS.md)
Governance gate allow/ask/deny fail-closed, approval levels,
tool registry + find_tool, skill registry, planner with verify
points, bounded retry/recovery, specialist modes, memory/context
+ continue, hash-chained audit + failure journal, LLM routing
(local first, free-model optional key), persisted task queue,
browser patterns (safe dismiss, never consent/login/pay),
deterministic planner/safety/verifier review board.
No AGI claims.

## Honest limits
- Instagram/YouTube/Notes/Gmail UI labels vary by version; flows
  verify and recover, but first K13 test may miss a step —
  screenshot fixes that exact step.
- Like on Instagram opens first grid post; YouTube like plays
  first video first.
- Vision/VLM fallback, semantic memory, skill packs, audit
  export and full web-agent loop are hooks, not wired.
- CALL_PHONE/READ_CONTACTS now requested in app; without them,
  call falls back to dialer auto-tap and contact names may not
  resolve to numbers.
