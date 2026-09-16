package dev.rtlume.lang

import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.LanguageFileType
import com.intellij.openapi.vfs.VirtualFile
import javax.swing.Icon

object SystemVerilogFileType : LanguageFileType(SystemVerilogLanguage) {
    override fun getName(): String = "SystemVerilog"
    override fun getDescription(): String = "SystemVerilog source file"
    override fun getDefaultExtension(): String = "sv"
    override fun getIcon(): Icon = RtlumeIcons.FILE
}

object VerilogFileType : LanguageFileType(VerilogLanguage) {
    override fun getName(): String = "Verilog"
    override fun getDescription(): String = "Verilog source file"
    override fun getDefaultExtension(): String = "v"
    override fun getIcon(): Icon = RtlumeIcons.FILE
}

/**
 * Single source of truth for "is this one of our files": both the LSP
 * integration provider and the LSP client descriptor need this check, and
 * must agree, so route both through our registered FileTypes rather than
 * duplicating an extension list in two places.
 */
fun isRtlumeFileType(fileType: FileType): Boolean =
    fileType == SystemVerilogFileType || fileType == VerilogFileType

fun isRtlumeFile(file: VirtualFile): Boolean = isRtlumeFileType(file.fileType)
