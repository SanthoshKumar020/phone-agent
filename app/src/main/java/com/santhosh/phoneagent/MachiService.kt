package com.santhosh.phoneagent
import android.app.*
import android.content.*
import android.content.pm.ServiceInfo
import android.os.*
enum class MachiState{OFFLINE,INITIALIZING,STANDBY,WAKE_WORD_DETECTED,LISTENING,THINKING,EXECUTING,WAITING_FOR_CONFIRMATION,SPEAKING,ERROR}
object MachiStatus{ @Volatile var state=MachiState.OFFLINE; @Volatile var lastCommand="" }
class MachiService:Service(){
 private lateinit var voice:VoiceManager; private lateinit var engine:AgentEngine; private lateinit var wake:WakeWordManager
 override fun onBind(i:Intent?)=null
 override fun onCreate(){super.onCreate();instance=this;MachiStatus.state=MachiState.INITIALIZING
  voice=VoiceManager(this)
  engine=AgentEngine(this,voice){q,cb-> // voice confirm fallback
    MachiStatus.state=MachiState.WAITING_FOR_CONFIRMATION
    voice.speakAndThen("$q Aama na aama sollu, vendaam na illa sollu",2200){
      voice.listen({a->cb(a.contains("aama",true)||a.contains("yes",true)||a.contains("ஆமா"))},{cb(false)})}}
  wake=WakeWordManager(this,voice){cmd->
    MachiStatus.state=MachiState.WAKE_WORD_DETECTED
    if(cmd.isNotBlank()){MachiStatus.lastCommand=cmd;MachiStatus.state=MachiState.EXECUTING;engine.handleUtterance(cmd);restartDelayed()}
    else voice.speakAndThen("Sollu machi",1000){MachiStatus.state=MachiState.LISTENING
      voice.listen({MachiStatus.lastCommand=it;engine.handleUtterance(it);restartDelayed()},{voice.speak(it);restartDelayed()})}}
  startForegroundNotif(); wake.start(); MachiStatus.state=MachiState.STANDBY; LogBus.log("MACHI standby: Hey Machi sollu")}
 private fun restartDelayed(){Handler(Looper.getMainLooper()).postDelayed({if(instance!=null){MachiStatus.state=MachiState.STANDBY;wake.start()}},6000)}
 private fun startForegroundNotif(){
  val nm=getSystemService(NotificationManager::class.java)
  nm.createNotificationChannel(NotificationChannel("machi","MACHI AI",NotificationManager.IMPORTANCE_LOW))
  val stop=PendingIntent.getService(this,1,Intent(this,MachiService::class.java).setAction("STOP"),PendingIntent.FLAG_IMMUTABLE)
  val open=PendingIntent.getActivity(this,2,Intent(this,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
  val n=Notification.Builder(this,"machi").setContentTitle("MACHI AI listening").setContentText("Say Hey Machi").setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(open).addAction(android.R.drawable.ic_media_pause,"Stop Assistant",stop).setOngoing(true).build()
  if(Build.VERSION.SDK_INT>=29) startForeground(42,n,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) else startForeground(42,n)}
 override fun onStartCommand(i:Intent?,f:Int,id:Int):Int{if(i?.action=="STOP"){stopSelf();return START_NOT_STICKY};return START_STICKY}
 override fun onDestroy(){wake.stop();voice.shutdown();MachiStatus.state=MachiState.OFFLINE;instance=null;super.onDestroy()}
 companion object{@Volatile var instance:MachiService?=null}
}
