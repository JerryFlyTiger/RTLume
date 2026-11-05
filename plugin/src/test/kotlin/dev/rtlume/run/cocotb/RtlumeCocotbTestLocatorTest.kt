package dev.rtlume.run.cocotb

import com.intellij.execution.Location
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbService
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtil
import com.intellij.openapi.vfs.newvfs.impl.VfsRootAccess
import com.intellij.openapi.vfs.newvfs.impl.VirtualDirectoryImpl
import com.intellij.psi.search.GlobalSearchScope
import com.intellij.testFramework.DumbModeTestUtils
import dev.rtlume.RtlumePlatformTestCase
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * PLAN.md M22-B2b2: [RtlumeCocotbTestLocator] finds the file of a module under the working directory and
 * lands on the `def` line of the test. The assertion reads the line the navigation would open (last step of the chain).
 */
class RtlumeCocotbTestLocatorTest : RtlumePlatformTestCase() {

    private lateinit var work: Path

    override fun setUp() {
        super.setUp()
        work = Files.createTempDirectory("rtlume-cocotb-locator-test").toRealPath()
        Files.createDirectories(work.resolve("tests"))
        Files.writeString(
            work.resolve("tests/test_x.py"),
            """
            import cocotb

            @cocotb.test()
            async def first(dut):
                pass

            @cocotb.parametrize(arg=[1, 2])
            @cocotb.test()
            async def func(dut, arg):
                pass
            """.trimIndent() + "\n",
        )
        Files.writeString(work.resolve("plain.py"), "x = 1\n")
        Files.createDirectories(work.resolve("pkg"))
        Files.writeString(work.resolve("pkg/__init__.py"), "import cocotb\n\n\nasync def in_init(dut):\n    pass\n")
        VfsRootAccess.allowRootAccess(testRootDisposable, work.toString())
    }

    override fun tearDown() {
        var failure: Throwable? = null
        if (::work.isInitialized) {
            try {
                check(work.toFile().deleteRecursively() && !Files.exists(work)) { "couldn't delete $work" }
            } catch (t: Throwable) {
                failure = t
            }
        }
        try {
            super.tearDown()
        } catch (t: Throwable) {
            failure?.addSuppressed(t) ?: run { failure = t }
        }
        failure?.let { throw it }
    }

    private fun locate(protocol: String, path: String, dir: Path = work): List<Location<*>> =
        RtlumeCocotbTestLocator(dir).getLocation(protocol, path, project, GlobalSearchScope.allScope(project))

    /** 0-based line the navigation opens: `getNavigatable()` is what the platform asks for. */
    private fun openedLine(location: Location<*>): Int {
        val descriptor = location.navigatable as OpenFileDescriptor
        if (descriptor.line >= 0) return descriptor.line
        val document = com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(descriptor.file)!!
        return document.getLineNumber(descriptor.offset)
    }

    private fun single(path: String): Location<*> {
        val found = locate("cocotb", path)
        assertEquals(path, 1, found.size)
        return found.single()
    }

    fun testTestLandsOnItsDefLine() {
        val location = single("tests.test_x/first")
        assertEquals(work.resolve("tests/test_x.py"), Path.of(location.virtualFile!!.path))
        assertEquals(3, openedLine(location)) // "async def first" is line 4
    }

    fun testSecondTestLandsOnItsOwnLine() {
        assertEquals(8, openedLine(single("tests.test_x/func")))
    }

    fun testParametrizedNameIsCutAtTheFirstSlashOfThePath() {
        // The name keeps every slash after the first: "func/a/b=1" is the test "func" with a name that has a slash.
        assertEquals(8, openedLine(single("tests.test_x/func/arg=1")))
        assertEquals(8, openedLine(single("tests.test_x/func/a/b")))
    }

    fun testSuiteLandsOnFirstLine() {
        assertEquals(0, openedLine(single("tests.test_x")))
    }

    fun testMissingDefFallsOnFirstLine() {
        assertEquals(0, openedLine(single("plain/no_such_test")))
    }

    fun testMissingFileGivesNoLocation() {
        assertTrue(locate("cocotb", "tests.nope/first").isEmpty())
        assertTrue(locate("cocotb", "tests.nope").isEmpty())
        assertTrue(locate("cocotb", "").isEmpty())
    }

    fun testOtherProtocolGivesNoLocation() {
        assertTrue(locate("python", "tests.test_x/first").isEmpty())
        assertTrue(locate("file", "tests.test_x/first").isEmpty())
    }

    fun testModuleOutsideTheWorkingDirectoryIsNotFound() {
        assertTrue(locate("cocotb", "../x/first").isEmpty())
        assertTrue(locate("cocotb", "tests.test_x/first", work.resolve("tests")).isEmpty())
    }

    fun testModuleThatIsAPackageIsFoundInItsInitFile() {
        val location = single("pkg/in_init")
        assertEquals(work.resolve("pkg/__init__.py"), Path.of(location.virtualFile!!.path))
        assertEquals(3, openedLine(location))
        assertEquals(0, openedLine(single("pkg")))
    }

