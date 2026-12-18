package com.santhosh.phoneagent
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
/** Phase 8: user-controlled memory. Never stores OTP/password/PIN/card. */
object MemoryManager {
 private fun sp(c:Context)=c.getSharedPreferences("machi_memory",Context.MODE_PRIVATE)
 private fun arr(c:Context,k:String):JSONArray=try{JSONArray(sp(c).getString(k,"[]"))}catch(_:Exception){JSONArray()}
 private fun save(c:Context,k:String,a:JSONArray)=sp(c).edit().putString(k,a.toString()).apply()
 fun remember(c:Context,text:String):Boolean{
   if(Security.isSensitive(text))return false
   val a=arr(c,"facts");a.put(JSONObject().put("text",text).put("at",System.currentTimeMillis()));save(c,"facts",a);return true}
 fun facts(c:Context):List<String>{val a=arr(c,"facts");return(0 until a.length()).map{a.optJSONObject(it)?.optString("text")?:""}.filter{it.isNotBlank()}}
 fun forget(c:Context,query:String):Int{val a=arr(c,"facts");val keep=JSONArray();var removed=0
   for(i in 0 until a.length()){val o=a.optJSONObject(i);val t=o?.optString("text")?:""
     if(query.isBlank()||t.contains(query,true))removed++ else keep.put(o)}
   save(c,"facts",keep);return removed}
 fun history(c:Context,utterance:String,result:String){if(Security.isSensitive(utterance))return
   val a=arr(c,"history");a.put(JSONObject().put("u",utterance).put("r",result).put("at",System.currentTimeMillis()))
   while(a.length()>100)a.remove(0);save(c,"history",a)}
 fun lastHistory(c:Context):String{val a=arr(c,"history");if(a.length()==0)return ""
   val o=a.optJSONObject(a.length()-1);return o?.optString("u")?:""}
 fun setPref(c:Context,k:String,v:String)=sp(c).edit().putString("pref_$k",v).apply()
 fun pref(c:Context,k:String,d:String="")=sp(c).getString("pref_$k",d)?:""
 // Reminders
 data class Reminder(val id:Long,val text:String,val at:Long)
 fun addReminder(c:Context,text:String,at:Long):Reminder{val r=Reminder(System.currentTimeMillis(),text,at)
   val a=arr(c,"reminders");a.put(JSONObject().put("id",r.id).put("text",text).put("at",at));save(c,"reminders",a);return r}
 fun reminders(c:Context):List<Reminder>{val a=arr(c,"reminders");return(0 until a.length()).mapNotNull{val o=a.optJSONObject(it)?:return@mapNotNull null
   Reminder(o.optLong("id"),o.optString("text"),o.optLong("at"))}.sortedBy{it.at}}
 fun removeReminder(c:Context,id:Long){val a=arr(c,"reminders");val keep=JSONArray()
   for(i in 0 until a.length()){val o=a.optJSONObject(i);if(o?.optLong("id")!=id)keep.put(o)};save(c,"reminders",keep)}
 fun clearAll(c:Context)=sp(c).edit().clear().apply()
}
// Routines / teach-mode macros + contact aliases (appended: same object via extension fns)
fun MemoryManager.saveRoutine(c:Context,name:String,steps:String):Boolean{
 if(Security.isSensitive(steps))return false
 val sp=c.getSharedPreferences("machi_memory",Context.MODE_PRIVATE)
 sp.edit().putString("routine_"+name.lowercase().trim(),steps).apply();return true}
fun MemoryManager.routine(c:Context,name:String):String=
 c.getSharedPreferences("machi_memory",Context.MODE_PRIVATE).getString("routine_"+name.lowercase().trim(),"")?:""
fun MemoryManager.routines(c:Context):Map<String,String>{
 val all=c.getSharedPreferences("machi_memory",Context.MODE_PRIVATE).all
 return all.filterKeys{it.startsWith("routine_")}.mapKeys{it.key.removePrefix("routine_")}.mapValues{it.value.toString()}}
fun MemoryManager.deleteRoutine(c:Context,name:String)=
 c.getSharedPreferences("machi_memory",Context.MODE_PRIVATE).edit().remove("routine_"+name.lowercase().trim()).apply()
fun MemoryManager.setAlias(c:Context,alias:String,contact:String)=
 c.getSharedPreferences("machi_memory",Context.MODE_PRIVATE).edit().putString("alias_"+alias.lowercase().trim(),contact).apply()
fun MemoryManager.alias(c:Context,alias:String):String=
 c.getSharedPreferences("machi_memory",Context.MODE_PRIVATE).getString("alias_"+alias.lowercase().trim(),"")?:""
