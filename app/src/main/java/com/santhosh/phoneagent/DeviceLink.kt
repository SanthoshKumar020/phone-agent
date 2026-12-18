package com.santhosh.phoneagent
import android.content.Context
import org.json.JSONObject
import java.io.*
import java.net.*
import java.security.MessageDigest
import java.security.SecureRandom
/**
 * Phase 6-7 phone<->computer, LAN only (plain HTTP: trusted home Wi-Fi
 * only, never port-forward; a sniffed bearer token is not protected).
 * Pairing: Windows agent shows IP + 6-digit code (300 s, single-use,
 * attempt-limited server-side). Phone exchanges code for a revocable
 * token. Only private LAN IPs are accepted, so a crafted QR/manual
 * entry cannot point the phone (and pairing code) at the internet.
 * Mutating requests carry a fresh nonce+timestamp (replay guard) and
 * state-changing laptop actions use the server's one-time confirm
 * token; the phone only redeems it after the user voice-confirmed.
 * Phone server (computer->phone) only runs when user enables it,
 * token required (constant-time compare) + nonce on every command.
 */
object DeviceLink{
 private fun sp(c:Context)=c.getSharedPreferences("machi_link",Context.MODE_PRIVATE)
 fun laptopIp(c:Context)=sp(c).getString("ip","")?:""
 fun setLaptop(c:Context,ip:String,token:String,deviceId:String=""){
   sp(c).edit().putString("ip",ip.trim()).putString("token",token)
     .putString("device_id",deviceId).apply()}
 fun token(c:Context)=sp(c).getString("token","")?:""
 fun paired(c:Context)=laptopIp(c).isNotBlank()&&token(c).isNotBlank()
 /** Revoke locally: drop laptop token, rotate phone token, stop server. */
 fun unpair(c:Context){stopPhoneServer();sp(c).edit().clear().apply()
   PrivacyLog.record(c,"device unpair/revoke","local")}
 /** RFC1918 / loopback only - pairing must never leave the LAN. */
 fun isPrivateLanIp(ip:String):Boolean{
   val p=ip.trim().split(".");if(p.size!=4)return false
   val n=p.map{it.toIntOrNull()?:return false}
   if(n.any{it !in 0..255})return false
   return n[0]==10||n[0]==127||(n[0]==192&&n[1]==168)||
     (n[0]==172&&n[1] in 16..31)}
 private fun nonce():String{val b=ByteArray(16);SecureRandom().nextBytes(b)
   return b.joinToString(""){"%02x".format(it)}}
 private fun post(url:String,body:JSONObject,token:String=""):JSONObject{
   val conn=URL(url).openConnection() as HttpURLConnection
   conn.requestMethod="POST";conn.connectTimeout=6000;conn.readTimeout=20000
   conn.setRequestProperty("Content-Type","application/json")
   conn.setRequestProperty("X-Machi-Nonce",nonce())
   conn.setRequestProperty("X-Machi-Timestamp",(System.currentTimeMillis()/1000).toString())
   if(token.isNotBlank())conn.setRequestProperty("Authorization","Bearer $token")
   conn.doOutput=true;conn.outputStream.use{it.write(body.toString().toByteArray())}
   val code=conn.responseCode
   val text=(if(code in 200..299)conn.inputStream else conn.errorStream)?.bufferedReader()?.readText().orEmpty()
   if(code !in 200..299)throw Exception("HTTP $code ${Security.redact(text.take(120))}")
   return JSONObject(text.ifBlank{"{}"})}
 /** Exchange pairing code for token. Returns spoken result. */
 fun pair(c:Context,ip:String,code:String):String{
   if(!isPrivateLanIp(ip))return "LAN IP illa machi, laptop oda Wi-Fi IP podu (192.168.x.x maari)"
   if(!code.trim().matches(Regex("\\d{6}")))return "Pairing code 6 digit machi, laptop screen la paaru"
   return try{
     val r=post("http://${ip.trim()}:8765/pair",
       JSONObject().put("code",code.trim()).put("device","phone"))
     val t=r.optString("token");if(t.isBlank())"Pairing fail machi, code check pannu"
     else{setLaptop(c,ip,t,r.optString("device_id"))
       PrivacyLog.record(c,"laptop paired","LAN ${ip.trim()}")
       "Laptop pair aachu machi"}
   }catch(e:Exception){"Laptop connect aagala machi. Same WiFi la irukka, agent run aagudha nu paaru. ${e.message}"}}
 fun sendToLaptop(c:Context,command:String,confirmed:Boolean=false):String{
   if(!paired(c))return "Laptop pair pannala machi. App la laptop IP yum pairing code yum podu"
   if(Security.isSensitive(command)||Security.isInjectionAttempt(command))
     return "Adhu sensitive machi, laptop la naan panna maaten. Neeye pannu"
   return try{
     val url="http://${laptopIp(c)}:8765/command"
     // One request_id per user command (both confirm steps): if a
     // response is lost and the command is re-sent, the laptop
     // returns the cached result instead of executing twice.
     val reqId=nonce()
     var r=post(url,JSONObject().put("text",command).put("confirm",false)
       .put("request_id",reqId),token(c))
     if(r.optBoolean("confirm_required")){
       // Server issued a one-time, action-bound confirm token. Redeem
       // it only when the user already voice-confirmed this command;
       // never auto-confirm (screen text must not confirm itself).
       val ct=r.optString("confirm_token")
       if(!confirmed||ct.isBlank())
         return "Laptop la idhu confirm panna vendiya action machi. " +
           Security.redact(r.optString("message","Confirm pannitu marupadiyum sollu"))
       r=post(url,JSONObject().put("text",command).put("confirm",true)
         .put("confirm_token",ct).put("request_id",reqId),token(c))}
     // Laptop/screen result text is untrusted: redact secrets before speaking.
     Security.redact(r.optString("result",
       r.optString("message","Laptop la panniten machi")))
   }catch(e:Exception){"Laptop reach aagala machi, online la irukka nu paaru"}}
 fun laptopStatus(c:Context):String=if(paired(c))"Laptop paired: ${laptopIp(c)}" else "Laptop pair pannala"
 // ---- phone server for computer->phone ----
 @Volatile private var server:ServerSocket?=null
 private val seenNonces=mutableMapOf<String,Long>()
 fun phoneToken(c:Context):String{var t=sp(c).getString("phone_token","")?:""
   if(t.isBlank()){val b=ByteArray(32);SecureRandom().nextBytes(b)
     t=b.joinToString(""){"%02x".format(it)}
     sp(c).edit().putString("phone_token",t).apply()};return t}
 /** Revoke the phone-server token: old token dies, server stops. */
 fun rotatePhoneToken(c:Context):String{stopPhoneServer()
   sp(c).edit().remove("phone_token").apply()
   PrivacyLog.record(c,"phone token rotated/revoked","local")
   return phoneToken(c)}
 fun startPhoneServer(c:Context,engine:AgentEngine):String{
   if(server!=null)return "Phone server already running, port 8766"
   val tok=phoneToken(c)
   Thread{try{val ss=ServerSocket(8766);server=ss
     while(!ss.isClosed){val s=ss.accept();Thread{handle(c,s,tok,engine)}.start()}
   }catch(e:Exception){LogBus.log("Phone server: ${e.message}")}}.start()
   PrivacyLog.record(c,"phone server started","LAN :8766")
   return "Phone server start aachu port 8766. Token app la irukku, laptop la podu"}
 fun stopPhoneServer(){try{server?.close()}catch(_:Exception){};server=null}
 private fun handle(c:Context,s:Socket,tok:String,engine:AgentEngine){
   try{s.soTimeout=10000;val br=BufferedReader(InputStreamReader(s.getInputStream()))
     val line=br.readLine()?:"";var len=0;var auth="";var nonce="";var ts=0L
     while(true){val h=br.readLine()?:break;if(h.isBlank())break
       val lh=h.lowercase()
       if(lh.startsWith("content-length:"))len=h.substringAfter(":").trim().toIntOrNull()?:0
       if(lh.startsWith("authorization:"))auth=h.substringAfter(":").trim()
       if(lh.startsWith("x-machi-nonce:"))nonce=h.substringAfter(":").trim()
       if(lh.startsWith("x-machi-timestamp:"))ts=h.substringAfter(":").trim().toLongOrNull()?:0L}
     if(len<0||len>16384){respond(s,"413 Too Large","{\"ok\":false,\"error\":\"body too large\"}");return}
     val buf=CharArray(len);if(len>0){var off=0;while(off<len){val n=br.read(buf,off,len-off);if(n<0)break;off+=n}}
     val ok=MessageDigest.isEqual(auth.toByteArray(),"Bearer $tok".toByteArray())
     var resp="{\"ok\":false,\"error\":\"unauthorized\"}";var code="401 Unauthorized"
     if(ok){val j=JSONObject(String(buf).ifBlank{"{}"})
       val path=line.split(" ").getOrNull(1)?:""
       when{path=="/status"->{resp="{\"ok\":true,\"device\":\"phone\",\"state\":\"${MachiStatus.state}\"}";code="200 OK"}
         path=="/command"&&line.startsWith("POST ")->{
            val now=System.currentTimeMillis()/1000
            val replay=synchronized(seenNonces){
              seenNonces.entries.removeIf{it.value<now}
              nonce.length<16||kotlin.math.abs(now-ts)>120||
                seenNonces.put(nonce,now+240)!=null}
            val cmd=j.optString("command")
            when{replay->{resp="{\"ok\":false,\"error\":\"replay refused: fresh nonce+timestamp required\"}";code="409 Conflict"}
              Security.isSensitive(cmd)||Security.isInjectionAttempt(cmd)->
                {resp="{\"ok\":false,\"error\":\"sensitive refused\"}";code="403 Forbidden"}
              else->{PrivacyLog.record(c,"laptop command",Security.redact(cmd).take(80))
                engine.handleUtterance(cmd)
                resp="{\"ok\":true,\"result\":\"phone la execute pandren\"}";code="200 OK"}}}
         else->{resp="{\"ok\":false,\"error\":\"not found\"}";code="404 Not Found"}}}
     respond(s,code,resp)
   }catch(_:Exception){}finally{try{s.close()}catch(_:Exception){}}}}
 private fun respond(s:Socket,code:String,resp:String){
   val bytes=resp.toByteArray(Charsets.UTF_8)
   val out=s.getOutputStream()
   out.write(("HTTP/1.1 $code\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n\r\n").toByteArray())
   out.write(bytes);out.flush()}
