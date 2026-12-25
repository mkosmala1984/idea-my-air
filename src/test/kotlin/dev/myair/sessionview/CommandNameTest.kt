package dev.myair.sessionview

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CommandNameTest {
    @Test fun `a command is named by its first part that does something`() {
        val names = mapOf(
            "cd E:/dev/a && env -u CLAUDE_A -u CLAUDE_B ./gradlew --no-daemon runIde > C:/tmp/log 2>&1" to "./gradlew --no-daemon runIde",
            "cd /e/dev/a; git status --short; cat > x.py <<'E'\nimport sys\nE" to "git status --short",
            "cd /e/dev/a\npython - <<'E'\nd='a b'\nE" to "python -",
            "export JAVA_HOME=\"C:/Program Files/jdk\"; export PATH=\"\$JAVA_HOME/bin:\$PATH\"; mvn -q test | tail -5" to "mvn -q test",
            "JAVA_HOME=\"C:/x y\" A=1 mvn test -Dx=\"a;b\" 2>&1 | grep 'a|b'" to "mvn test -Dx=\"a;b\"",
            "# comment\nnpm test && npm run build" to "npm test",
            "(cd a && timeout 30 npm test)" to "npm test",
            "\$env:A = 'b'; Get-Process java" to "Get-Process java",
        )
        for ((command, name) in names) assertEquals(name, shortCommand(command), command)
    }

    @Test fun `words and commands with nothing to leave out are not shortened`() {
        for (name in listOf("Run the tests", "Fix B8: a -> b", "Wait for claude's answer; then go on", "/code-review high", "./gradlew test", "cd /e/dev/a", "")) assertNull(shortCommand(name), name)
    }
}
