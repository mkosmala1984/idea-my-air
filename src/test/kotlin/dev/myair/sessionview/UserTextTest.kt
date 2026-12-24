package dev.myair.sessionview

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class UserTextTest {
    @Test fun `a command reads as it was typed`() {
        assertEquals(UserText.Typed("/model opus"), UserText.of("<command-name>/model</command-name>\n <command-message>model</command-message>\n<command-args>opus</command-args>"))
        assertEquals(UserText.Typed("/greet the Moon"), UserText.of("<command-message>greet</command-message>\n<command-name>greet</command-name>\n<command-args>the Moon</command-args>"))
        assertEquals(UserText.Typed("! ls"), UserText.of("<bash-input>ls</bash-input>"))
    }

    @Test fun `the output of a command loses its colours`() {
        assertEquals(UserText.Output("Added dir"), UserText.of("<local-command-stdout>Added \u001B[1mdir\u001B[22m</local-command-stdout>"))
        assertEquals(UserText.Output("a\nb"), UserText.of("<bash-stdout>a</bash-stdout><bash-stderr>b</bash-stderr>"))
    }

    @Test fun `context put before a prompt is not part of it`() {
        assertEquals(UserText.Typed("why?"), UserText.of("<system-reminder>x</system-reminder>\n<ide_selection>y</ide_selection>why?"))
        assertEquals(UserText.Injected, UserText.of("<system-reminder>x</system-reminder>"))
    }

    @Test fun `a prompt that starts with a tag of its own stays`() = assertEquals(UserText.Typed("<div> is broken"), UserText.of("<div> is broken"))
}
