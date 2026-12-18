package com.santhosh.phoneagent
import android.Manifest
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
/** ColorOS survival health dashboard: detect, guide, deep-link. Cannot force OEM settings. */
object HealthCheck{
 data class Item(val label:String,val ok:Boolean,val fix:String)
 fun items(c:Context):List<Item>{
  val mic=c.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED
  val contacts=c.checkSelfPermission(Manifest.permission.READ_CONTACTS)==PackageManager.PERMISSION_GRANTED
  val acc=AgentAccessibilityService.instance!=null
  val pm=c.getSystemService(PowerManager::class.java)
  val battery=pm?.isIgnoringBatteryOptimizations(c.packageName)==true
  val notif=if(Build.VERSION.SDK_INT>=33)
    c.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)==PackageManager.PERMISSION_GRANTED else true
  val overlay=Settings.canDrawOverlays(c)
  val service=MachiService.instance!=null
  return listOf(
   Item("Mic permission",mic,"App la 1. Mic permission kodu"),
   Item("Accessibility control",acc,"Settings > Accessibility > Installed apps > MACHI AI Control ON (restricted settings allow first)"),
   Item("Contacts (disambiguation)",contacts,"Settings > Apps > MACHI AI > Permissions > Contacts allow"),
   Item("Battery Don't optimise",battery,"Settings > Apps > MACHI AI > Battery > Don't optimise + Allow background activity + Allow auto launch ON; Pause if unused OFF; Recents la lock pannu"),
   Item("Notifications",notif,"Notification permission allow pannu, illana service kill aagum"),
   Item("Overlay (optional)",overlay,"Optional dhaan, bubble main UI illa"),
   Item("MACHI service running",service,"Start MACHI button press pannu (screen visible la dhaan mic service start aagum)"))}
 fun summary(c:Context):String{
  val items=items(c);val bad=items.filter{!it.ok}
  return if(bad.isEmpty())"Health ellame ok machi. Hey Machi ready."
  else "Health check machi: ${items.count{it.ok}}/${items.size} ok. Fix panna vendiyadhu: "+
    bad.joinToString("; "){it.label+" — "+it.fix}}
 fun lastExitReason(c:Context):String{
  if(Build.VERSION.SDK_INT<30)return ""
  return try{val am=c.getSystemService(ActivityManager::class.java)
   val r=am?.getHistoricalProcessExitReasons(c.packageName,0,1)?.firstOrNull()
   if(r==null)"" else "Last exit: reason=${r.reason} ${r.description?:""}"}catch(_:Exception){""}}
 fun openBatterySettings(c:Context){
  try{c.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
    Uri.parse("package:"+c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}
  catch(_:Exception){try{c.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}catch(_:Exception){}}}
 fun openAppSettings(c:Context){
  try{c.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    Uri.parse("package:"+c.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))}catch(_:Exception){}}
}
