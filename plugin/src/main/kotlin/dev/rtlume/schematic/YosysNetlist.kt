package dev.rtlume.schematic

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser

/** One bit of a yosys connection: a net number or a constant `0`/`1`/`x`/`z`. */
sealed interface YosysBit {
    data class Net(val id: Int) : YosysBit
    data class Const(val value: Char) : YosysBit
}

data class YosysPort(val name: String, val direction: String, val bits: List<YosysBit>)

data class YosysCell(
    val name: String,
    val type: String,
    val hideName: Boolean,
    val parameters: Map<String, String>,
    val attributes: Map<String, String>,
    val portDirections: Map<String, String>,
    val connections: Map<String, List<YosysBit>>,
) {
    val src: String? get() = attributes["src"]
}

data class YosysNetname(
    val name: String,
    val bits: List<YosysBit>,
    val hideName: Boolean,
    val offset: Int,
    val upto: Boolean,
    val src: String?,
)

data class YosysModule(
    val name: String,
    val attributes: Map<String, String>,
    val ports: List<YosysPort>,
    val cells: List<YosysCell>,
    val netnames: List<YosysNetname>,
)

/** A parsed `write_json` document: typed modules plus the raw JSON each module came from. */
class YosysNetlist(
    val modules: Map<String, YosysModule>,
    private val rawModules: Map<String, JsonObject>,
) {
    fun module(name: String): YosysModule? = modules[name]

    /**
     * The caller (slice E) passes this to `YosysFsmDecoder.decode`. It is a deep copy,
     * so changes the caller makes do not affect this netlist.
     */
    fun rawModule(name: String): JsonObject? = rawModules[name]?.deepCopy()
}

sealed interface YosysParseResult {
    data class Ok(val netlist: YosysNetlist) : YosysParseResult
    data class Error(val message: String) : YosysParseResult
}

object YosysNetlistParser {

    private class BadNetlist(message: String) : Exception(message)

    /** Never throws: malformed input comes back as [YosysParseResult.Error]. */
    fun parse(text: String): YosysParseResult {
        return try {
            val root = JsonParser.parseString(text)
            if (!root.isJsonObject) throw BadNetlist("top level is not a JSON object")
            val modulesJson = root.asJsonObject.get("modules")
                ?: throw BadNetlist("missing \"modules\"")
            if (!modulesJson.isJsonObject) throw BadNetlist("\"modules\" is not an object")
            val modules = LinkedHashMap<String, YosysModule>()
            val raw = LinkedHashMap<String, JsonObject>()
            for ((name, m) in modulesJson.asJsonObject.entrySet()) {
                val obj = obj(m, "module $name")
                modules[name] = module(name, obj)
                raw[name] = obj
            }
            YosysParseResult.Ok(YosysNetlist(modules, raw))
        } catch (e: BadNetlist) {
            YosysParseResult.Error(e.message ?: "bad netlist")
        } catch (e: JsonParseException) {
            YosysParseResult.Error("not valid JSON: ${e.message}")
        } catch (e: RuntimeException) {
            // Gson accessors throw IllegalState/ClassCast/NumberFormat/UnsupportedOperation on wrong types.
            YosysParseResult.Error("unexpected JSON shape: ${e.message}")
        }
    }

    private fun obj(e: JsonElement?, what: String): JsonObject {
        if (e == null || !e.isJsonObject) throw BadNetlist("$what is not an object")
        return e.asJsonObject
    }

    private fun module(name: String, m: JsonObject): YosysModule {
        val ports = ArrayList<YosysPort>()
        for ((pn, pj) in optObj(m, "ports", name).entrySet()) {
            val p = obj(pj, "port $pn of $name")
            ports += YosysPort(pn, str(p.get("direction"), "direction of port $pn"), bits(p.get("bits"), "bits of port $pn"))
        }
        val cells = ArrayList<YosysCell>()
        for ((cn, cj) in optObj(m, "cells", name).entrySet()) {
            val c = obj(cj, "cell $cn of $name")
            val conns = LinkedHashMap<String, List<YosysBit>>()
            for ((k, v) in optObj(c, "connections", "cell $cn").entrySet()) conns[k] = bits(v, "connection $k of $cn")
            cells += YosysCell(
                name = cn,
                type = str(c.get("type"), "type of cell $cn"),
                hideName = flag(c.get("hide_name")),
                parameters = strMap(optObj(c, "parameters", "cell $cn")),
                attributes = strMap(optObj(c, "attributes", "cell $cn")),
                portDirections = strMap(optObj(c, "port_directions", "cell $cn")),
                connections = conns,
            )
        }
        val netnames = ArrayList<YosysNetname>()
        for ((nn, nj) in optObj(m, "netnames", name).entrySet()) {
            val n = obj(nj, "netname $nn of $name")
            netnames += YosysNetname(
                name = nn,
                bits = bits(n.get("bits"), "bits of netname $nn"),
                hideName = flag(n.get("hide_name")),
                offset = n.get("offset")?.let { intOf(it, "offset of netname $nn") } ?: 0,
                upto = flag(n.get("upto")),
                src = optObj(n, "attributes", "netname $nn").get("src")?.let { prim(it, "src of netname $nn") },
            )
        }
        return YosysModule(name, strMap(optObj(m, "attributes", name)), ports, cells, netnames)
    }

    private fun optObj(parent: JsonObject, key: String, what: String): JsonObject {
        val e = parent.get(key) ?: return JsonObject()
        if (!e.isJsonObject) throw BadNetlist("\"$key\" of $what is not an object")
        return e.asJsonObject
    }

    private fun prim(e: JsonElement, what: String): String {
        if (!e.isJsonPrimitive) throw BadNetlist("$what is not a string or number")
        return e.asString
    }

    private fun str(e: JsonElement?, what: String): String {
        if (e == null || !e.isJsonPrimitive || !e.asJsonPrimitive.isString) throw BadNetlist("$what is not a string")
        return e.asString
    }

    private fun intOf(e: JsonElement, what: String): Int {
        if (!e.isJsonPrimitive || !e.asJsonPrimitive.isNumber) throw BadNetlist("$what is not a number")
        return e.asInt
    }

    private fun flag(e: JsonElement?): Boolean {
        if (e == null || !e.isJsonPrimitive) return false
        val p = e.asJsonPrimitive
        return if (p.isNumber) p.asInt != 0 else p.isBoolean && p.asBoolean
    }

    private fun strMap(o: JsonObject): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for ((k, v) in o.entrySet()) if (v.isJsonPrimitive) out[k] = v.asString
        return out
    }

    private fun bits(e: JsonElement?, what: String): List<YosysBit> {
        if (e == null || !e.isJsonArray) throw BadNetlist("$what is not an array")
        return e.asJsonArray.map { b ->
            if (!b.isJsonPrimitive) throw BadNetlist("$what has a non-scalar bit")
            val p = b.asJsonPrimitive
            when {
                p.isNumber -> YosysBit.Net(p.asInt)
                p.isString && p.asString.length == 1 && p.asString[0] in "01xz" -> YosysBit.Const(p.asString[0])
                else -> throw BadNetlist("$what has an invalid bit: ${p.asString}")
            }
        }
    }
}
