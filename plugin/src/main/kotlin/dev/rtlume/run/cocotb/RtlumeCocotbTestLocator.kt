package dev.rtlume.run.cocotb

import com.intellij.execution.Location
import com.intellij.execution.PsiLocation
import com.intellij.execution.testframework.sm.runner.SMTestLocator
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.OpenFileDescriptor
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.PsiFile
import com.intellij.psi.PsiManager
import com.intellij.psi.search.GlobalSearchScope
import java.nio.file.Files
import java.nio.file.Path

/**
 * Finds the Python file and the `def` line of a node of the cocotb test tree (PLAN.md M22). The
 * location hint of the converter is `cocotb://<module>/<name>`: [getLocation] gets
 * `<module>/<name>` as `path`. The module is a dotted identifier without `/`; the test name may
 * contain `/` (parametrized tests), so the path is cut at the first `/` only. The location is
 * built here, not with `FileUrlProvider` (see [RtlumeCocotbLineLocation]). A suite
 * (no `/`) and a test whose `def` isn't found open the file at its first line.
 *
 * Limit: only [workDir] is searched. A module on `PYTHONPATH` or in another directory named by
 * `COCOTB_TEST_MODULES` is not found (no location, the node just isn't navigable). That holds for a failed
 * node too: its double click needs a location before it looks at the traceback. Under the read lock a
 * path the VFS can't discover without an event is not found either: a new file or directory under a
 * directory it has listed completely, or a name it has already looked up and missed.
 *
 * [DumbAware]: nothing here uses an index, and the platform asks for it before it calls a locator
 * while the project indexes.
 */
class RtlumeCocotbTestLocator(private val workDir: Path) : SMTestLocator, DumbAware {

    override fun getLocation(protocol: String, path: String, project: Project, scope: GlobalSearchScope): List<Location<*>> {
        if (protocol != PROTOCOL) return emptyList()
        val slash = path.indexOf('/')
        val module = if (slash < 0) path else path.substring(0, slash)
        val name = if (slash < 0) null else path.substring(slash + 1)
        for (relative in RtlumeCocotbTestLocations.candidatePaths(module)) {
            val file = workDir.resolve(relative)
            if (!Files.isRegularFile(file)) continue
            val virtualFile = findVirtualFile(file) ?: continue
            val psiFile = PsiManager.getInstance(project).findFile(virtualFile) ?: continue
            val line = if (name == null) 0 else defLine(virtualFile, file, name) ?: 0
            return listOf(RtlumeCocotbLineLocation(psiFile, line))
        }
        return emptyList()
    }

    /**
     * Under the read lock the platform forbids a synchronous refresh (it logs an error), so there the
     * file is only looked up. Only a path the VFS can't discover without an event is not found: a new
     * file or directory under a directory it has listed completely, or a name it has already looked up
     * and missed. The empty result is cached by `SMTestProxy` until the next PSI modification.
     * Without the lock the file is refreshed first.
     */
    private fun findVirtualFile(file: Path): VirtualFile? {
        val fileSystem = LocalFileSystem.getInstance()
        return if (ApplicationManager.getApplication().holdsReadLock()) fileSystem.findFileByNioFile(file)
        else fileSystem.refreshAndFindFileByNioFile(file)
    }

    /** The text of the loaded document, if any (it may hold unsaved edits), else the disk. */
    private fun defLine(virtualFile: VirtualFile, file: Path, name: String): Int? {
        val text = FileDocumentManager.getInstance().getCachedDocument(virtualFile)?.immutableCharSequence?.toString()
            ?: try {
                Files.readString(file)
            } catch (_: Exception) {
                return null
            }
        return RtlumeCocotbTestLocations.findDefLine(text, name)
    }

    companion object {
        const val PROTOCOL = "cocotb"
    }
}

/**
 * A location in [file] that opens at [line] (0-based). Not `FileUrlProvider.createLocationFor`: in
 * the standalone IDE a `.py` file is a TextMate file whose PSI is one leaf, so that function
 * resolves any line to offset 0 (seen in `RtlumeCocotbTestLocatorTest`).
 */
internal class RtlumeCocotbLineLocation(file: PsiFile, private val line: Int) : PsiLocation<PsiFile>(file) {
    override fun getOpenFileDescriptor(): OpenFileDescriptor? =
        virtualFile?.let { OpenFileDescriptor(project, it, line, 0) }
}
