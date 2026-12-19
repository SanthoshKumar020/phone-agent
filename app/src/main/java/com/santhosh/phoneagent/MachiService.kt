package com.santhosh.phoneagent
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
class MachiService:Service(){
 private lateinit var voice:VoiceManager; private lateinit var engine:AgentEngine; private lateinit var wake:WakeWordManager
 @Volatile private var destroyed=false
 private val mainHandler=Handler(Looper.getMainLooper())
 private val restartRunnable=Runnable{if(!destroyed&&instance===this){MachiStatus.transition(MachiState.STANDBY);wake.start()}}
 override fun onBind(i:Intent?)=null
 override fun onCreate(){super.onCreate();instance=this;MachiStatus.transition(MachiState.INITIALIZING)
  voice=VoiceManager(this)
  engine=AgentEngine(this,voice){q,cb-> // voice confirm fallback
    MachiStatus.transition(MachiState.WAITING_FOR_CONFIRMATION)
    // Single-answer guard: result/error/preempt races must answer once.
    val answered=java.util.concurrent.atomic.AtomicBoolean(false)
    fun answer(v:Boolean){if(answered.compareAndSet(false,true))cb(v)}
    voice.speakAndThen("$q Aama na aama sollu, vendaam na illa sollu",2200){
      // Confirmation listen: earlyCommit=false always (a partial
      // must never answer a send/order/call confirmation early).
      // Pure-yes only via CommandParser.isYes: substring matching
      // here used to answer YES to "aama vendam"/"yes illa".
      // A preempted listen means the engine's own confirm listen
      // took the mic and will answer — never answer false for it.
      voice.listen({a->answer(CommandParser.isYes(a))},
        {e->if(e!=VOICE_PREEMPTED_MSG)answer(false)},null,false)}}
  // Barge-in must stop the TASK, not just silence TTS (onBargeIn was
  // unwired everywhere; "machi stop" during a long reply/confirm
  // question left the engine acting). engine.stop() also speaks
  // the acknowledgement and cancels the worker generation.
  voice.onBargeIn={if(!destroyed)engine.stop()}
  wake=WakeWordManager(this,voice){cmd->
    if(destroyed)return@WakeWordManager
    MachiStatus.transition(MachiState.WAKE_WORD_DETECTED)
    // finally: wake must resume even if handling throws, or voice
    // stop/steer is dead until the service restarts.
    if(cmd.isNotBlank()){MachiStatus.lastCommand=cmd;MachiStatus.transition(MachiState.EXECUTING)
      try{engine.handleUtterance(cmd)}finally{restartDelayed()}}
    else voice.speakAndThen("Sollu machi",1000){MachiStatus.transition(MachiState.LISTENING)
      voice.listen({MachiStatus.lastCommand=it;try{engine.handleUtterance(it)}finally{restartDelayed()}},
        {voice.speak(it);restartDelayed()})}}
  // Mic-type FGS throws SecurityException on Android 14+ when
  // RECORD_AUDIO is not granted yet (Start tapped before granting).
  // Fail soft: log + stopSelf instead of crashing the process.
  if(!startForegroundNotif()){LogBus.log("MACHI start failed: mic permission/FGS — permission kuduthutu marupadiyum Start pannu");stopSelf();return}
  wake.start(); MachiStatus.transition(MachiState.STANDBY); LogBus.log("MACHI standby: Hey Machi sollu")}
 // Wake resumes 1.5s after a command starts (was 6s): during silent
 // execution there was otherwise NO voice stop/steer path at all for
 // the first 6s of every task. Safe because SPEAK/LISTEN preempt the
 // wake session via MachiMic and onFreed resumes it; a mid-task
 // "hey machi stop" reaches handleUtterance's stop check before the
 // busy queue, and a steer command queues with a spoken ack.
 // Tradeoff: wake recognizer runs during tasks (battery, false-wake
 // on ambient "machi..." queues a command) — needs K13 verification.
 private fun restartDelayed(){if(destroyed)return;mainHandler.removeCallbacks(restartRunnable);mainHandler.postDelayed(restartRunnable,1500)}
 private fun startForegroundNotif():Boolean{try{
  val nm=getSystemService(NotificationManager::class.java)
  nm.createNotificationChannel(NotificationChannel("machi","MACHI AI",NotificationManager.IMPORTANCE_LOW))
  val stop=PendingIntent.getService(this,1,Intent(this,MachiService::class.java).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
  val open=PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
  val n=Notification.Builder(this,"machi").setContentTitle("MACHI AI listening").setContentText("Say Hey Machi").setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(open).addAction(android.R.drawable.ic_media_pause,"Stop Assistant",stop).setOngoing(true).build()
  if(Build.VERSION.SDK_INT>=29) startForeground(42,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(42,n)
  return true}catch(e:Exception){LogBus.log("startForeground failed: ${e.message}");return false}}
 override fun onStartCommand(i:Intent?,f:Int,id:Int):Int{if(i?.action=="STOP"){stopSelf();return START_NOT_STICKY}
  // Start tapped again while service already running: actually
  // (re)start the listening loop instead of doing nothing.
  if(!destroyed&&::wake.isInitialized){LogBus.log("MACHI start: listening loop (re)start");MachiStatus.transition(MachiState.STANDBY);wake.start()}
  return START_STICKY}
 /**
  * User-touch takeover entry point for the accessibility lane:
  * AgentAccessibilityService should feed CLICKED/SCROLLED events
  * through Supervisor.TakeoverDetector (recording every agent
  * action first) and call this on a positive. Not yet wired —
  * event feed lives in that file, another lane. Stops the task
  * exactly like voice stop; the user has the phone now.
  */
 fun onUserTakeover(){
  if(destroyed||!::engine.isInitialized)return
  LogBus.log("User takeover detected — stopping task")
  try{engine.stop()}catch(_:Exception){}}
 override fun onDestroy(){
  destroyed=true;mainHandler.removeCallbacks(restartRunnable)
  // Stop the task itself, not just wake/voice: notification
  // "Stop Assistant" destroyed the service while the engine worker
  // kept tapping/scrolling with only its voice gone.
  if(::engine.isInitialized)try{engine.stop()}catch(_:Exception){}
  // lateinit-safe: onCreate may have failed before wake/voice init,
  // and a crash here would mask the original failure. Only clear
  // global state if we are still the live instance (a restarted
  // service must not be nulled/OFFLINE'd by the old one's destroy).
  if(::wake.isInitialized)try{wake.stop()}catch(_:Exception){}
  if(::voice.isInitialized)try{voice.shutdown()}catch(_:Exception){}
  if(instance===this){MachiStatus.state=MachiState.OFFLINE;instance=null}
  super.onDestroy()}
 companion object{@Volatile var instance:MachiService?=null}
}
