package com.santhosh.phoneagent
/** Phase 4 AI brain: hybrid local intent + optional LLM, tool registry, clarification. */
object Brain{
 val tools=listOf("open_app","whatsapp","youtube","zomato","chatgpt","call","reminder","timer","web_search",
  "open_website","briefing","weather","news","phone_status","notifications","memory",
  "instagram","youtube_subscribe","app_flow","laptop","media","flashlight","settings","share","tap","type","scroll","back","home","read_screen")
 fun describe(cmd:AgentCommand):String=cmd.javaClass.simpleName
 /** Returns clarification question if entities missing, else null. */
 fun clarification(cmd:AgentCommand):String?=when(cmd){
   // Send/order/pay/delete/call taps need his confirmation; the
   // engine has no confirm step for TapText, so never execute one
   // from voice alone (final transcript is not confirmation).
   is AgentCommand.TapText->if(Security.isDangerousTapLabel(cmd.text))
     "Machi, '${cmd.text}' tap panna confirm venum. Screen paathu neeye tap pannidu, illa enna anupanum nu full-a sollu, naan confirm ketu seiven" else null
   is AgentCommand.WhatsAppMessage->if(cmd.contact.isBlank())"Yaaru ku message anupanum machi?" else null
   is AgentCommand.CallContact->if(cmd.name.isBlank())"Yaaru ku call pannanum machi?" else null
   is AgentCommand.Reminder->if(cmd.text.isBlank())"Enna remind pannanum machi?" else null
   is AgentCommand.LaptopCommand->if(cmd.command.isBlank())"Laptop la enna pannanum machi?" else null
   is AgentCommand.YouTubePlay->if(cmd.query.isBlank())"YouTube la enna play pannanum machi?" else null
   is AgentCommand.AppTask->if(cmd.entity.isNullOrBlank()&&cmd.action!=CanonicalAction.OPEN)
     CanonicalIntent.clarifyFor("",cmd.app,cmd.entity,cmd.action,listOf("entity")) else null
   is AgentCommand.Clarify->null
   is AgentCommand.AppFlow->null
   else->null}
}
