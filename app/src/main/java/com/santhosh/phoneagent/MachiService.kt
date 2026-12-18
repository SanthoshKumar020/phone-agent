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
    voice.speakAndThen("$q Aama na aama sollu, vendaam na illa sollu",2200){
      // Confirmation listen: earlyCommit=false always (a partial
      // must never answer a send/order/call confirmation early).
      voice.listen({a->cb(a.contains("aama",true)||a.contains("yes",true)||a.contains("ஆமா"))},{cb(false)},null,false)}}
  wake=WakeWordManager(this,voice){cmd->
    if(destroyed)return@WakeWordManager
    MachiStatus.transition(MachiState.WAKE_WORD_DETECTED)
    if(cmd.isNotBlank()){MachiStatus.lastCommand=cmd;MachiStatus.transition(MachiState.EXECUTING);engine.handleUtterance(cmd);restartDelayed()}
    else voice.speakAndThen("Sollu machi",1000){MachiStatus.transition(MachiState.LISTENING)
      voice.listen({MachiStatus.lastCommand=it;engine.handleUtterance(it);restartDelayed()},{voice.speak(it);restartDelayed()})}}
  // Mic-type FGS throws SecurityException on Android 14+ when
  // RECORD_AUDIO is not granted yet (Start tapped before granting).
  // Fail soft: log + stopSelf instead of crashing the process.
  if(!startForegroundNotif()){LogBus.log("MACHI start failed: mic permission/FGS — permission kuduthutu marupadiyum Start pannu");stopSelf();return}
  wake.start(); MachiStatus.transition(MachiState.STANDBY); LogBus.log("MACHI standby: Hey Machi sollu")}
 private fun restartDelayed(){if(destroyed)return;mainHandler.removeCallbacks(restartRunnable);mainHandler.postDelayed(restartRunnable,6000)}
 private fun startForegroundNotif():Boolean{try{
  val nm=getSystemService(NotificationManager::class.java)
  nm.createNotificationChannel(NotificationChannel("machi","MACHI AI",NotificationManager.IMPORTANCE_LOW))
  val stop=PendingIntent.getService(this,1,Intent(this,MachiService::class.java).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
  val open=PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
  val n=Notification.Builder(this,"machi").setContentTitle("MACHI AI listening").setContentText("Say Hey Machi").setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(open).addAction(android.R.drawable.ic_media_pause,"Stop Assistant",stop).setOngoing(true).build()
  if(Build.VERSION.SDK_INT>=29) startForeground(42,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(42,n)
  return true}catch(e:Exception){LogBus.log("startForeground failed: ${e.message}");return false}}
 override fun onStartCommand(i:Intent?,f:Int,id:Int):Int{if(i?.action=="STOP"){stopSelf();return START_NOT_STICKY};return START_STICKY}
 override fun onDestroy(){
  destroyed=true;mainHandler.removeCallbacks(restartRunnable)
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