    fun testUnsavedEditorTextWinsOverTheDisk() {
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(work.resolve("tests/test_x.py"))!!
        val document = FileDocumentManager.getInstance().getDocument(file)!!
        try {
            WriteCommandAction.runWriteCommandAction(project) { document.insertString(0, "\n\n") }
            assertEquals(5, openedLine(single("tests.test_x/first"))) // the disk still says 3
        } finally {
            FileDocumentManager.getInstance().reloadFromDisk(document)
        }
        assertEquals(3, openedLine(single("tests.test_x/first")))
    }

    fun testLocatorIsUsableWhileTheProjectIndexes() {
        DumbModeTestUtils.runInDumbModeSynchronously(project) {
            assertTrue(DumbService.isDumb(project))
            assertTrue(DumbService.getInstance(project).isUsableInCurrentContext(RtlumeCocotbTestLocator(work)))
            assertEquals(3, openedLine(single("tests.test_x/first")))
        }
    }

    fun testFileIsFoundThroughTheVirtualFileSystem() {
        assertNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(work.resolve("plain.py")))
    }

    /** Runs [body] on a pooled thread inside a read action; [body] sees the read lock held. */
    private fun <T> onPooledThreadUnderReadLock(body: () -> T): T {
        val future = ApplicationManager.getApplication().executeOnPooledThread<T> {
            ReadAction.compute<T, RuntimeException> {
                assertTrue(ApplicationManager.getApplication().holdsReadLock())
                body()
            }
        }
        try {
            return future.get(60, TimeUnit.SECONDS)
        } catch (t: TimeoutException) {
            future.cancel(true)
            throw t
        }
    }

    private fun locateInBackgroundReadAction(path: String): List<Location<*>> =
        onPooledThreadUnderReadLock { locate("cocotb", path) }

    /**
     * A new Python file on disk inside a directory the VFS has listed completely, so the VFS has no
     * entry for it and learns about it only through a refresh.
     */
    private fun newFileInFullyListedDirectory(name: String): Path {
        val dir = work.resolve("listed")
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("old.py"), "x = 1\n")
        val virtualDir = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(dir)!!
        assertTrue(virtualDir.children.isNotEmpty())
        assertTrue((virtualDir as VirtualDirectoryImpl).allChildrenLoaded())
        val fresh = dir.resolve(name)
        Files.writeString(fresh, "import cocotb\n\n\nasync def brand_new(dut):\n    pass\n")
        assertNull(LocalFileSystem.getInstance().findFileByPathIfCached(fresh.toString()))
        return fresh
    }

    /** Canary: the platform reports a synchronous refresh under the read lock in this environment. */
    fun testPlatformReportsSynchronousRefreshUnderReadLock() {
        val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(work.resolve("plain.py"))!!
        try {
            onPooledThreadUnderReadLock { VfsUtil.markDirtyAndRefresh(false, false, false, file) }
        } catch (e: ExecutionException) {
            val chain = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.joinToString("\n")
            assertTrue(chain, chain.contains("synchronous refresh under read lock"))
            return
        }
        fail("no error for a synchronous refresh under the read lock: the checks of this environment can't detect anything")
    }

    fun testUnderBackgroundReadActionForFileAlreadyInVfs() {
        LocalFileSystem.getInstance().refreshAndFindFileByNioFile(work.resolve("tests/test_x.py"))!!
        val found = locateInBackgroundReadAction("tests.test_x/first")
        assertEquals(1, found.size)
        assertEquals(3, openedLine(found.single()))
    }

    fun testUnderBackgroundReadActionForNewFileInFullyListedDirectory() {
        newFileInFullyListedDirectory("test_fresh.py")
        // No error, and no location: under the read lock a new file in a completely listed directory
        // isn't found (accepted, see the locator); SMTestProxy caches the empty result.
        assertTrue(locateInBackgroundReadAction("listed.test_fresh/brand_new").isEmpty())
    }

    fun testUnderBackgroundReadActionForNewFileWhoseParentsTheVfsHasNotListed() {
        // Own precondition: `work` isn't listed completely, so a name under it isn't answered by a "no such child".
        val virtualWork = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(work)!!
        assertFalse((virtualWork as VirtualDirectoryImpl).allChildrenLoaded())
        val dir = work.resolve("unseen")
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("test_new.py"), "import cocotb\n\n\nasync def brand_new(dut):\n    pass\n")
        assertNull(LocalFileSystem.getInstance().findFileByPathIfCached(dir.toString()))
        val found = locateInBackgroundReadAction("unseen.test_new/brand_new")
        assertEquals(1, found.size)
        assertEquals(3, openedLine(found.single()))
    }

    fun testNewFileInFullyListedDirectoryIsFoundOnTheEdt() {
        newFileInFullyListedDirectory("test_fresh_edt.py")
        assertFalse(ApplicationManager.getApplication().holdsReadLock())
        assertEquals(3, openedLine(single("listed.test_fresh_edt/brand_new")))
    }
}
