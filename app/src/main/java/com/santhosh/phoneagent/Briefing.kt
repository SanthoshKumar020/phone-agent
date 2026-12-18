package com.santhosh.phoneagent
import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
/** Phase 9 proactive: real data only, no invented weather/news. No API keys. */
object Briefing{
 private fun get(url:String):String{val c=URL(url).openConnection() as HttpURLConnection
   c.connectTimeout=8000;c.readTimeout=10000;c.setRequestProperty("User-Agent","MACHI-AI/3.0")
   return c.inputStream.bufferedReader().readText()}
 fun weather(city:String="Chennai"):String=try{
   // Open-Meteo geocoding + forecast, free, no key
   val g=JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?name="+
     java.net.URLEncoder.encode(city,"UTF-8")+"&count=1"))
   val r=g.optJSONArray("results")?.optJSONObject(0)?:return "Weather data kidaikala machi"
   val lat=r.optDouble("latitude");val lon=r.optDouble("longitude")
   val f=JSONObject(get("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code&daily=precipitation_probability_max&forecast_days=1&timezone=auto"))
   val cur=f.optJSONObject("current");val temp=cur?.optDouble("temperature_2m")
   val rain=f.optJSONObject("daily")?.optJSONArray("precipitation_probability_max")?.optInt(0)
   "$city weather: $temp degree, mazhai chance $rain percent."
 }catch(e:Exception){"Weather check panna mudiyala machi, internet paaru"}
 fun news():String=try{
   val xml=get("https://news.google.com/rss?hl=en-IN&gl=IN&ceid=IN:en")
   val titles=Regex("<item>.*?<title>(.*?)</title>",RegexOption.DOT_MATCHES_ALL)
     .findAll(xml).map{it.groupValues[1].replace(Regex("<.*?>"),"").trim()}
     .filter{it.isNotBlank()}.take(3).toList()
   if(titles.isEmpty())"News kidaikala machi" else "Iniki mukkiyamana news: "+titles.joinToString(". ")
 }catch(e:Exception){"News check panna mudiyala machi, internet paaru"}
 fun briefing(c:Context):String{val sb=StringBuilder()
   sb.append("Good morning machi. ").append(PhoneActions.status(c)).append(" ")
   val rems=MemoryManager.reminders(c).filter{it.at>System.currentTimeMillis()}
   if(rems.isEmpty())sb.append("Iniki reminder onnum illa. ")
   else sb.append("Reminders: ").append(rems.take(3).joinToString(", "){it.text}).append(". ")
   sb.append(weather(MemoryManager.pref(c,"city","Chennai"))).append(" ")
   val notifs=NotificationStore.recent(3)
   if(notifs.isNotEmpty())sb.append("Notifications: ").append(notifs.joinToString(", ")).append(".")
   return sb.toString()}
}
object NotificationStore{
 private val items=mutableListOf<String>()
 @Synchronized fun add(s:String){items.add(0,s);while(items.size>20)items.removeAt(items.size-1)}
 @Synchronized fun recent(n:Int)=items.take(n)
}
class MachiNotificationListener:android.service.notification.NotificationListenerService(){
 override fun onNotificationPosted(sbn:android.service.notification.StatusBarNotification?){
   val ex=sbn?.notification?.extras?:return
   val title=ex.getString("android.title")?:"";val text=ex.getCharSequence("android.text")?.toString()?:""
   if(title.isNotBlank()&&!Security.isSensitive(title+text))
     NotificationStore.add("$title: ${text.take(80)}")}}
