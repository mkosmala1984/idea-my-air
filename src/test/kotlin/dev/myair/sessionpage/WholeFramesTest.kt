package dev.myair.sessionpage

import org.cef.handler.CefNativeRenderHandler
import java.awt.Rectangle
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals

class WholeFramesTest {
    private val calls = mutableListOf<Pair<String, List<Any?>>>()
    private val platform = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(CefNativeRenderHandler::class.java)) { _, method, args ->
        calls += method.name to (args?.toList() ?: emptyList())
        when (method.returnType) {
            Rectangle::class.java -> Rectangle(1, 2, 3, 4)
            Boolean::class.java -> true
            Double::class.java -> 1.5
            else -> null
        }
    } as CefNativeRenderHandler

    @Test
    fun `a frame is taken over whole, whatever parts of it changed`() {
        WholeFrames(platform).onPaintWithSharedMem(null, false, 3, "frame", 7, 800, 600)
        assertEquals<List<Pair<String, List<Any?>>>>(listOf("onPaintWithSharedMem" to listOf(null, false, 0, "frame", 7L, 800, 600)), calls)
    }

    @Test
    fun `everything else goes to the platform's handler as it is`() {
        val methods = CefNativeRenderHandler::class.java.methods.filter { it.name != "onPaintWithSharedMem" }
        val whole = WholeFrames(platform)
        for (method in methods) method.invoke(whole, *method.parameterTypes.map { blank(it) }.toTypedArray())
        assertEquals(methods.map { it.name }, calls.map { it.first })
    }

    private fun blank(type: Class<*>): Any? = when (type) {
        Boolean::class.java -> false
        Int::class.java -> 0
        Long::class.java -> 0L
        Double::class.java -> 0.0
        else -> null
    }
}