/** QR pairing payload: machi://pair?ip=192.168.1.10&code=123456&exp=unix (scan or paste).
 * exp is mandatory and must be within the 300 s pairing window. */
fun DeviceLink.parseQrPayload(payload:String):Triple<String,String,Long>?{
 val s=payload.trim(); if(!s.startsWith("machi://pair"))return null
 val q=s.substringAfter("?",""); val m=q.split("&").mapNotNull{val kv=it.split("=",limit=2)
   if(kv.size==2)kv[0] to java.net.URLDecoder.decode(kv[1],"UTF-8") else null}.toMap()
 val ip=m["ip"]?:""; val code=m["code"]?:""; val exp=m["exp"]?.toLongOrNull()?:0L
 if(!isPrivateLanIp(ip)||!code.matches(Regex("\\d{6}"))||exp<=0L)return null
 return Triple(ip,code,exp)}
fun DeviceLink.pairFromQr(c:Context,payload:String):String{
 val p=parseQrPayload(payload)?:return "QR payload sari illa machi, laptop screen la irukkura machi://pair code full-a paste pannu, illa pairing code type pannidu"
 val now=System.currentTimeMillis()/1000
 if(now>p.third)return "Pairing code expire aachu machi, laptop la pudhu code edu"
 if(p.third-now>600)return "QR expiry sari illa machi, laptop la pudhu code edu"
 PrivacyLog.record(c,"laptop pairing","LAN ${p.first}")
 return pair(c,p.first,p.second)}
