package dev.myair.editor

import com.google.gson.JsonParser
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinDef.HWND
import com.sun.jna.platform.win32.WinDef.LPARAM
import com.sun.jna.platform.win32.WinDef.WPARAM
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import java.awt.Font
import java.awt.GraphicsEnvironment
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import java.util.concurrent.CopyOnWriteArraySet
import java.util.zip.ZipInputStream
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes

/** Where a [SuggestedFont] archive is downloaded from and which font files inside the zip to install. */
sealed interface FontSource {
    val entryPattern: Regex

    /** A direct URL to a `.zip` archive. */
    data class DirectZip(val url: String, override val entryPattern: Regex) : FontSource

    /** Latest GitHub release of [repo] (`owner/name`), picking the first asset matching [assetPattern]. */
    data class GitHubReleaseAsset(
        val repo: String,
        val assetPattern: Regex,
        override val entryPattern: Regex,
    ) : FontSource
}

/** One `.ttf` or `.otf` file extracted from a downloaded font archive. */
data class ExtractedFont(val fileName: String, val bytes: ByteArray) {
    override fun equals(other: Any?): Boolean =
        this === other || (other is ExtractedFont && fileName == other.fileName && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = 31 * fileName.hashCode() + bytes.contentHashCode()
}

/** Result of installing a [SuggestedFont]: the primary family to apply immediately, all registered families, and written files. */
data class InstalledFontResult(
    val primaryFamily: String,
    val families: Set<String>,
    val files: List<Path>,
)

/** Families installed during this IDE run, so [installedConsoleFonts] sees them without waiting for a restart. */
internal val sessionInstalledFonts = CopyOnWriteArraySet<String>()

private const val MAX_EXTRACTED_BYTES = 300L * 1024 * 1024
private const val USER_AGENT = "MyAir-IntelliJ-Plugin"
private const val WINDOWS_FONTS_REG_KEY = "Software\\Microsoft\\Windows NT\\CurrentVersion\\Fonts"
private const val WM_FONTCHANGE = 0x001D
private const val SMTO_ABORTIFHUNG = 0x0002

/** Parses a GitHub Releases API JSON response and returns the `browser_download_url` of the first asset matching [assetPattern]. */
fun parseGitHubReleaseAssetUrl(releaseJson: String, assetPattern: Regex): String {
    val root = JsonParser.parseString(releaseJson).asJsonObject
    val assets = root.getAsJsonArray("assets") ?: error("GitHub release has no assets")
    for (element in assets) {
        val obj = element.asJsonObject
        val name = obj.get("name")?.asString ?: continue
        if (assetPattern.matches(name)) {
            return obj.get("browser_download_url")?.asString
                ?: error("Asset $name has no browser_download_url")
        }
    }
    error("No release asset matched ${assetPattern.pattern}")
}

/**
 * Extracts `.ttf`/`.otf` font files from [zipBytes]. First extracts only static fonts matching [entryPattern] so large
 * multi-weight archives (like Iosevka) do not read unneeded variants into memory; falls back to any static font (and
 * finally any font) only if nothing matched.
 */
fun extractFontEntries(zipBytes: ByteArray, entryPattern: Regex): List<ExtractedFont> {
    fun scan(predicate: (String) -> Boolean): List<ExtractedFont> {
        val result = ArrayList<ExtractedFont>()
        var totalBytes = 0L
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                val rawName = entry.name.replace('\\', '/')
                if (!entry.isDirectory && !rawName.contains("__MACOSX/", ignoreCase = true)) {
                    val lower = rawName.lowercase(Locale.ROOT)
                    if ((lower.endsWith(".ttf") || lower.endsWith(".otf")) && predicate(rawName)) {
                        val fileName = rawName.substringAfterLast('/')
                        if (fileName.isNotBlank() && !fileName.startsWith('.')) {
                            val bytes = zis.readAllBytes()
                            totalBytes += bytes.size
                            check(totalBytes <= MAX_EXTRACTED_BYTES) { "Font archive exceeds $MAX_EXTRACTED_BYTES bytes" }
                            result += ExtractedFont(fileName, bytes)
                        }
                    }
                }
                zis.closeEntry()
            }
        }
        return result.distinctBy { it.fileName.lowercase(Locale.ROOT) }
    }

    val matchedStatic = scan { path ->
        !path.contains("variable", ignoreCase = true) &&
            (entryPattern.matches(path) || entryPattern.matches(path.substringAfterLast('/')))
    }
    if (matchedStatic.isNotEmpty()) return matchedStatic

    val anyStatic = scan { path -> !path.contains("variable", ignoreCase = true) }
    if (anyStatic.isNotEmpty()) return anyStatic

    val anyFont = scan { true }
    if (anyFont.isNotEmpty()) return anyFont

    error("No .ttf or .otf font files found in archive")
}

/** Formats the Windows registry value name for a font file (e.g. `Fira Code Regular (TrueType)`). */
fun registryFontValueName(fontName: String, fileName: String): String {
    val type = if (fileName.lowercase(Locale.ROOT).endsWith(".otf")) "OpenType" else "TrueType"
    return "$fontName ($type)"
}

