package com.santhosh.phoneagent
fun check(name:String,cond:Boolean){println((if(cond)"PASS " else "FAIL ")+name);if(!cond)throw AssertionError(name)}
fun main(){
 check("whatsapp",CommandParser.parse("WhatsApp la Arun ku naalaiku meeting irukku nu message pannu") is AgentCommand.WhatsAppMessage)
 check("laptop",CommandParser.parse("laptop la Chrome open pannu") is AgentCommand.LaptopCommand)
 check("briefing",CommandParser.parse("good morning briefing sollu")==AgentCommand.Briefing)
 check("reminder",(CommandParser.parse("remind me in 10 minutes to study Python") as AgentCommand.Reminder).minutesFromNow==10L)
 check("weather",CommandParser.parse("weather epdi irukku")==AgentCommand.Weather)
 check("memory",CommandParser.parse("remember that I prefer Tamil") is AgentCommand.MemorySave)
 check("multi",CommandParser.parse("YouTube open pannu apram scroll pannu") is AgentCommand.Multi)
 check("search",CommandParser.parse("google la python developer jobs search pannu") is AgentCommand.WebSearch)
 check("sensitive",Security.isSensitive("my otp is 123456"))
 check("risk",Security.risk(AgentCommand.WhatsAppMessage("Arun","hi"))==Risk.MEDIUM)
 check("stop",CommandParser.parse("vendam machi")==AgentCommand.Stop || CommandParser.parse("stop")==AgentCommand.Stop)
 println("ALL_PARSER_TESTS_OK")
}
