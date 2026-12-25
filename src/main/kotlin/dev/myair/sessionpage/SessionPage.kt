package dev.myair.sessionpage

import com.google.gson.JsonObject
import com.intellij.ide.ui.LafManagerListener
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.thisLogger
import com.intellij.openapi.util.Disposer
import com.intellij.ui.JBColor
import com.intellij.ui.jcef.JBCefBrowser
import com.intellij.ui.jcef.JBCefBrowserBase
import com.intellij.ui.jcef.JBCefJSQuery
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.UIUtil
import dev.myair.MyAirSettings
import dev.myair.sessioninput.SessionLooks
import dev.myair.sessionview.ThreadChange
import dev.myair.sessionview.Turn
import dev.myair.sessionview.pageMessage
import org.cef.browser.CefBrowser
import org.cef.browser.CefFrame
import org.cef.handler.CefLifeSpanHandlerAdapter
import org.cef.handler.CefLoadHandlerAdapter
import org.cef.handler.CefRequestHandler
import org.cef.handler.CefRequestHandlerAdapter
import org.cef.network.CefRequest
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.swing.JComponent
import javax.swing.Timer

/**
 * A session's thread (`session/index.html`, built from `session-web/`) in a JCEF browser. What the page posts arrives at
 * [onRequest] on the EDT; it begins with [PageRequest.Ready], which is answered with [begin], and until then changes are
 * dropped. The page follows the IDE's theme and, once told by [restyle], the look the user set. It makes no request of its own (its Content-Security-Policy), and is never
 * left: links open only through [PageRequest.OpenUrl]. Files in [dir] are named from there on. [onCrash] is told on the EDT when the page's process died.
 */
class SessionPage(parent: Disposable, private val dir: Path, private val onRequest: (PageRequest) -> Unit, private val onCrash: (String) -> Unit) {
    private val browser = JBCefBrowser()
    private val query = JBCefJSQuery.create(browser as JBCefBrowserBase)

    // One thread keeps the messages in order; a long thread's JSON takes too long for the EDT and the host's lock.
    private val writer = AppExecutorUtil.createBoundedScheduledExecutorService("My Air session page", 1)
    private val queue = PageQueue()
    private var begun = false
    private var scheduled = false

    /**
     * After a change of size JCEF starts an empty image and copies into it only what the browser painted anew
     * (`JBCefOsrHandler.onPaint`): while an answer grows that may be its last paragraph, with the rest of the page blank until
     * something repaints it. After a jump to a far place of the thread the old place can stay there in the same way, all of it but
     * some lines. So the whole page is asked for once the size, or the place, holds still.
     */
    private val repainting = Timer(REPAINT_MS) { if (!browser.isDisposed) browser.cefBrowser.invalidate() }.apply { isRepeats = false }

    val component: JComponent get() = browser.component

