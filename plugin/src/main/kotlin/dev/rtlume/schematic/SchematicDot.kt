package dev.rtlume.schematic

import java.math.BigInteger

sealed interface SchematicResult {
    data class Ok(val graph: DotGraph, val notes: List<String> = emptyList()) : SchematicResult
    data class TooLarge(val cellCount: Int) : SchematicResult
}

/**
 * Turns one yosys module into dot text (PLAN.md M23 D3/D4). Node ids are
 * `n0, n1, ...`: module ports first, then cells, then constant nodes in the
 * order the edges create them. Output depends only on the input's JSON order.
 */
object SchematicDot {

    const val DEFAULT_MAX_CELLS = 1000

    /**
     * [fallback]: a guess (unknown-direction pin or instance inout pin) used only when nothing else drives the net;
     * its edges are dashed. [unknownPin]: the guess is an unknown-direction pin, not an inout one.
     */
    private data class Driver(val node: String, val port: String?, val fallback: Boolean = false, val unknownPin: Boolean = false)

    /**
     * [unknown]: the cell has no direction for this pin (yosys found no definition of the cell type).
     * [inout]: the cell declares the pin `inout`.
     */
    private class CellPort(
        val name: String, val isOutput: Boolean, val recordId: String, val unknown: Boolean, val inout: Boolean = false,
    )

    private class NetnameIndex(val netname: YosysNetname) {
        /** net id -> first position inside [YosysNetname.bits]. */
        val position = HashMap<Int, Int>().also { m ->
            netname.bits.forEachIndexed { i, b -> if (b is YosysBit.Net) m.putIfAbsent(b.id, i) }
        }
    }

    fun generate(module: YosysModule, palette: DotPalette, maxCells: Int = DEFAULT_MAX_CELLS): SchematicResult {
        if (module.cells.size > maxCells) return SchematicResult.TooLarge(module.cells.size)
        val b = Builder(module, palette)
        val graph = b.build()
        return SchematicResult.Ok(graph, b.notes)
    }

    private class Builder(val module: YosysModule, val pal: DotPalette) {
        val nodes = LinkedHashMap<String, DotNodeInfo>()
        val notes = ArrayList<String>()
        val nodeText = StringBuilder()
        val edgeText = StringBuilder()
        var nextId = 0
        val drivers = HashMap<Int, Driver>()
        val portSrc: Map<String, String?> = module.netnames.associate { it.name to it.src }
        val portNames: Set<String> = module.ports.mapTo(HashSet()) { it.name }

        // net id -> non-hidden netnames containing it, in JSON order
        val netnamesByBit = HashMap<Int, MutableList<NetnameIndex>>().also { map ->
            for (nn in module.netnames) {
                if (nn.hideName) continue
                val idx = NetnameIndex(nn)
                for (id in idx.position.keys) map.getOrPut(id) { ArrayList() }.add(idx)
            }
        }

        fun newId() = "n${nextId++}"

        fun register(id: String, name: String, src: String?, kind: DotNodeKind, type: String? = null): String {
            nodes[id] = DotNodeInfo(id, name, src, kind, type)
            return id
        }

        fun attrs(name: String, src: String?): String =
            "rtl_name=${DotText.quoted(name)}" + (if (src != null) ", rtl_src=${DotText.quoted(src)}" else "")

