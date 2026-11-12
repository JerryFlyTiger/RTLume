package dev.rtlume.project

import com.intellij.notification.Notification
import com.intellij.notification.Notifications
import com.intellij.openapi.application.WriteAction
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtil
import dev.rtlume.RtlumePlatformTestCase
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PLAN.md §4 M3a spec 3: "不動 .slang/server.json" - [RtlumePersonalDefinesWriter]
 * must only ever touch `.slang/local/server.json`, the machine-local file, and
 * never the team-shared `.slang/server.json` the user owns (第 1 輪冷讀 item 12).
 */
class RtlumePersonalDefinesWriterTest : RtlumePlatformTestCase() {

    private val sharedServerJsonText = "{\n  \"build\": \"design.f\"\n}\n"

    fun testSharedServerJsonIsUnchangedWhenItExists() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val root = psiFile.virtualFile.parent
        val sharedFile = WriteAction.computeAndWait<com.intellij.openapi.vfs.VirtualFile, RuntimeException> {
            val slangDir = VfsUtil.createDirectoryIfMissing(root, ".slang")
            val file = slangDir.createChildData(this, "server.json")
            file.setBinaryContent(sharedServerJsonText.toByteArray(StandardCharsets.UTF_8))
            file
        }

        RtlumeProjectSettings.getInstance(project).defines = listOf("FOO")
        assertTrue("RtlumePersonalDefinesWriter.write should succeed", RtlumePersonalDefinesWriter.write(project))

        assertEquals(
            "writing personal defines must not touch .slang/server.json",
            sharedServerJsonText,
            String(sharedFile.contentsToByteArray(), StandardCharsets.UTF_8),
        )
    }

    fun testSharedServerJsonIsNotCreatedWhenAbsent() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val root = psiFile.virtualFile.parent

        RtlumeProjectSettings.getInstance(project).defines = listOf("FOO")
        assertTrue("RtlumePersonalDefinesWriter.write should succeed", RtlumePersonalDefinesWriter.write(project))

        val slangDir = root.findChild(".slang")
        assertNotNull(".slang/local/server.json should still have been created", slangDir?.findChild("local"))
        assertNull(
            "writing personal defines must not create .slang/server.json",
            slangDir?.findChild("server.json"),
        )
    }

    /** 第 2 輪冷讀 item 4: non-string "flags" (here a JSON array) is unparseable, same as invalid JSON. */
    fun testNonStringFlagsIsLeftUnchangedAndNotifies() {
        val psiFile = myFixture.addFileToProject("top.sv", "module top; endmodule\n")
        val root = psiFile.virtualFile.parent
        val localServerJsonText = "{\n  \"flags\": [\"-DFOO\"]\n}\n"
        val localFile = WriteAction.computeAndWait<com.intellij.openapi.vfs.VirtualFile, RuntimeException> {
            val localDir = VfsUtil.createDirectoryIfMissing(root, ".slang/local")
            val file = localDir.createChildData(this, "server.json")
            file.setBinaryContent(localServerJsonText.toByteArray(StandardCharsets.UTF_8))
            file
        }

        RtlumeProjectSettings.getInstance(project).defines = listOf("FOO")

        val notifications = CopyOnWriteArrayList<Notification>()
        val disposable = Disposer.newDisposable()
        val wrote = try {
            project.messageBus.connect(disposable).subscribe(
                Notifications.TOPIC,
                object : Notifications {
                    override fun notify(notification: Notification) {
                        notifications.add(notification)
                    }
                },
            )
            RtlumePersonalDefinesWriter.write(project)
        } finally {
            Disposer.dispose(disposable)
        }

        assertFalse("write should fail when \"flags\" is not a string", wrote)
        assertEquals(
            "the file must be left unchanged when \"flags\" is not a string",
            localServerJsonText,
            String(localFile.contentsToByteArray(), StandardCharsets.UTF_8),
        )
        assertEquals("expected exactly one write-failed notification", 1, notifications.size)
    }
}
