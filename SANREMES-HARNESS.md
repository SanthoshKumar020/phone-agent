# SanRemes harness patterns taken into MACHI

Inspected `~/workspace/sanremes` (server/, docs/approval-levels.md,
docs/governance-gate.md, docs/memory.md, docs/agents-tool-bridge.md).
MACHI is a deterministic phone-control assistant with an optional
LLM parser. It is not AGI and makes no such claim.

## Taken (adapted, phone-sized)

| SanRemes pattern | MACHI adaptation | Where |
|---|---|---|
| Governance gate: every tool call `allow \| deny \| ask`, fail-closed, deny beats Full Access, hash-chained audit | `GovernanceGate.evaluate()` before every command; deny floor = secrets/payment/delete at any level; ask = send/call/order/undo-toggle; `AuditLog` SHA-256 hash chain, local, redacted, capped | `Harness.kt`, `AgentEngine.handleUtterance` |
| Approval levels (Ask / Auto-accept / Approve-for-me / Full access, safety floor cannot be skipped) | `ApprovalLevel.ASK / AUTO_SAFE / FULL`; default AUTO_SAFE; FULL still cannot skip deny floor | `Harness.kt` |
| Tool catalog + `find_tool` bridge (search tools, top-3 schemas) | `ToolRegistry` named tools with risk + Tanglish example; `findTool(query)` top-3 | `Harness.kt`, `Brain.tools` |
| Planner / plan-then-act with verify | `Planner.plan()` decomposes AppTask/AppFlow/WhatsApp/Call into steps with verify points, logged before tapping | `Harness.kt` |
| Bounded retry / recovery (app-trigger retry, reflection) | `RetryPolicy` capped attempts + backoff; existing popup/stuck recovery loops are bounded and verify after every tap | `Harness.kt`, `RecoveryLogic.kt` |
| Bots / templates (specialist bots with own tools/memory) | Specialist modes Normal/Job/Content/Phone-control with tool subsets; voice "job mode on pannu" | `MachiMode`, parser + engine |
| Bot memory: plain files, redaction before disk, journal + undo, user-controlled | Existing memory/routines/history + redaction; added `FailureJournal` (unknown/clarified utterances, redacted, capped) so failures become new parser rules; undo stack already present | `Harness.kt`, `MemoryManager.kt` |
| Ask cards (numbered options, never dead-end) | Clarify commands: echo + one question + numbered options, pending task resumes | `CanonicalIntent.kt`, engine `clarify()` |
| Admission/golden tests | Tanglish corpus tests (canonical + reliability suites) must pass before build | `tests/` |

## Not taken (does not fit a phone agent)

- Multi-bot coordination, rooms, Chief/teammate threads: one user,
  one phone; modes cover the useful part.
- MCP servers, provider engines, cloud boxes, VPS deploy: MACHI
  runs on-device; laptop link is LAN pairing only.
- Full Access default: phone actions are consequential (calls,
  messages), so MACHI defaults to AUTO_SAFE with confirmations.
- Filesystem bot workspaces / SOUL.md: memory stays in app prefs,
  user-visible and clearable, no credential storage.

## The 10, honestly: real vs hook

1. **Harness plan-tool-verify** — REAL: `Planner` steps+verify logged
   pre-tap; flows verify state after taps (chat open, playing,
   Following/Subscribed). Hook: plan is not yet shown in UI.
2. **Tool registry / skills** — REAL: `ToolRegistry` + `findTool`,
   `SkillRegistry`, teachable routines, "skills enna irukku".
   Hook: skills are templates, not downloadable packs.
3. **Memory / context** — REAL: facts, routines, history, aliases,
   reminders, `TaskContext` last-task + "continue pannu", failure
   journal. Hook: no semantic/vector recall.
4. **Safety** — REAL: governance gate deny floor, confirmations,
   toggle safety, secret redaction, injection guard, privacy log.
5. **Retry / recovery** — REAL: bounded attempts, popup dismiss
   lexicon, avatar-popup and Latest-video recovery, stuck detector,
   left-app catch-all. Hook: vision fallback is hooks, no VLM wired.
6. **Multi-bot review** — REAL as deterministic roles: planner +
   safety + verifier vote in `ReviewBoard` before execution.
   Hook: not separate LLM bots (by design — instant, offline).
7. **Logs / audit** — REAL: hash-chained `AuditLog`, privacy log,
   failure journal, in-app log. Hook: no export UI yet.
8. **LLM routing, free models, optional key** — REAL: local parser
   first; LLM only on Unknown with user's own free key
   (Groq/OpenRouter/Gemini OpenAI-compatible), `LlmRouter` picks by
   complexity. No key = nothing leaves the phone.
9. **Task queue / reminders** — REAL: persisted FIFO `TaskQueue`
   (busy commands queue and drain in order), AlarmManager reminders.
10. **Browser automation patterns** — REAL: search-query stripping,
    settle waits, safe-sheet dismissal, never-tap list
    (consent/login/pay). Hook: no full web-agent browsing loop.