        fun build(): DotGraph {
            val portIds = module.ports.map { newId() }
            val cellIds = module.cells.map { newId() }
            val layouts = module.cells.map { layout(it) }

            // drivers: module inputs/inouts first, then cell outputs
            module.ports.forEachIndexed { i, p ->
                if (p.direction == "input" || p.direction == "inout") {
                    for (b in p.bits) if (b is YosysBit.Net) drivers.putIfAbsent(b.id, Driver(portIds[i], null))
                }
            }
            module.cells.forEachIndexed { i, c ->
                for (cp in layouts[i]) {
                    if (!cp.isOutput) continue
                    for (b in c.connections[cp.name].orEmpty()) {
                        if (b is YosysBit.Net) drivers.putIfAbsent(b.id, Driver(cellIds[i], cp.recordId))
                    }
                }
            }
            // pins without a known direction, and instance inout pins, only drive nets nothing else drives
            module.cells.forEachIndexed { i, c ->
                for (cp in layouts[i]) {
                    if (!cp.unknown && !cp.inout) continue
                    for (b in c.connections[cp.name].orEmpty()) {
                        if (b is YosysBit.Net) {
                            drivers.putIfAbsent(b.id, Driver(cellIds[i], cp.recordId, fallback = true, unknownPin = cp.unknown))
                        }
                    }
                }
            }

            val sources = StringBuilder()
            val sinks = StringBuilder()
            module.ports.forEachIndexed { i, p ->
                val id = register(portIds[i], p.name, portSrc[p.name], DotNodeKind.PORT)
                val nn = module.netnames.firstOrNull { it.name == p.name }
                val w = p.bits.size
                val label = if (w > 1) "${p.name}[${rangeIndex(nn, w, w - 1)}:${rangeIndex(nn, w, 0)}]" else p.name
                nodeText.append("  $id [shape=box, style=filled, fillcolor=${DotText.quoted(pal.portFill)}, label=${DotText.quoted(label)}, ")
                    .append(attrs(p.name, portSrc[p.name])).append("];\n")
                when (p.direction) {
                    "input" -> sources.append("$id; ")
                    "output" -> sinks.append("$id; ")
                }
            }
            module.cells.forEachIndexed { i, c ->
                val instance = isInstance(c.type)
                val id = register(cellIds[i], c.name, c.src, if (instance) DotNodeKind.INSTANCE else DotNodeKind.CELL, c.type)
                if (layouts[i].any { it.unknown }) notes += "${c.name} (${prettyType(c.type)}): port directions unknown"
                if (layouts[i].any { it.inout }) notes += "${c.name} (${prettyType(c.type)}): inout pins may be drawn as drivers"
                val internal = c.name.startsWith("$") || c.hideName
                val title = if (internal) prettyType(c.type) else c.name + "\n" + prettyType(c.type)
                val left = layouts[i].filter { !it.isOutput }.map { "<${it.recordId}>" + DotText.recordField(it.name + (if (it.unknown) "?" else "")) }
                val right = layouts[i].filter { it.isOutput }.map { "<${it.recordId}>" + DotText.recordField(it.name) }
                val parts = ArrayList<String>()
                if (left.isNotEmpty()) parts += "{" + left.joinToString("|") + "}"
                parts += DotText.recordField(title)
                if (right.isNotEmpty()) parts += "{" + right.joinToString("|") + "}"
                val label = DotText.quotedRaw("{" + parts.joinToString("|") + "}")
                val style = if (instance) "\"rounded,filled\"" else "filled"
                nodeText.append("  $id [shape=record, style=$style, label=$label, ")
                    .append(attrs(c.name, c.src)).append("];\n")
            }

            // edges, one per (sink port, driver)
            module.cells.forEachIndexed { i, c ->
                for (cp in layouts[i]) {
                    if (cp.isOutput) continue
                    connect(c.connections[cp.name].orEmpty(), cellIds[i], cp.recordId, c.src, cp.unknown)
                }
            }
            module.ports.forEachIndexed { i, p ->
                if (p.direction == "output") connect(p.bits, portIds[i], null, portSrc[p.name], false)
            }

            val sb = StringBuilder()
            sb.append("digraph ${DotText.quoted(module.name)} {\n")
            sb.append("  graph [rankdir=LR, bgcolor=${DotText.quoted(pal.background)}, fontname=\"Helvetica\", fontsize=10, pad=0.2];\n")
            sb.append("  node [fontname=\"Helvetica\", fontsize=10, color=${DotText.quoted(pal.nodeBorder)}, fontcolor=${DotText.quoted(pal.foreground)}, ")
                .append("style=filled, fillcolor=${DotText.quoted(pal.nodeFill)}];\n")
            sb.append("  edge [fontname=\"Helvetica\", fontsize=10, color=${DotText.quoted(pal.edge)}, fontcolor=${DotText.quoted(pal.foreground)}];\n")
            sb.append(nodeText)
            if (sources.isNotEmpty()) sb.append("  { rank=source; $sources}\n")
            if (sinks.isNotEmpty()) sb.append("  { rank=sink; $sinks}\n")
            sb.append(edgeText)
            sb.append("}\n")
            return DotGraph(sb.toString(), nodes)
        }

        /** Inputs and inouts form the left column, outputs the right one; ids `p0..` follow that order. */
        fun layout(c: YosysCell): List<CellPort> {
            val names = LinkedHashSet<String>().also { it.addAll(c.portDirections.keys); it.addAll(c.connections.keys) }
            val ins = names.filter { c.portDirections[it] != "output" }
            val outs = names.filter { c.portDirections[it] == "output" }
            var n = 0
            return ins.map { CellPort(it, false, "p${n++}", it !in c.portDirections, c.portDirections[it] == "inout") } +
                outs.map { CellPort(it, true, "p${n++}", false) }
        }

