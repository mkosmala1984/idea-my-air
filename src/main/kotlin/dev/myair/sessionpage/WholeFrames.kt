package dev.myair.sessionpage

import com.intellij.ui.jcef.JBCefOSRHandlerFactory
import org.cef.browser.CefBrowser
import org.cef.browser.CefPaintEvent
import org.cef.handler.CefAcceleratedPaintInfo
import org.cef.handler.CefNativeRenderHandler
import org.cef.handler.CefRenderHandler
import org.cef.misc.CefRange
import java.awt.Rectangle
import java.util.function.Consumer
import javax.swing.JComponent

/**
 * Has the IDE take over every frame of the browser as a whole. JCEF names the parts that differ from the frame before, and the
 * platform's handler (`JBCefNativeOsrHandler`) copies those of the last frame alone when Swing paints: with two frames in
 * between, as an opening list and then its blinking caret, what the first one changed never came to the screen.
 */
class WholeFrames(private val platform: CefNativeRenderHandler) : CefNativeRenderHandler by platform {
    /** To the platform no parts at all mean the whole frame, which the shared memory always holds. */
    override fun onPaintWithSharedMem(browser: CefBrowser?, popup: Boolean, dirtyRectsCount: Int, sharedMemName: String?, sharedMemHandle: Long, width: Int, height: Int) =
        platform.onPaintWithSharedMem(browser, popup, 0, sharedMemName, sharedMemHandle, width, height)

    // Delegation leaves out methods with a body.
    override fun onAcceleratedPaint(browser: CefBrowser?, popup: Boolean, dirtyRects: Array<out Rectangle>?, info: CefAcceleratedPaintInfo?) = platform.onAcceleratedPaint(browser, popup, dirtyRects, info)
    override fun addOnPaintListener(listener: Consumer<CefPaintEvent>?) = platform.addOnPaintListener(listener)
    override fun setOnPaintListener(listener: Consumer<CefPaintEvent>?) = platform.setOnPaintListener(listener)
    override fun removeOnPaintListener(listener: Consumer<CefPaintEvent>?) = platform.removeOnPaintListener(listener)
    override fun OnImeCompositionRangeChanged(browser: CefBrowser?, selectionRange: CefRange?, characterBounds: Array<out Rectangle>?) =
        platform.OnImeCompositionRangeChanged(browser, selectionRange, characterBounds)
    override fun OnTextSelectionChanged(browser: CefBrowser?, selectedText: String?, selectionRange: CefRange?) = platform.OnTextSelectionChanged(browser, selectedText, selectionRange)

    /** For a browser of this process, where the platform copies each frame as it comes, its handler stays as it is. */
    object Factory : JBCefOSRHandlerFactory {
        override fun createCefRenderHandler(component: JComponent): CefRenderHandler =
            super.createCefRenderHandler(component).let { if (it is CefNativeRenderHandler) WholeFrames(it) else it }
    }
}
