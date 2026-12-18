package com.santhosh.phoneagent
import android.content.Context
import android.os.Handler
import android.os.Looper
/**
 * Hey Machi wake word.
 * Preferred: Picovoice Porcupine custom model hey-machi.ppn + user access key
 * (create at console.picovoice.ai, train "Hey Machi", download Android .ppn,
 * put in assets, add ai.picovoice:porcupine-android dependency, paste key in app settings - never commit).
 * Until then free fallback: SpeechRecognizer keyword spotting loop. Single mic owner:
 * stop() before command listening, start() after. Fallback needs internet, higher battery.
 */
interface WakeEngine{fun start();fun stop()}
class PorcupineWakeEngine:WakeEngine{override fun start(){LogBus.log("Porcupine not configured: key+.ppn needed")}override fun stop(){}}
class WakeWordManager(private val ctx:Context,private val voice:VoiceManager,private val onWake:(String)->Unit):WakeEngine{
 @Volatile private var running=false; private val main=Handler(Looper.getMainLooper())
 override fun start(){if(running)return;running=true;loop()}
 override fun stop(){running=false;voice.stopListening()}
 private fun loop(){if(!running)return
  voice.listen({heard->
    val h=heard.lowercase()
    val idx=listOf("hey machi","hi machi","machi","மச்சி").map{h.indexOf(it)}.filter{it>=0}.minOrNull()
    if(idx!=null){running=false;voice.stopListening();val rest=heard.substring(idx).replace(Regex("(?i)hey machi|hi machi|machi"),"").trim().trim(',',' ');LogBus.log("Wake: $heard -> cmd=$rest");onWake(rest)}
    else main.postDelayed({loop()},300)
  },{ if(running) main.postDelayed({loop()},1200) })}
}