        fun connect(bits: List<YosysBit>, sinkNode: String, sinkPort: String?, sinkSrc: String?, sinkUnknown: Boolean) {
            val groups = LinkedHashMap<Driver, MutableList<Int>>()
            val consts = ArrayList<Char>()
            for (b in bits) when (b) {
                is YosysBit.Net -> drivers[b.id]?.let { groups.getOrPut(it) { ArrayList() }.add(b.id) }
                is YosysBit.Const -> consts += b.value
            }
            val head = if (sinkPort != null) "$sinkNode:$sinkPort" else sinkNode
            for ((d, ids) in groups) {
                if (d.fallback && d.node == sinkNode) continue // a guessed driver is not its own cell's driver
                val tail = if (d.port != null) "${d.node}:${d.port}" else d.node
                edge(tail, head, label(ids), ids.size > 1, d.fallback || sinkUnknown, d.unknownPin && sinkUnknown)
            }
            if (consts.isNotEmpty()) {
                val text = "${consts.size}'b" + consts.reversed().joinToString("")
                val id = register(newId(), text, sinkSrc, DotNodeKind.CONST)
                nodeText.append("  $id [shape=box, style=filled, fillcolor=${DotText.quoted(pal.constFill)}, label=${DotText.quoted(text)}, ")
                    .append("height=0.2, ").append(attrs(text, sinkSrc)).append("];\n")
                edge(id, head, null, consts.size > 1, sinkUnknown)
            }
        }

        fun edge(tail: String, head: String, label: String?, wide: Boolean, dashed: Boolean, noArrow: Boolean = false) {
            edgeText.append("  $tail -> $head")
            val a = ArrayList<String>()
            if (label != null) a += "label=${DotText.quoted(label)}"
            if (wide) a += "penwidth=2"
            if (dashed) a += "style=dashed"
            if (noArrow) a += "dir=none"
            if (a.isNotEmpty()) edgeText.append(" [").append(a.joinToString(", ")).append("]")
            edgeText.append(";\n")
        }

        /**
         * Display name for a group of bits, with the index range it covers. Among the non-hidden
         * netnames holding every bit: one named like a module port, else the fewest bits, else JSON order.
         */
        fun label(ids: List<Int>): String? {
            val best = netnamesByBit[ids[0]].orEmpty()
                .filter { c -> ids.all { it in c.position } }
                .minWithOrNull(compareBy<NetnameIndex>({ if (it.netname.name in portNames) 0 else 1 }, { it.netname.bits.size }))
                ?: return null
            val nn = best.netname
            val width = nn.bits.size
            val pos = ids.map { best.position.getValue(it) }
            val contiguous = pos.zipWithNext().all { (a, b) -> b == a + 1 }
            val whole = pos.size == width && contiguous && pos[0] == 0
            return when {
                whole && width == 1 -> nn.name
                contiguous && pos.size == 1 -> "${nn.name}[${rangeIndex(nn, width, pos[0])}]"
                contiguous -> "${nn.name}[${rangeIndex(nn, width, pos.last())}:${rangeIndex(nn, width, pos.first())}]"
                else -> "${nn.name}[...]"
            }
        }
    }

    /** Declared index of bit position [p] in a [width]-bit vector; [nn] null means `[width-1:0]`. */
    private fun rangeIndex(nn: YosysNetname?, width: Int, p: Int): Int {
        val offset = nn?.offset ?: 0
        return if (nn != null && nn.upto) offset + width - 1 - p else offset + p
    }

    private fun isInstance(type: String) = !type.startsWith("$") || type.startsWith("\$paramod")

    private val SIZED = Regex("""(s?)(\d+)'([01]+)""")

    /**
     * Readable cell type: leading `\` dropped; `$paramod\leaf\W=s32'...100` becomes `leaf (W=4)`;
     * hashed `$paramod$<hash>\leaf` becomes `leaf`.
     */
    internal fun prettyType(type: String): String {
        if (!type.startsWith("\$paramod")) return type.removePrefix("\\")
        val rest = type.removePrefix("\$paramod")
        val pieces = (if (rest.startsWith("$")) rest.substringAfter('\\', "") else rest)
            .split('\\').filter { it.isNotEmpty() }
        if (pieces.isEmpty()) return type
        val params = pieces.drop(1).map { p ->
            val name = p.substringBefore('=')
            val value = p.substringAfter('=', "")
            if (value.isEmpty()) p else "$name=${decodeValue(value)}"
        }
        return if (params.isEmpty()) pieces[0] else "${pieces[0]} (${params.joinToString(", ")})"
    }

    private fun decodeValue(v: String): String {
        val m = SIZED.matchEntire(v) ?: return v
        val width = m.groupValues[2].toIntOrNull() ?: return v // absurd width: show the text as is
        val bits = m.groupValues[3]
        var n = BigInteger(bits, 2)
        if (m.groupValues[1] == "s" && bits.length == width && bits[0] == '1') {
            n = n.subtract(BigInteger.ONE.shiftLeft(bits.length))
        }
        return n.toString()
    }
}