    init {
        Disposer.register(parent, browser)
        Disposer.register(browser, query)
        Disposer.register(browser) { writer.shutdownNow() }
        Disposer.register(browser) { repainting.stop() }
        browser.component.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(e: ComponentEvent) = repaint()
        })
        browser.setProperty(JBCefBrowserBase.Properties.NO_CONTEXT_MENU, true)
        background()
        query.addHandler { json ->
            // The CEF thread; a message the plugin cannot read is reported, never thrown into CEF.
            val request = runCatching { PageRequest.parse(json) }.onFailure { thisLogger().error(it) }.getOrNull()
            if (request != null) UIUtil.invokeLaterIfNeeded { if (!browser.isDisposed) onRequest(request) }
            null
        }
        browser.jbCefClient.addLoadHandler(object : CefLoadHandlerAdapter() {
            override fun onLoadEnd(cefBrowser: CefBrowser, frame: CefFrame, httpStatusCode: Int) {
                if (frame.isMain) run(connectScript(query.inject("json")))
            }
        }, browser.cefBrowser)
        browser.jbCefClient.addRequestHandler(object : CefRequestHandlerAdapter() {
            override fun onBeforeBrowse(cefBrowser: CefBrowser, frame: CefFrame, request: CefRequest, userGesture: Boolean, isRedirect: Boolean) = userGesture

            override fun onRenderProcessTerminated(cefBrowser: CefBrowser, status: CefRequestHandler.TerminationStatus, code: Int, message: String?) {
                UIUtil.invokeLaterIfNeeded { if (!browser.isDisposed) onCrash("$status $code ${message.orEmpty()}".trim()) }
            }
        }, browser.cefBrowser)
        browser.jbCefClient.addLifeSpanHandler(object : CefLifeSpanHandlerAdapter() {
            override fun onBeforePopup(cefBrowser: CefBrowser, frame: CefFrame, url: String?, name: String?) = true
        }, browser.cefBrowser)
        ApplicationManager.getApplication().messageBus.connect(browser).subscribe(LafManagerListener.TOPIC, LafManagerListener { restyle() })
        browser.loadHTML(html, PAGE_URL)
    }

    fun close() = Disposer.dispose(browser)

    /** Shows [turns] in place of what the page shows; every [post] from now on goes on from them. Any thread. */
    fun begin(turns: List<Turn>) {
        synchronized(queue) { begun = true }
        post(listOf(ThreadChange.Reset(turns)))
    }

    /** Tells the page of [changes]; dropped before [begin]. Any thread, and at once: a lock may be held. */
    fun post(changes: List<ThreadChange>) {
        synchronized(queue) {
            if (!begun) return
            changes.forEach(queue::add)
            if (scheduled || writer.isShutdown) return
            scheduled = true
            // Claude writes a few letters at a time; the eye does not need each of them.
            writer.schedule(::flush, FLUSH_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun flush() {
        val changes = synchronized(queue) {
            scheduled = false
            queue.take()
        }
        try {
            val dark = dark()
            val look = look(dark)
            send(changes.map { pageMessage(it, dark, look, dir) })
        } catch (e: RuntimeException) {
            // Nobody reads the Future, so an exception would vanish with it.
            thisLogger().error("Cannot show a session's thread", e)
        }
    }

    /** The page's `--bg`, there before the page is; the browser puts it over the page's own, so it follows the theme too. */
    private fun background() = browser.setPageBackgroundColor(if (dark()) "#1e1f22" else "#ffffff")

    /** Has the whole page drawn anew once it holds still. */
    fun repaint() = repainting.restart()

    /** Closes the diagram that covers the page. */
    fun closeEnlarged() = send(listOf(closeEnlargedMessage()))

    /** Opens the search over the thread, or goes to its next or previous match. */
    fun find(step: FindStep) = send(listOf(findMessage(step)))

    /** Opens the list of the user's messages, or closes it. */
    fun outline() = send(listOf(outlineMessage()))

    /** Gives the page the theme and the look as they are now; what is being read stays where it is. */
    fun restyle() {
        background()
        repaint()
        if (synchronized(queue) { begun } && !writer.isShutdown) writer.execute { dark().let { send(listOf(themeMessage(it, look(it)))) } }
    }

    /** Tells the page what can be done at the messages; dropped before [begin]. */
    fun show(points: Points) {
        if (synchronized(queue) { begun } && !writer.isShutdown) writer.execute { send(listOf(pointsMessage(points))) }
    }

    private fun send(messages: List<JsonObject>) = run(applyScript(messages))

    private fun run(script: String) {
        if (!browser.isDisposed) browser.cefBrowser.executeJavaScript(script, browser.cefBrowser.url, 0)
    }

    companion object {
        private const val PAGE_URL = "https://myair.session/"
        private const val FLUSH_MS = 30L
        private const val REPAINT_MS = 150

        private val html: String by lazy {
            checkNotNull(SessionPage::class.java.getResourceAsStream("/session/index.html")) { "session/index.html missing; run npm run build in session-web" }
                .use { String(it.readAllBytes(), Charsets.UTF_8) }
        }

        fun dark() = !JBColor.isBright()

        private fun look(dark: Boolean) = pageLook(MyAirSettings.getInstance().appearance, dark, SessionLooks.fontSize)
    }
}