/** Picks the best primary family name to apply immediately (preferring exact match to [preferredName] or shortest match). */
fun pickPrimaryFamily(families: Collection<String>, preferredName: String, matchPrefix: String): String {
    require(families.isNotEmpty()) { "No font families were registered" }
    return families.firstOrNull { it.equals(preferredName, ignoreCase = true) }
        ?: families.filter { it.contains(matchPrefix, ignoreCase = true) }.minByOrNull { it.length }
        ?: families.minBy { it.length }
}

/**
 * Writes [fonts] to [fontsDir], registers each in the JVM via [registerInJvm], registers each in the OS via
 * [registerInOs], and returns the installed families and written paths.
 */
internal fun installExtractedFonts(
    fonts: List<ExtractedFont>,
    fontsDir: Path,
    preferredName: String,
    matchPrefix: String,
    registerInJvm: (Path) -> Pair<String, String>,
    registerInOs: (Path, String) -> Unit,
    broadcastChange: () -> Unit,
): InstalledFontResult {
    require(fonts.isNotEmpty()) { "No fonts to install" }
    fontsDir.createDirectories()
    val families = LinkedHashSet<String>()
    val written = ArrayList<Path>(fonts.size)
    for (font in fonts) {
        val target = fontsDir.resolve(font.fileName)
        target.writeBytes(font.bytes)
        val (family, fullName) = registerInJvm(target)
        families += family
        registerInOs(target, registryFontValueName(fullName, font.fileName))
        written.add(target)
    }
    broadcastChange()
    return InstalledFontResult(
        primaryFamily = pickPrimaryFamily(families, preferredName, matchPrefix),
        families = families,
        files = written,
    )
}

/** Returns the Windows per-user Fonts directory (`%LOCALAPPDATA%\Microsoft\Windows\Fonts`). */
internal fun windowsUserFontsDir(): Path {
    val localAppData = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() }
        ?: error("LOCALAPPDATA is not set")
    return Path.of(localAppData, "Microsoft", "Windows", "Fonts")
}

/** Downloads [font], installs it into the Windows per-user Fonts folder, and registers it in the running JVM. */
fun downloadAndInstallFont(font: SuggestedFont, onProgress: (String) -> Unit = {}): InstalledFontResult {
    val client = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NORMAL)
        .connectTimeout(Duration.ofSeconds(15))
        .build()

    val zipUrl = when (val source = font.source) {
        is FontSource.DirectZip -> source.url
        is FontSource.GitHubReleaseAsset -> {
            onProgress("Finding latest ${font.name} release...")
            val apiUrl = "https://api.github.com/repos/${source.repo}/releases/latest"
            val json = httpGetText(client, apiUrl)
            parseGitHubReleaseAssetUrl(json, source.assetPattern)
        }
    }

    onProgress("Downloading ${font.name}...")
    val zipBytes = httpGetBytes(client, zipUrl)

    onProgress("Extracting ${font.name}...")
    val extracted = extractFontEntries(zipBytes, font.source.entryPattern)

    onProgress("Installing ${extracted.size} font files...")
    val result = installExtractedFonts(
        fonts = extracted,
        fontsDir = windowsUserFontsDir(),
        preferredName = font.name,
        matchPrefix = font.matchPrefix,
        registerInJvm = { path ->
            val created = Font.createFont(Font.TRUETYPE_FONT, path.toFile())
            GraphicsEnvironment.getLocalGraphicsEnvironment().registerFont(created)
            created.family to created.getFontName(Locale.ENGLISH)
        },
        registerInOs = { path, regName ->
            val absPath = path.toAbsolutePath().toString()
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, WINDOWS_FONTS_REG_KEY, regName, absPath)
            Gdi32Fonts.INSTANCE.AddFontResourceW(WString(absPath))
        },
        broadcastChange = {
            User32Fonts.INSTANCE.SendMessageTimeoutW(
                HWND(Pointer.createConstant(0xFFFFL)),
                WM_FONTCHANGE,
                WPARAM(0),
                LPARAM(0),
                SMTO_ABORTIFHUNG,
                1000,
                null,
            )
        },
    )
    sessionInstalledFonts.addAll(result.families)
    return result
}

private fun httpGetText(client: HttpClient, url: String): String {
    val request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(30))
        .header("User-Agent", USER_AGENT)
        .header("Accept", "application/vnd.github+json")
        .GET()
        .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofString())
    check(response.statusCode() in 200..299) { "HTTP ${response.statusCode()} from $url" }
    return response.body()
}

private fun httpGetBytes(client: HttpClient, url: String): ByteArray {
    val request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(120))
        .header("User-Agent", USER_AGENT)
        .GET()
        .build()
    val response = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
    check(response.statusCode() in 200..299) { "HTTP ${response.statusCode()} from $url" }
    return response.body()
}

private interface Gdi32Fonts : StdCallLibrary {
    fun AddFontResourceW(lpszFilename: WString): Int

    companion object {
        val INSTANCE: Gdi32Fonts = Native.load("gdi32", Gdi32Fonts::class.java)
    }
}

private interface User32Fonts : StdCallLibrary {
    fun SendMessageTimeoutW(
        hWnd: HWND,
        msg: Int,
        wParam: WPARAM,
        lParam: LPARAM,
        fuFlags: Int,
        uTimeout: Int,
        lpdwResult: PointerByReference?,
    ): Pointer?

    companion object {
        val INSTANCE: User32Fonts = Native.load("user32", User32Fonts::class.java)
    }
}
