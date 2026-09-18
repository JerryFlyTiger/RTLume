package dev.rtlume.hierarchy

import com.google.gson.JsonParser
import junit.framework.TestCase

/**
 * PLAN.md §4 M6 spec 7 "純函式" tests: [RtlumeHierItem.parseScope] against
 * JSON shaped exactly like slang-server's `slang.getScope` response
 * (`include/ast/HierarchicalView.h`'s untagged `HierItem_t`, no type tag
 * other than `kind`), plus [rtlumeHierPath] composition.
 */
class RtlumeHierItemParsingTest : TestCase() {

    fun testParsesVarItem() {
        val json = """[{"kind":"Logic","instName":"foo","instLoc":{"uri":"file:///top.sv","range":{"start":{"line":1,"character":2},"end":{"line":1,"character":5}}},"type":"logic","value":"1'b0"}]"""
        val items = RtlumeHierItem.parseScope(JsonParser.parseString(json))
        assertEquals(1, items.size)
        val item = items.single()
        assertEquals(RtlumeSlangKind.LOGIC, item.kind)
        assertEquals("foo", item.instName)
        assertEquals("logic", item.type)
        assertEquals("1'b0", item.value)
        assertTrue(item.children.isEmpty())
    }

    fun testParsesScopeItemWithEmbeddedChildren() {
        val json = """[{"kind":"Scope","instName":"gen_block","children":[
            {"kind":"Logic","instName":"bar","type":"logic"}
        ]}]"""
        val item = RtlumeHierItem.parseScope(JsonParser.parseString(json)).single()
        assertEquals(RtlumeSlangKind.SCOPE, item.kind)
        assertEquals(1, item.children.size)
        assertEquals("bar", item.children.single().instName)
    }

    fun testParsesInstanceItemWithDeclLocAndHasChildren() {
        val json = """[{
            "kind":"Instance","instName":"c",
            "declName":"child","declKind":"Module","hasChildren":true,
            "declLoc":{"uri":"file:///child.sv","range":{"start":{"line":0,"character":7},"end":{"line":0,"character":12}}},
            "children":[]
        }]"""
        val item = RtlumeHierItem.parseScope(JsonParser.parseString(json)).single()
        assertEquals(RtlumeSlangKind.INSTANCE, item.kind)
        assertEquals("child", item.declName)
        assertEquals(RtlumeDeclKind.MODULE, item.declKind)
        assertTrue(item.hasChildren)
        assertTrue(item.children.isEmpty())
        val loc = item.declLoc!!
        assertEquals("file:///child.sv", loc.uri)
        assertEquals(0, loc.startLine)
        assertEquals(7, loc.startCharacter)
        assertEquals(0, loc.endLine)
        assertEquals(12, loc.endCharacter)
    }

    fun testUnknownKindDoesNotThrowAndBecomesUnknown() {
        val json = """[{"kind":"SomethingFutureVersionAdded","instName":"x"}]"""
        val item = RtlumeHierItem.parseScope(JsonParser.parseString(json)).single()
        assertEquals(RtlumeSlangKind.UNKNOWN, item.kind)
        assertEquals("x", item.instName)
    }

    fun testMissingOptionalFieldsDoNotThrow() {
        val json = """[{"kind":"Package","instName":"pkg"}]"""
        val item = RtlumeHierItem.parseScope(JsonParser.parseString(json)).single()
        assertEquals(RtlumeSlangKind.PACKAGE, item.kind)
        assertNull(item.type)
        assertNull(item.declLoc)
        assertFalse(item.hasChildren)
    }

    fun testEmptyRootScope() {
        val items = RtlumeHierItem.parseScope(JsonParser.parseString("[]"))
        assertTrue(items.isEmpty())
    }

    fun testHierPathAtRootIsJustInstName() {
        assertEquals("top", rtlumeHierPath("", "top"))
    }

    fun testHierPathNestsWithDot() {
        assertEquals("top.c", rtlumeHierPath("top", "c"))
    }

    fun testHierPathWithBracketedArrayElementInstNameOmitsDot() {
        // slang-server array/generate-block elements' own instName is just
        // the bracketed index ("[0]", not "arr[0]" - "arr" is the array
        // item's own instName, one level up) and the server's own
        // getHierarchicalPath() appends it with no separator
        // (external/slang/source/ast/Symbol.cpp) - "top.arr.[0]" is not a
        // path the server accepts back.
        assertEquals("top.arr[0]", rtlumeHierPath("top.arr", "[0]"))
    }
}
