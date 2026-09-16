package dev.rtlume.lang

import dev.rtlume.RtlumePlatformTestCase

class FileTypeTest : RtlumePlatformTestCase() {

    fun testSystemVerilogExtensionMapsToOurFileTypeAndLanguage() {
        val file = myFixture.configureByText("module_a.sv", "module m; endmodule")
        assertEquals(SystemVerilogFileType, file.fileType)
        assertEquals(SystemVerilogLanguage, file.language)
    }

    fun testSystemVerilogHeaderExtensionMapsToOurFileTypeAndLanguage() {
        val file = myFixture.configureByText("pkg_a.svh", "`define FOO 1")
        assertEquals(SystemVerilogFileType, file.fileType)
        assertEquals(SystemVerilogLanguage, file.language)
    }

    fun testVerilogExtensionMapsToOurFileTypeAndLanguage() {
        val file = myFixture.configureByText("module_b.v", "module m; endmodule")
        assertEquals(VerilogFileType, file.fileType)
        assertEquals(VerilogLanguage, file.language)
    }

    fun testVerilogHeaderExtensionMapsToOurFileTypeAndLanguage() {
        val file = myFixture.configureByText("pkg_b.vh", "`define BAR 1")
        assertEquals(VerilogFileType, file.fileType)
        assertEquals(VerilogLanguage, file.language)
    }
}
