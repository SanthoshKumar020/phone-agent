package com.santhosh.phoneagent
import android.app.*
import android.content.*
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.*
import android.provider.*
import android.view.KeyEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
/** Phase 5+9: native API phone actions + briefing data. */
object PhoneActions{
 fun hasCallPermission(c:Context):Boolean=
   c.checkSelfPermission(android.Manifest.permission.CALL_PHONE)==
     android.content.pm.PackageManager.PERMISSION_GRANTED
 /**
  * Place the call AFTER engine confirmation. CALL_PHONE granted ->
  * ACTION_CALL (call starts immediately, no dial button for the
  * user). Not granted -> ACTION_DIAL with the number filled; the
  * engine then taps the call button itself via accessibility.
  * Returns the plan actually used.
  */
 fun callNumber(c:Context,number:String):CallLogic.CallPlan{
   val plan=CallLogic.plan(hasCallPermission(c),number)
   if(plan==CallLogic.CallPlan.NO_NUMBER)return plan
   val tel=Uri.parse("tel:"+Uri.encode(CallLogic.normalizeNumber(number)))
   val action=if(plan==CallLogic.CallPlan.DIRECT_CALL)
     Intent.ACTION_CALL else Intent.ACTION_DIAL
   return try{
     c.startActivity(Intent(action,tel).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
     LogBus.log("Call plan $plan")
     plan
   }catch(e:Exception){
     LogBus.log("Call failed $plan: ${e.message}")
     // ACTION_CALL refused (permission revoked mid-flight): dialer
     // fallback, engine auto-taps. Never a dead end.
     if(plan==CallLogic.CallPlan.DIRECT_CALL){
       try{c.startActivity(Intent(Intent.ACTION_DIAL,tel)
         .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
         CallLogic.CallPlan.DIAL_AND_TAP
       }catch(_:Exception){CallLogic.CallPlan.NO_NUMBER}
     }else CallLogic.CallPlan.NO_NUMBER
   }}
 /** Legacy entry: number only, never an empty dialer. */
 fun call(c:Context,name:String):Boolean=
   callNumber(c,name)!=CallLogic.CallPlan.NO_NUMBER
 fun openWebsite(c:Context,url:String):Boolean{
   // http/https only: a spoken/screen-derived "website" must never
   // become an intent://, file:// or app deep link (pay/upi schemes).
   val scheme=Uri.parse(url.trim()).scheme?.lowercase()
   if(scheme!="http"&&scheme!="https"){
     LogBus.log("Refusing non-web URL scheme: $scheme");return false}
   return try{
   c.startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url.trim())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));true}catch(_:Exception){false}}
 fun webSearch(c:Context,q:String):Boolean=openWebsite(c,"https://www.google.com/search?q="+Uri.encode(q))
 fun settings(c:Context,page:String){val a=when(page){"wifi"->Settings.ACTION_WIFI_SETTINGS
   "bluetooth"->Settings.ACTION_BLUETOOTH_SETTINGS;"battery"->Settings.ACTION_BATTERY_SAVER_SETTINGS
   "display"->Settings.ACTION_DISPLAY_SETTINGS;"sound"->Settings.ACTION_SOUND_SETTINGS
   "accessibility"->Settings.ACTION_ACCESSIBILITY_SETTINGS;else->Settings.ACTION_SETTINGS}
   try{c.startActivity(Intent(a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}catch(_:Exception){}}
 fun share(c:Context,text:String){val i=Intent(Intent.ACTION_SEND).setType("text/plain")
   .putExtra(Intent.EXTRA_TEXT,text).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
   try{c.startActivity(Intent.createChooser(i,"Share pannu machi").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}catch(_:Exception){}}
 fun timer(c:Context,minutes:Long){val i=Intent(AlarmClock.ACTION_SET_TIMER)
   // Clamp: negative/huge spoken values must not overflow Int seconds.
   .putExtra(AlarmClock.EXTRA_LENGTH,(minutes.coerceIn(1,24*60)*60).toInt()).putExtra(AlarmClock.EXTRA_MESSAGE,"MACHI timer")
   .putExtra(AlarmClock.EXTRA_SKIP_UI,false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
   try{c.startActivity(i)}catch(_:Exception){}}
 fun media(c:Context,action:String){val am=c.getSystemService(AudioManager::class.java)
   when(action){"volume_up"->am.adjustVolume(AudioManager.ADJUST_RAISE,AudioManager.FLAG_SHOW_UI)
     "volume_down"->am.adjustVolume(AudioManager.ADJUST_LOWER,AudioManager.FLAG_SHOW_UI)
     else->{val code=when(action){"next"->KeyEvent.KEYCODE_MEDIA_NEXT;"previous"->KeyEvent.KEYCODE_MEDIA_PREVIOUS
       "play"->KeyEvent.KEYCODE_MEDIA_PLAY;else->KeyEvent.KEYCODE_MEDIA_PAUSE}
       am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,code))
       am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP,code))}}}
 private var torchOn=false
 fun flashlight(c:Context,on:Boolean):Boolean=try{val cm=c.getSystemService(CameraManager::class.java)
   val id=cm.cameraIdList.firstOrNull()?:return false;cm.setTorchMode(id,on);torchOn=on;true}catch(_:Exception){false}
 fun status(c:Context):String{val bm=c.getSystemService(BatteryManager::class.java)
   val pct=bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?:-1
   val st=StatFs(Environment.getDataDirectory().path);val freeGb=st.availableBytes/1_000_000_000
   val now=SimpleDateFormat("EEEE, d MMM, h:mm a",Locale.ENGLISH).format(Date())
   return "Ippo $now. Battery $pct percent. Storage free $freeGb GB."}
 fun scheduleReminder(c:Context,r:MemoryManager.Reminder){
   val am=c.getSystemService(AlarmManager::class.java)
   val pi=PendingIntent.getBroadcast(c,r.id.toInt(),
     Intent(c,ReminderReceiver::class.java).putExtra("text",r.text).putExtra("id",r.id),
     PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
   try{ // inexact is fine + no exact-alarm permission needed
     am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP,r.at,pi)
   }catch(_:Exception){try{am.set(AlarmManager.RTC_WAKEUP,r.at,pi)}catch(_:Exception){}}}
}
class ReminderReceiver:BroadcastReceiver(){
 override fun onReceive(c:Context,i:Intent){val text=i.getStringExtra("text")?:"Reminder"
   MemoryManager.removeReminder(c,i.getLongExtra("id",0))
   val nm=c.getSystemService(NotificationManager::class.java)
   nm.createNotificationChannel(NotificationChannel("machi_remind","MACHI Reminders",NotificationManager.IMPORTANCE_HIGH))
   val open=PendingIntent.getActivity(c,7,Intent(c,MainActivity::class.java),PendingIntent.FLAG_IMMUTABLE)
   nm.notify((System.currentTimeMillis()%100000).toInt(),
     Notification.Builder(c,"machi_remind").setContentTitle("MACHI Reminder")
     .setContentText(text).setSmallIcon(android.R.drawable.ic_dialog_info)
     .setContentIntent(open).setAutoCancel(true).build())
   LogBus.log("Reminder: $text")}}
