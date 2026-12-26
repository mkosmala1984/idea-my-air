package dev.myair

import com.intellij.configurationStore.deserialize
import com.intellij.configurationStore.serialize
import com.intellij.openapi.util.JDOMUtil
import dev.myair.editor.SessionLook
import kotlin.test.Test
import kotlin.test.assertEquals

class MyAirSettingsTest {
    /** The settings after `myAir.xml` was written and read again, as over a restart. */
    private fun restarted(before: MyAirSettings): MyAirSettings {
        val written = serialize(before.state)?.let(JDOMUtil::write) ?: "<component />"
        return MyAirSettings().apply { loadState(deserialize<MyAirSettings.Options>(JDOMUtil.load(written))) }
    }

    @Test
    fun `sessions open in the session view when nothing was chosen, after a restart too`() {
        assertEquals(SessionLook.VIEW, MyAirSettings().sessionLook)
        assertEquals(SessionLook.VIEW, restarted(MyAirSettings()).sessionLook)
    }

    @Test
    fun `the terminal chosen for sessions outlives a restart, and so does going back to the view`() {
        val terminal = restarted(MyAirSettings().apply { state.sessionLook = SessionLook.TERMINAL })
        assertEquals(SessionLook.TERMINAL, terminal.sessionLook)
        assertEquals(SessionLook.VIEW, restarted(terminal.apply { state.sessionLook = SessionLook.VIEW }).sessionLook)
    }

    // An enum is written as its toString(), so its title is part of the file.
    @Test
    fun `a session view chosen while the terminal was the default stays`() {
        val stored = JDOMUtil.load("""<component name="MyAirSettings"><option name="sessionLook" value="Session View" /></component>""")
        assertEquals(SessionLook.VIEW, MyAirSettings().apply { loadState(deserialize<MyAirSettings.Options>(stored)) }.sessionLook)
    }
}
