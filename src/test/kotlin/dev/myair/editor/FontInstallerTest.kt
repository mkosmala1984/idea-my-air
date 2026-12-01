package dev.myair.editor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.exists
import kotlin.io.path.readBytes

class FontInstallerTest {
    private fun zipOf(vararg entries: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    @Test
    fun `parseGitHubReleaseAssetUrl picks the first matching asset`() {
        val json = """
            {
              "assets": [
                {"name": "README.txt", "browser_download_url": "https://example.com/README.txt"},
                {"name": "Fira_Code_v6.2.zip", "browser_download_url": "https://example.com/Fira_Code_v6.2.zip"}
              ]
            }
        """.trimIndent()
        val url = parseGitHubReleaseAssetUrl(json, Regex("Fira_Code_v.*\\.zip"))
        assertEquals("https://example.com/Fira_Code_v6.2.zip", url)
    }

    @Test
    fun `parseGitHubReleaseAssetUrl throws when no asset matches`() {
        val json = """{"assets": [{"name": "other.tar.gz", "browser_download_url": "https://example.com/other.tar.gz"}]}"""
        assertThrows(IllegalStateException::class.java) {
            parseGitHubReleaseAssetUrl(json, Regex("Fira_Code_v.*\\.zip"))
        }
    }

    @Test
    fun `extractFontEntries prefers static matching fonts and skips macOS junk and variable fonts`() {
        val zip = zipOf(
            "__MACOSX/ttf/._FiraCode-Regular.ttf" to byteArrayOf(1),
            "variable_ttf/FiraCode-VF.ttf" to byteArrayOf(2),
            "ttf/FiraCode-Regular.ttf" to byteArrayOf(3, 4),
            "ttf/FiraCode-Bold.ttf" to byteArrayOf(5, 6),
            "woff2/FiraCode-Regular.woff2" to byteArrayOf(7),
        )
        val extracted = extractFontEntries(zip, Regex("ttf/FiraCode-.*\\.ttf"))
        assertEquals(listOf("FiraCode-Regular.ttf", "FiraCode-Bold.ttf"), extracted.map { it.fileName })
        assertTrue(extracted[0].bytes.contentEquals(byteArrayOf(3, 4)))
    }

    @Test
    fun `extractFontEntries falls back to any static font when entryPattern does not match`() {
        val zip = zipOf(
            "moved/NewLayout-Regular.otf" to byteArrayOf(9, 8),
            "variable/NewLayout-VF.ttf" to byteArrayOf(1),
        )
        val extracted = extractFontEntries(zip, Regex("old/path/.*\\.ttf"))
        assertEquals(listOf("NewLayout-Regular.otf"), extracted.map { it.fileName })
    }

    @Test
    fun `extractFontEntries skips unmatched variants during extraction`() {
        val zip = zipOf(
            "IosevkaTerm-Regular.ttf" to byteArrayOf(1, 2),
            "IosevkaTerm-Bold.ttf" to byteArrayOf(3, 4),
            "IosevkaTerm-ExtendedHeavyOblique.ttf" to byteArrayOf(5, 6),
        )
        val extracted = extractFontEntries(zip, Regex(".*IosevkaTerm-(Regular|Bold|Italic|BoldItalic)\\.ttf", RegexOption.IGNORE_CASE))
        assertEquals(listOf("IosevkaTerm-Regular.ttf", "IosevkaTerm-Bold.ttf"), extracted.map { it.fileName })
    }

    @Test
    fun `registryFontValueName distinguishes TrueType and OpenType`() {
        assertEquals("Fira Code Regular (TrueType)", registryFontValueName("Fira Code Regular", "FiraCode-Regular.ttf"))
        assertEquals("Monaspace Neon (OpenType)", registryFontValueName("Monaspace Neon", "MonaspaceNeon-Regular.otf"))
    }

    @Test
    fun `pickPrimaryFamily prefers exact name, then shortest prefix match`() {
        assertEquals("Fira Code", pickPrimaryFamily(listOf("Fira Code Retina", "Fira Code", "Fira Code Light"), "Fira Code", "Fira Code"))
        assertEquals("Iosevka Term", pickPrimaryFamily(listOf("Iosevka Term Slab", "Iosevka Term"), "Iosevka Term", "Iosevka"))
        assertEquals("MesloLGS NF", pickPrimaryFamily(listOf("MesloLGS NF Mono", "MesloLGS NF"), "MesloLGS Nerd Font", "Meslo"))
    }

    @Test
    fun `installExtractedFonts writes files, registers in JVM and OS, and broadcasts once`(@TempDir dir: Path) {
        val fonts = listOf(
            ExtractedFont("Demo-Regular.ttf", byteArrayOf(10, 20)),
            ExtractedFont("Demo-Bold.otf", byteArrayOf(30, 40)),
        )
        val registeredOs = mutableListOf<Pair<String, String>>()
        var broadcasts = 0

        val result = installExtractedFonts(
            fonts = fonts,
            fontsDir = dir.resolve("Fonts"),
            preferredName = "Demo Mono",
            matchPrefix = "Demo",
            registerInJvm = { path ->
                val name = path.fileName.toString().substringBefore('.')
                "Demo Mono" to name
            },
            registerInOs = { path, regName -> registeredOs += path.fileName.toString() to regName },
            broadcastChange = { broadcasts++ },
        )

        assertEquals("Demo Mono", result.primaryFamily)
        assertEquals(setOf("Demo Mono"), result.families)
        assertEquals(2, result.files.size)
        assertTrue(result.files[0].exists())
        assertTrue(result.files[0].readBytes().contentEquals(byteArrayOf(10, 20)))
        assertEquals(
            listOf(
                "Demo-Regular.ttf" to "Demo-Regular (TrueType)",
                "Demo-Bold.otf" to "Demo-Bold (OpenType)",
            ),
            registeredOs,
        )
        assertEquals(1, broadcasts)
    }
}
