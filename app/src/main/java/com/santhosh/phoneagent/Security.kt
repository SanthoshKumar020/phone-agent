package com.santhosh.phoneagent
/** Phase 10: central risk layer. */
enum class Risk{LOW,MEDIUM,HIGH,NEVER}
object Security{
 private val sensitive=listOf("otp","password","passcode","pin number","cvv","card number","upi pin","bank password","secret key","api key")
 fun isSensitive(text:String):Boolean{val t=text.lowercase()
   if(sensitive.any{t.contains(it)})return true
   // long digit runs look like card/otp/account - never type/store
   if(Regex("\\b\\d{12,19}\\b").containsMatchIn(t.replace(" ","")))return true
   return false}
 fun risk(cmd:AgentCommand):Risk=when(cmd){
   is AgentCommand.WhatsAppMessage,is AgentCommand.CallContact,is AgentCommand.ZomatoOrder,
   is AgentCommand.LaptopCommand,is AgentCommand.ShareText->Risk.MEDIUM
   is AgentCommand.TypeText->if(isSensitive(cmd.text))Risk.NEVER else Risk.MEDIUM
   is AgentCommand.MemoryForget->Risk.MEDIUM
   else->Risk.LOW}
 fun needsConfirm(cmd:AgentCommand)=risk(cmd)==Risk.MEDIUM||risk(cmd)==Risk.HIGH
}
