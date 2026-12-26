package dev.myair.sessionview

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.File
import java.net.URI
import java.nio.file.Path

/** A process that speaks the control protocol without a model: what the text of a message says, it does. */
object FakeClaude {
    // The test's whole class path is longer than a Windows command line may be.
    private val classPath = listOf(FakeClaude::class, SessionProcess::class, JsonParser::class, Unit::class)
        .map { root(it.java) }.distinct().joinToString(File.pathSeparator)

    /** The directory or jar [type] was loaded from. */
    private fun root(type: Class<*>): String {
        val file = "${type.name.replace('.', '/')}.class"
        val url = checkNotNull(type.classLoader.getResource(file)) { "no $file" }.toString().removeSuffix(file).removePrefix("jar:").removeSuffix("!/")
        return Path.of(URI(url.replace(" ", "%20"))).toString()
    }

    val command: List<String> = listOf(
        Path.of(System.getProperty("java.home"), "bin", "java.exe").toString(), "-XX:TieredStopAtLevel=1", "-Dstdout.encoding=UTF-8", "-Dstdin.encoding=UTF-8",
        "-Dstderr.encoding=UTF-8", "-cp", classPath, FakeClaude::class.java.name,
    )

    private fun say(line: JsonObject) = println(line.toString())

    private fun ask(request: JsonObject) = say(ControlProtocol.request("r1", request))

    private val tool = json("subtype" to "can_use_tool", "tool_name" to "Bash", "tool_use_id" to "t1", "input" to json("command" to "ls"))

    private var effort = "medium"

    /** Messages sent with the text "wait", never taken up. */
    private val held = ArrayList<String>()

    @JvmStatic
    fun main(args: Array<String>) {
        while (true) {
            val line = JsonParser.parseString(readlnOrNull() ?: break).asJsonObject
            when (line.string("type")) {
                "control_request" -> {
                    val request = line.obj("request")!!
                    val id = line.required("request_id")
                    when (request.string("subtype")) {
                        "initialize" -> say(ControlProtocol.answer(id, json()))
                        // Acknowledged whatever it is, as claude does.
                        "apply_flag_settings" -> {
                            request.obj("settings")!!.required("effortLevel").takeIf { it in setOf("low", "medium", "high") }?.let { effort = it }
                            say(ControlProtocol.answer(id, json()))
                        }
                        "get_settings" -> say(ControlProtocol.answer(id, json("applied" to json("model" to "fake", "effort" to effort))))
                        "get_usage" -> say(ControlProtocol.answer(id, json("rate_limits_available" to false, "asked" to request)))
                        // Refuses a rewind to "gone", as claude does: a success that rewound nothing.
                        "rewind_conversation" -> {
                            val target = request.required("target_message_uuid")
                            say(ControlProtocol.answer(id, if (target == "gone") json("rewound" to false, "error" to "no such message", "reason" to "target_not_found") else json("rewound" to true)))
                        }
                        "rewind_files" -> say(ControlProtocol.answer(id, JsonParser.parseString(
                            if (request.required("user_message_id") == "gone") """{"canRewind":false,"error":"No file checkpoint found for this message."}""" else """{"canRewind":true,"filesChanged":["a.kt"],"insertions":1,"deletions":0}""",
                        ).asJsonObject))
                        "set_model" -> say(ControlProtocol.refusal(id, "no such model"))
                        "interrupt" -> {
                            say(json("type" to "control_cancel_request", "request_id" to "r1"))
                            val back = if (request.flag("cancel_queued")) held.toList().also { held.clear() } else emptyList()
                            back.forEach { say(json("type" to "command_lifecycle", "command_uuid" to it, "state" to "cancelled")) }
                            say(ControlProtocol.answer(id, json("cancelled" to com.google.gson.JsonArray().apply { back.forEach(::add) })))
                        }
                    }
                }
                "control_response" -> say(json("type" to "heard", "response" to line.obj("response")))
                "user" -> when (val text = line.obj("message")!!.string("content")) {
                    "permission" -> ask(tool)
                    "unknown" -> ask(json("subtype" to "brand_new"))
                    "unreadable" -> ask(json("subtype" to "can_use_tool"))
                    "garbage" -> println("not json").also { say(json("type" to "heard")) }
                    "crash" -> {
                        System.err.println("zażółć: out of luck")
                        System.exit(7)
                    }
                    "wait" -> say(json("type" to "command_lifecycle", "command_uuid" to line.required("uuid"), "state" to "queued")).also { held += line.required("uuid") }
                    "start" -> say(json("type" to "command_lifecycle", "command_uuid" to line.required("uuid"), "state" to "started")).also {
                        say(json("type" to "result", "subtype" to "success", "uuid" to "r-${line.required("uuid")}"))
                    }
                    "hang" -> Thread.sleep(60_000)
                    else -> say(json("type" to "heard", "text" to text, "env" to System.getenv().keys.filter { it.startsWith("CLAUDE") }.sorted().joinToString()))
                }
            }
        }
    }
}
