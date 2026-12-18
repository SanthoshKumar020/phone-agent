package com.santhosh.phoneagent
import android.content.Context
import org.json.JSONObject
import java.io.*
import java.net.*
/**
 * Phase 6-7 phone<->computer, LAN only.
 * Pairing: Windows agent shows IP + 6-digit code. Phone exchanges code for
 * a revocable token (stored locally, never committed). No unauth control.
 * Phone server (computer->phone) only runs when user enables it in app,
 * token required on every request.
 */
object DeviceLink{
 private fun sp(c:Context)=c.getSharedPreferences("machi_link",Context.MODE_PRIVATE)
 fun laptopIp(c:Context)=sp(c).getString("ip","")?:""
 fun setLaptop(c:Context,ip:String,token:String){sp(c).edit().putString("ip",ip.trim()).putString("token",token).apply()}
 fun token(c:Context)=sp(c).getString("token","")?:""
 fun paired(c:Context)=laptopIp(c).isNotBlank()&&token(c).isNotBlank()
 fun unpair(c:Context)=sp(c).edit().clear().apply()
 private fun post(url:String,body:JSONObject,token:String=""):JSONObject{
   val conn=URL(url).openConnection() as HttpURLConnection
   conn.requestMethod="POST";conn.connectTimeout=6000;conn.readTimeout=20000
   conn.setRequestProperty("Content-Type","application/json")
   if(token.isNotBlank())conn.setRequestProperty("Authorization","Bearer $token")
   conn.doOutput=true;conn.outputStream.use{it.write(body.toString().toByteArray())}
   val code=conn.responseCode
   val text=(if(code in 200..299)conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
   if(code !in 200..299)throw Exception("HTTP $code ${text.take(120)}")
   return JSONObject(text.ifBlank{"{}"})}
 /** Exchange pairing code for token. Returns spoken result. */
 fun pair(c:Context,ip:String,code:String):String=try{
   val r=post("http://${ip.trim()}:8765/pair",JSONObject().put("code",code.trim()).put("device","phone"))
   val t=r.optString("token");if(t.isBlank())"Pairing fail machi, code check pannu"
   else{setLaptop(c,ip,t);"Laptop pair aachu machi"}
 }catch(e:Exception){"Laptop connect aagala machi. Same WiFi la irukka, agent run aagudha nu paaru. ${e.message}"}
 fun sendToLaptop(c:Context,command:String,confirmed:Boolean=false):String{
   if(!paired(c))return "Laptop pair pannala machi. App la laptop IP yum pairing code yum podu"
   return try{val r=post("http://${laptopIp(c)}:8765/command",
     JSONObject().put("command",command).put("confirmed",confirmed),token(c))
     r.optString("result",r.optString("message","Laptop la panniten machi"))
   }catch(e:Exception){"Laptop reach aagala machi, online la irukka nu paaru"}}
 fun laptopStatus(c:Context):String=if(paired(c))"Laptop paired: ${laptopIp(c)}" else "Laptop pair pannala"
 // ---- phone server for computer->phone ----
 @Volatile private var server:ServerSocket?=null
 fun phoneToken(c:Context):String{var t=sp(c).getString("phone_token","")?:""
   if(t.isBlank()){t=java.util.UUID.randomUUID().toString().replace("-","").take(24)
     sp(c).edit().putString("phone_token",t).apply()};return t}
 fun startPhoneServer(c:Context,engine:AgentEngine):String{
   if(server!=null)return "Phone server already running, port 8766"
   val tok=phoneToken(c)
   Thread{try{val ss=ServerSocket(8766);server=ss
     while(!ss.isClosed){val s=ss.accept();Thread{handle(c,s,tok,engine)}.start()}
   }catch(e:Exception){LogBus.log("Phone server: ${e.message}")}}.start()
   return "Phone server start aachu port 8766. Token app la irukku, laptop la podu"}
 fun stopPhoneServer(){try{server?.close()}catch(_:Exception){};server=null}
 private fun handle(c:Context,s:Socket,tok:String,engine:AgentEngine){
   try{s.soTimeout=10000;val br=BufferedReader(InputStreamReader(s.getInputStream()))
     val line=br.readLine()?:"";var len=0;var auth=""
     while(true){val h=br.readLine()?:break;if(h.isBlank())break
       if(h.lowercase().startsWith("content-length:"))len=h.substringAfter(":").trim().toIntOrNull()?:0
       if(h.lowercase().startsWith("authorization:"))auth=h.substringAfter(":").trim()}
     val buf=CharArray(len);if(len>0)br.read(buf)
     val ok=auth=="Bearer $tok"
     var resp="{\"ok\":false,\"error\":\"unauthorized\"}";var code="401 Unauthorized"
     if(ok){val j=JSONObject(String(buf).ifBlank{"{}"})
       when{line.contains("/status")->resp="{\"ok\":true,\"device\":\"phone\",\"state\":\"${MachiStatus.state}\"}"
         line.contains("/command")-> {val cmd=j.optString("command")
            if(Security.isSensitive(cmd))resp="{\"ok\":false,\"error\":\"sensitive refused\"}"
            else{engine.handleUtterance(cmd);resp="{\"ok\":true,\"result\":\"phone la execute pandren\"}"}}
         else->resp="{\"ok\":true}"}
       code="200 OK"}
     val out=s.getOutputStream();out.write(("HTTP/1.1 $code\r\nContent-Type: application/json\r\nContent-Length: ${resp.length}\r\n\r\n$resp").toByteArray());out.flush()
   }catch(_:Exception){}finally{try{s.close()}catch(_:Exception){}}}}
/** QR pairing payload: machi://pair?ip=192.168.1.10&code=123456&exp=unix (scan or paste). */
fun DeviceLink.parseQrPayload(payload:String):Triple<String,String,Long>?{
 val s=payload.trim(); if(!s.startsWith("machi://pair"))return null
 val q=s.substringAfter("?",""); val m=q.split("&").mapNotNull{val kv=it.split("=",limit=2)
   if(kv.size==2)kv[0] to java.net.URLDecoder.decode(kv[1],"UTF-8") else null}.toMap()
 val ip=m["ip"]?:""; val code=m["code"]?:""; val exp=m["exp"]?.toLongOrNull()?:0L
 if(ip.isBlank()||code.isBlank())return null; return Triple(ip,code,exp)}
fun DeviceLink.pairFromQr(c:Context,payload:String):String{
 val p=parseQrPayload(payload)?:return "QR payload puriyala machi, laptop screen la irukkura machi://pair code paste pannu"
 if(p.third>0&&System.currentTimeMillis()/1000>p.third)return "Pairing code expire aachu machi, laptop la pudhu code edu"
 PrivacyLog.record(c,"laptop pairing","LAN ${p.first}")
 return pair(c,p.first,p.second)}
