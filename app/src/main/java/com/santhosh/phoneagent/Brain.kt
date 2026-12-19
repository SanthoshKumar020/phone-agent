package com.santhosh.phoneagent
/** Phase 4 AI brain: hybrid local intent + optional LLM, tool registry, clarification. */
object Brain{
 val tools=listOf("open_app","whatsapp","youtube","zomato","chatgpt","call","reminder","timer","web_search",
  "open_website","briefing","weather","news","phone_status","notifications","memory",
  "instagram","youtube_subscribe","app_flow","laptop","media","flashlight","settings","share","tap","type","scroll","back","home","read_screen")
 fun describe(cmd:AgentCommand):String=cmd.javaClass.simpleName
 /** Returns clarification question if entities missing, else null.
  * Also the dangerous-tap safety net: a send/delete/pay/order/call
  * tap must never execute on the final transcript alone. The proper
  * path is GovernanceGate.confirmQuestion asked by the engine
  * before execute (confirm-then-tap); until that hook lands this
  * block is what stops the tap, so it must see through wrappers —
  * round 2 only inspected the outer command, and a dangerous tap
  * inside Multi / AppFlow / RepeatLast executed unconfirmed.
  * After a confirmed yes the engine bypasses this check (see
  * GovernanceGate ASK contract), so this is not a dead end once
  * the hook is in. */
 // skipDangerousTapBlock: engine passes true only when the
 // GovernanceGate hook is about to ask confirmQuestion naming
 // every dangerous tap in this command — entity clarifications
 // still apply, the tap block would only dead-end a confirmable
 // command. RepeatLast never skips: the gate did not name it.
 fun clarification(cmd:AgentCommand,skipDangerousTapBlock:Boolean=false):String?=when(cmd){
   is AgentCommand.TapText->if(!skipDangerousTapBlock&&Security.isDangerousTapLabel(cmd.text))
     "Machi, '${cmd.text}' tap panna confirm venum. Screen paathu neeye tap pannidu, illa enna anupanum nu full-a sollu, naan confirm ketu seiven" else null
   is AgentCommand.AppFlow->if(!skipDangerousTapBlock&&cmd.tapTarget!=null&&
     Security.isDangerousTapLabel(cmd.tapTarget))
     "Machi, '${cmd.appName}' la '${cmd.tapTarget}' tap panna confirm venum. Screen paathu neeye tap pannidu, illa enna seiyanum nu full-a sollu, naan confirm ketu seiven" else null
   // Any part needing clarification/dangerous-tap block stops the
   // whole multi before its first step runs.
   is AgentCommand.Multi->cmd.parts.firstNotNullOfOrNull{clarification(it,skipDangerousTapBlock)}
   // Repeat re-executes the remembered utterance without re-running
   // the gate in the engine, so re-check it here: repeating a
   // blocked dangerous tap (or a NEVER command) stays blocked.
   is AgentCommand.RepeatLast->{
     val last=TaskContext.lastUtterance
     if(last.isBlank())null else{
       val parsed=CommandParser.parse(last)
       when{
         parsed is AgentCommand.RepeatLast||parsed is AgentCommand.Unknown->null
         GovernanceGate.evaluate(parsed)==GateVerdict.DENY->
           GovernanceGate.denyText(parsed)
         else->clarification(parsed)}}}
   is AgentCommand.WhatsAppMessage->if(cmd.contact.isBlank())"Yaaru ku message anupanum machi?" else null
   is AgentCommand.CallContact->if(cmd.name.isBlank())"Yaaru ku call pannanum machi?" else null
   is AgentCommand.Reminder->if(cmd.text.isBlank())"Enna remind pannanum machi?" else null
   is AgentCommand.LaptopCommand->if(cmd.command.isBlank())"Laptop la enna pannanum machi?" else null
   is AgentCommand.YouTubePlay->if(cmd.query.isBlank())"YouTube la enna play pannanum machi?" else null
   is AgentCommand.AppTask->if(cmd.entity.isNullOrBlank()&&cmd.action!=CanonicalAction.OPEN)
     CanonicalIntent.clarifyFor("",cmd.app,cmd.entity,cmd.action,listOf("entity")) else null
   is AgentCommand.Clarify->null
   else->null}
}
