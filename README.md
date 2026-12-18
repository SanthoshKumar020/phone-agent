# Phone Agent — voice control for Oppo K13 (Android)

Your voice controls your phone: open apps, WhatsApp message a contact,
search/order on Zomato (stops before payment), ask ChatGPT and hear the
answer, tap / type / scroll / back / home.

## Install (APK)
1. Copy `phone-agent-debug.apk` to the phone, tap it, allow "install unknown apps".
2. Open **Phone Agent** and do the 3 steps on screen:
   1. **Mic permission** — Allow.
   2. **Accessibility** — Settings → Accessibility → Installed apps →
      **Phone Agent Control** → ON → Allow. (ColorOS may ask extra confirm;
      also set Phone Agent battery to "Don't optimise" so the bubble stays.)
   3. **Floating bubble** — Allow display over other apps.
3. Tap **🎤 Bubble start pannu**. A purple mic bubble appears over all apps.
4. Tap bubble → speak. Long-press bubble → stop.

## Commands (Tanglish / English / Tamil)
- "WhatsApp la Sopna ku hi message pannu" → types it, asks confirm, then sends.
- "Zomato la dosa order pannu" → searches, opens dish, ADD, cart. **Payment neeye.**
- "ChatGPT la how to cook idly nu kelu" → types, sends, reads answer aloud.
- "YouTube open pannu" / "open instagram"
- "Scroll pannu", "Back po", "Home po", "Screen la enna irukku"
- "Tap Search", "Type hello"

## Safety (hard-coded)
- Confirm (voice "aama/illa" or on-screen ✓/✕) before sending a message
  or opening cart.
- Stops before payment/checkout. Never types OTP, password, PIN, card.
- No account, no server. Optional free LLM key (Groq etc.) only improves
  understanding of odd phrasings; without it everything is local/offline
  except speech recognition (Google) and the apps themselves.

## Build from source
Needs JDK 17 + Android SDK (platform 34, build-tools 34) + Gradle 8.7:
```
export ANDROID_HOME=$HOME/Android/Sdk
gradle assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```
Or open the folder in Android Studio and press Run.

## Notes / limits
- WhatsApp/Zomato/ChatGPT screens change often; the agent searches by
  visible text ("Search", "Send", "ADD"), so minor UI changes are OK,
  big redesigns may need a prompt tweak in `AgentEngine.kt`.
- Speech recognition uses Google's ta-IN recogniser (internet needed).
  Speak app names clearly: "WhatsApp", "Zomato", "ChatGPT".
- Keep the phone unlocked while commanding. Banking/payment apps may
  block accessibility control — that is by design, do those yourself.
# MACHI AI
Hey Machi wake word, dark UI, foreground service. Phase1-3. See AUDIT.md. Porcupine: console.picovoice.ai train Hey Machi, download .ppn, add key in settings (never commit).

## MACHI AI Phases 4-10 (v3.0)
See REPORT-PHASES-4-10.md. Brain/Tanglish multi-step, briefing/weather/news,
memory/reminders, laptop pairing (windows-agent/, port 8765), phone server
(port 8766), backend/ device registry. Commands: "good morning briefing sollu",
"laptop la Chrome open pannu", "remind me in 10 minutes to study",
"remember that I prefer Tamil", "weather epdi", "news sollu".
