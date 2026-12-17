package dev.beacon.core.render

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B1 fold-pipeline tests: the PartBuilder attach site replaces a generic
 * [ChatPart.ToolCall] with [ChatPart.AgentCall] exactly when the view
 * resolution fires (agentViews.ts port), and keeps it unchanged otherwise.
 */
class PartBuilderAgentViewsTest {
    private val json = Json

    private fun items(vararg jsons: String): List<JsonObject> =
        jsons.map { json.parseToJsonElement(it) as JsonObject }

    private fun callJson(
        callId: String,
        name: String,
        arguments: String,
        providerData: String? = null,
    ): String {
        val pd = if (providerData != null) ",\"provider_data\":$providerData" else ""
        val argsJson = kotlinx.serialization.json.JsonPrimitive(arguments)
        return """{"type":"function_call","call_id":"$callId","name":"$name","arguments":$argsJson,"status":"completed"$pd}"""
    }

    @Test
    fun terminalAgent_callBecomesAgentCallWithItsView() {
        val parts = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    callJson(
                        "c1",
                        "exec",
                        "{}",
                        """{"type":"commandExecution","command":"npm test","exitCode":0,"aggregatedOutput":"passed"}""",
                    ),
                    """{"type":"function_call_output","call_id":"c1","output":[{"type":"output_text","text":"passed"}]}""",
                ),
            ),
        )
        val call = parts.filterIsInstance<ChatPart.AgentCall>().single()
        assertEquals("exec", call.name)
        assertEquals("c1", call.callId)
        assertEquals(AgentView.Command("npm test", "passed", 0), call.view)
        // The generic ToolCall is gone — replaced, not duplicated.
        assertTrue(parts.filterIsInstance<ChatPart.ToolCall>().isEmpty())
    }

    @Test
    fun openTerminal_callBecomesAgentCall() {
        val parts = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    callJson("c2", "read_file", """{"path":"a.txt"}"""),
                    """{"type":"function_call_output","call_id":"c2","output":"{\"content\":\"hello\",\"path\":\"a.txt\"}"}""",
                ),
            ),
        )
        val call = parts.filterIsInstance<ChatPart.AgentCall>().single()
        assertEquals(AgentView.Read(listOf("a.txt"), "hello"), call.view)
    }

    @Test
    fun plainTool_keepsGenericToolCall() {
        // No provider_data and no terminal shape → the generic card stands.
        val parts = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    callJson("c3", "get_weather", """{"city":"SF"}"""),
                    """{"type":"function_call_output","call_id":"c3","output":"Sunny"}""",
                ),
            ),
        )
        val call = parts.filterIsInstance<ChatPart.ToolCall>().single()
        assertEquals("get_weather", call.name)
        assertEquals("Sunny", call.result.toString().trim('"'))
        assertTrue(parts.filterIsInstance<ChatPart.AgentCall>().isEmpty())
    }

    @Test
    fun delegateTask_takesTitleElseTaskElseSubagent() {
        val titled = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    callJson("d1", "delegate_task", """{"title":"Research X","task":"do it"}"""),
                    """{"type":"function_call_output","call_id":"d1","output":"done"}""",
                ),
            ),
        )
        assertEquals("Research X", titled.filterIsInstance<ChatPart.ToolCall>().single().name)

        val taskOnly = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    callJson("d2", "delegate_task", """{"task":"investigate the bug"}"""),
                    """{"type":"function_call_output","call_id":"d2","output":"done"}""",
                ),
            ),
        )
        assertEquals("investigate the bug", taskOnly.filterIsInstance<ChatPart.ToolCall>().single().name)

        val bare = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    callJson("d3", "delegate_task", "{}"),
                    """{"type":"function_call_output","call_id":"d3","output":"done"}""",
                ),
            ),
        )
        assertEquals("Sub-agent", bare.filterIsInstance<ChatPart.ToolCall>().single().name)
    }

    @Test
    fun delegateTaskName_capsAtSixty() {
        val long = "x".repeat(80)
        assertEquals(60, delegateTaskName("""{"title":"$long"}""").length)
        assertEquals("Sub-agent", delegateTaskName(null))
        assertEquals("Sub-agent", delegateTaskName("not json"))
    }

    @Test
    fun orphanOutput_staysGenericNoCrash() {
        // An output with no matching call (stream recovery edge): the generic
        // pending-call path stands — no view resolution fires.
        val parts = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    """{"type":"function_call_output","call_id":"orphan","output":"x"}""",
                ),
            ),
        )
        assertEquals("tool", parts.filterIsInstance<ChatPart.ToolCall>().single().name)
        assertTrue(parts.filterIsInstance<ChatPart.AgentCall>().isEmpty())
    }

    @Test
    fun agentCall_joinsTheDetailRun() {
        // AgentCall groups with ToolCall in detailRuns (ConsecutiveDetailsGroup).
        val parts = PartBuilder.build(
            FoldedMessage(
                outputSeen = true,
                outputItems = items(
                    callJson(
                        "g1",
                        "exec",
                        "{}",
                        """{"type":"commandExecution","command":"ls","exitCode":0,"aggregatedOutput":"f.txt"}""",
                    ),
                    """{"type":"function_call_output","call_id":"g1","output":[{"type":"output_text","text":"f.txt"}]}""",
                    callJson("g2", "get_weather", """{"city":"SF"}"""),
                    """{"type":"function_call_output","call_id":"g2","output":"Sunny"}""",
                ),
            ),
        )
        val runs = detailRuns(parts)
        assertEquals(1, runs.size)
        @Suppress("UNCHECKED_CAST")
        val run = (runs[0] as DetailRun).parts
        assertEquals(2, run.size)
        assertTrue(run[0] is ChatPart.AgentCall)
        assertTrue(run[1] is ChatPart.ToolCall)
    }
}