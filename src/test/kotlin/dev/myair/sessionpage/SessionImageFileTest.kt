package dev.myair.sessionpage

import com.intellij.openapi.fileEditor.impl.EditorHistoryManager
import com.intellij.openapi.fileEditor.impl.IdeDocumentHistoryImpl
import com.intellij.openapi.project.Project
import dev.myair.sessionview.OpenedImage
import dev.myair.sessionview.SessionImage
import dev.myair.sessionview.ToolImage
import org.junit.jupiter.api.Test
import java.lang.reflect.Proxy
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

class SessionImageFileTest {
    private val project = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Project::class.java)) { _, method, _ -> error(method.name) } as Project
    private fun file(image: SessionImage) = SessionImageFile("Image 1.png", image, OpenedImage(byteArrayOf(1), "png"))

    @Test fun `no history of the IDE keeps an image whose tab is closed`() {
        val file = file(ToolImage("a", 0, 1))
        assertFalse((file as EditorHistoryManager.OptionallyIncluded).isIncludedInEditorHistory(project))
        assertFalse((file as IdeDocumentHistoryImpl.SkipFromDocumentHistory).isIncludedInDocumentHistory(project))
    }

    @Test fun `the same image opened again is the file its tab has, another one is not`() {
        assertEquals(file(ToolImage("a", 0, 2)), file(ToolImage("a", 0, 2)))
        assertNotEquals(file(ToolImage("a", 0, 2)), file(ToolImage("a", 1, 2)))
    }
}
