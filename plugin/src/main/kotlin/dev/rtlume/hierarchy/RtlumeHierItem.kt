package dev.rtlume.hierarchy

import com.google.gson.JsonElement
import com.google.gson.JsonObject

/**
 * `SlangKind` (`~/Developer/slang-server` `include/ast/HierarchicalView.h`).
 * `UNKNOWN` is the fallback for any name this plugin doesn't recognize yet
 * (PLAN.md §4 M6 spec 3: "未知的 kind 不丟例外（顯示成一般節點）").
 */
enum class RtlumeSlangKind {
    INSTANCE, SCOPE, SCOPE_ARRAY, INTERFACE_PORT, INTERFACE_PORT_ARRAY, PORT, PARAM, LOGIC, INSTANCE_ARRAY, PACKAGE, UNKNOWN;

    companion object {
        fun parse(name: String?): RtlumeSlangKind = when (name) {
            "Instance" -> INSTANCE
            "Scope" -> SCOPE
            "ScopeArray" -> SCOPE_ARRAY
            "InterfacePort" -> INTERFACE_PORT
            "InterfacePortArray" -> INTERFACE_PORT_ARRAY
            "Port" -> PORT
            "Param" -> PARAM
            "Logic" -> LOGIC
            "InstanceArray" -> INSTANCE_ARRAY
            "Package" -> PACKAGE
            else -> UNKNOWN
        }
    }
}

/** `DeclKind` (`include/ast/HierarchicalView.h`), only present on `Instance` items. */
enum class RtlumeDeclKind {
    MODULE, INTERFACE, PROGRAM, PACKAGE, UNKNOWN;

    companion object {
        fun parse(name: String?): RtlumeDeclKind = when (name) {
            "Module" -> MODULE
            "Interface" -> INTERFACE
            "Program" -> PROGRAM
            "Package" -> PACKAGE
            else -> UNKNOWN
        }
    }
}

/** LSP `Location` (`uri` + 0-based `range`), used for `declLoc`. */
data class RtlumeHierLocation(
    val uri: String,
    val startLine: Int,
    val startCharacter: Int,
    val endLine: Int,
    val endCharacter: Int,
)

/**
 * PLAN.md §4 M6 spec 3: a flat DTO for slang-server's untagged
 * `HierItem_t = Variant<Var, Scope, Instance>` (no type tag other than
 * `kind`) - fields that don't apply to a given [kind] are simply absent from
 * the source JSON and stay at their default here.
 */
data class RtlumeHierItem(
    val kind: RtlumeSlangKind,
    val instName: String,
    /** `Var`, `Scope` only. */
    val type: String? = null,
    /** `Var` only. */
    val value: String? = null,
    /** `Scope`, `Instance` only - embedded for `Scope`, lazily fetched via `slang.getScope` for `Instance`. */
    val children: List<RtlumeHierItem> = emptyList(),
    /** `Instance` only. */
    val declName: String? = null,
    val declLoc: RtlumeHierLocation? = null,
    val declKind: RtlumeDeclKind? = null,
    /** `Instance` only - whether the tree node should show an expand arrow before its children are fetched. */
    val hasChildren: Boolean = false,
) {
    companion object {
        /** Parses one `slang.getScope` response element. */
        fun parse(element: JsonElement): RtlumeHierItem {
            val obj = element.asJsonObject
            return RtlumeHierItem(
                kind = RtlumeSlangKind.parse(obj.stringOrNull("kind")),
                instName = obj.stringOrNull("instName") ?: "",
                type = obj.stringOrNull("type"),
                value = obj.stringOrNull("value"),
                children = obj.get("children")?.takeIf { it.isJsonArray }
                    ?.asJsonArray?.map { parse(it) } ?: emptyList(),
                declName = obj.stringOrNull("declName"),
                declLoc = obj.get("declLoc")?.takeIf { it.isJsonObject }?.let { parseLocation(it.asJsonObject) },
                declKind = obj.stringOrNull("declKind")?.let { RtlumeDeclKind.parse(it) },
                hasChildren = obj.get("hasChildren")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false,
            )
        }

        /** Parses a `slang.getScope` response array (the top-level shape returned for every `hierPath`, including the root `""`). */
        fun parseScope(element: JsonElement): List<RtlumeHierItem> = element.asJsonArray.map { parse(it) }

        private fun parseLocation(obj: JsonObject): RtlumeHierLocation? {
            val uri = obj.stringOrNull("uri") ?: return null
            val range = obj.get("range")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val start = range.get("start")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val end = range.get("end")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            return RtlumeHierLocation(
                uri = uri,
                startLine = start.intOrZero("line"),
                startCharacter = start.intOrZero("character"),
                endLine = end.intOrZero("line"),
                endCharacter = end.intOrZero("character"),
            )
        }

        private fun JsonObject.stringOrNull(name: String): String? =
            get(name)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

        private fun JsonObject.intOrZero(name: String): Int =
            get(name)?.takeIf { it.isJsonPrimitive }?.asInt ?: 0
    }
}

/**
 * `hierPath` composition (PLAN.md §4 M6 spec 3: "節點的 hierPath 由父路徑 +
 * instName 組成"). Root children have no parent path; the real-server
 * contract test ([dev.rtlume.hierarchy.RtlumeRealServerHierarchyContractTest])
 * pins that this matches what slang-server itself accepts back into
 * `slang.getScope`/`slang.setActiveInstance`/`slang.showHierLocation`.
 *
 * Array/generate-block elements' own `instName` is already bracketed
 * (`"[0]"`, `"[1]"`, ...) by `handleInstanceArray`/`handleBlockScopeArray`
 * (`~/Developer/slang-server` `include/ast/HierarchicalView.h`), and
 * `Symbol::getHierarchicalPath` (`external/slang/source/ast/Symbol.cpp`)
 * appends that index straight onto the parent path with no separator - so
 * an `instName` starting with `[` must not get a `.` in front of it, or the
 * composed path (e.g. `top.arr.[0]`) doesn't match what the server itself
 * would produce (`top.arr[0]`) and every lookup against it fails.
 */
fun rtlumeHierPath(parentPath: String, instName: String): String = when {
    parentPath.isEmpty() -> instName
    instName.startsWith("[") -> "$parentPath$instName"
    else -> "$parentPath.$instName"
}
