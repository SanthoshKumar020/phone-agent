# MACHI AI — Phases 4-10 Complete (19 Dec 2026 overnight)

## Delivered
- **APK** `machi-ai-debug.apk` v3.0-machi-phases4-10 (1.6MB, signed, verified badging)
- **Windows agent** `windows-agent/` + `machi-windows-agent.zip` (stdlib Python, port 8765)
- **Backend** `backend/` (stdlib + SQLite, port 8766, device registry + task queue)
- Repo: https://github.com/SanthoshKumar020/phone-agent

## Phase 4 AI Brain
Hybrid: local Tanglish/English/Tamil intent parser first, optional user LLM key fallback only.
Tool registry (Brain.kt), clarification questions, multi-step commands
("YouTube open pannu apram scroll pannu"), history context.

## Phase 5 Advanced phone control
Preserved WhatsApp (confirm), Zomato (stop before payment), ChatGPT read-aloud,
tap/type/scroll/back/home/read screen. Added: call (dialer, user presses call),
reminders, timer, website, web search, settings pages, share, media/volume,
torch, phone status (battery/storage/time), notifications (user grants access).

## Phase 6 Windows agent
Pairing code → hashed token, unauthenticated = 401. Open Chrome/VS Code/Notepad/
Explorer/allowlisted apps, Google search, websites, system info, file search
(user folders), organize-downloads preview only, create/rename/move/copy/close
only with confirm, terminal allowlist only, delete always refused,
payment/OTP/password refused.

## Phase 7 Phone ↔ Computer
LAN pairing: agent shows IP + 6-digit code → enter in MACHI app → token stored.
"Laptop la Chrome open pannu" from phone. Computer→phone: start Phone Server
in app (port 8766, token shown), POST /command with Bearer token.
Backend device registry/task queue for later remote use (needs HTTPS before internet).

## Phase 8 Memory & reminders
User-controlled facts/history/reminders on phone, view + delete-all in app,
voice remember/recall/forget. Sensitive data never stored. Reminder alarms + notifications.

## Phase 9 Proactive
"Good morning briefing": date/time, battery, storage, reminders,
real weather (Open-Meteo, no key, default Chennai — change pref city),
notifications summary. "News sollu": real Google News RSS headlines.
Nothing invented; offline = says so.

## Phase 10 Security & tests
Risk layer (LOW/MEDIUM/HIGH/NEVER), confirmations before send/call/share/
laptop-risky actions, stop before payment, never OTP/password/PIN/card,
allowBackup=false, hashed tokens, pairing single-use + attempt limit.
Tests: Android parser 11/11 PASS, Windows agent 20/20 OK, backend 8/8 OK.
APK manual build (kotlinc+aapt2+d8+apksigner) MANUAL_BUILD_OK.

## Honest limits / next on device
- Not yet tested on Oppo K13 / his Windows PC — first test order:
  1) Install APK (Play Protect/restricted-settings steps as before)
  2) "Hey Machi, YouTube open pannu" 3) "Good morning briefing sollu"
  4) Laptop: unzip windows agent, `python machi_agent.py`, allow Private firewall,
     pair IP+code in app, "Laptop la Chrome open pannu"
- Wake word still fallback recognizer (internet); true offline needs his
  Picovoice key + hey-machi.ppn (not invented).
- LAN only by design; never port-forward. Backend remote needs HTTPS.
- WhatsApp/Zomato/ChatGPT automation depends on their UI text.
