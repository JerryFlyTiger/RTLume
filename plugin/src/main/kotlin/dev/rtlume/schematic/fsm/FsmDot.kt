package dev.rtlume.schematic.fsm

import dev.rtlume.schematic.DotGraph
import dev.rtlume.schematic.DotNodeInfo
import dev.rtlume.schematic.DotNodeKind
import dev.rtlume.schematic.DotPalette
import dev.rtlume.schematic.DotText

/** State diagram of one [FsmMachine] as dot text (PLAN.md M23 D3, D5). Node ids are `s<index>`. */
object FsmDot {

    private const val FONT = "\"Helvetica\""

    /** Largest control-input width for which a merged edge is checked for covering every input combination. */
    private const val MAX_EXHAUSTIVE_WIDTH = 12

    fun generate(machine: FsmMachine, palette: DotPalette): DotGraph {
        val sb = StringBuilder()
        val nodes = LinkedHashMap<String, DotNodeInfo>()
        sb.append("digraph fsm {\n")
        sb.append("  graph [rankdir=LR, bgcolor=").append(color(palette.background))
            .append(", fontname=").append(FONT).append(", fontsize=10];\n")
        sb.append("  node [shape=ellipse, style=filled, fillcolor=").append(color(palette.nodeFill))
            .append(", color=").append(color(palette.nodeBorder))
            .append(", fontcolor=").append(color(palette.foreground))
            .append(", fontname=").append(FONT).append(", fontsize=10];\n")
        sb.append("  edge [color=").append(color(palette.edge))
            .append(", fontcolor=").append(color(palette.foreground))
            .append(", fontname=").append(FONT).append(", fontsize=10];\n")

        val reset = machine.states.firstOrNull { it.isReset }
        if (reset != null) {
            sb.append("  rtl_start [shape=point, style=invis, width=0.01, label=\"\"];\n")
        }

        for (s in machine.states) {
            val id = "s${s.index}"
            nodes[id] = DotNodeInfo(id, s.name, machine.src, DotNodeKind.STATE)
            sb.append("  ").append(id).append(" [label=").append(DotText.quoted(s.name))
            if (s.isReset) {
                sb.append(", peripheries=2, color=").append(color(palette.accent))
            }
            sb.append(", rtl_name=").append(DotText.quoted(s.name))
            if (machine.src != null) sb.append(", rtl_src=").append(DotText.quoted(machine.src))
            sb.append("];\n")
        }

        if (reset != null) {
            sb.append("  rtl_start -> s").append(reset.index)
                .append(" [color=").append(color(palette.accent))
            // A reset state yosys only guessed from the mux tree: dashed instead of solid.
            if (machine.resetIsGuessed) sb.append(", style=dashed")
            sb.append("];\n")
        }

        val grouped = machine.transitions.groupBy { it.from to it.to }
            .toSortedMap(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
        for ((pair, rows) in grouped) {
            val label = if (coversAll(rows)) "" else rows.joinToString("\n") { condition(it, machine.ctrlInNames) }
            sb.append("  s").append(pair.first).append(" -> s").append(pair.second)
                .append(" [label=").append(DotText.quoted(label)).append("];\n")
        }
        sb.append("}\n")
        return DotGraph(sb.toString(), nodes)
    }

    /**
     * True when the rows together match every combination of the control inputs, so the edge is
     * unconditional. Only decided for widths up to [MAX_EXHAUSTIVE_WIDTH]; wider means false.
     */
    private fun coversAll(rows: List<FsmTransition>): Boolean {
        val width = rows.maxOf { it.ctrlIn.length }
        if (width > MAX_EXHAUSTIVE_WIDTH || rows.any { it.ctrlIn.length != width }) return false
        return (0 until (1 shl width)).all { v ->
            rows.any { r ->
                r.ctrlIn.indices.all { i ->
                    val c = r.ctrlIn[i]
                    c == '-' || (c == '1') == ((v shr i) and 1 == 1)
                }
            }
        }
    }

    /** `sig & !other` for the non-don't-care bits; empty when every bit is a don't care. */
    fun condition(t: FsmTransition, names: List<String>): String =
        t.ctrlIn.mapIndexedNotNull { i, c ->
            val n = names.getOrNull(i) ?: "?$i"
            when (c) {
                '1' -> n
                '0' -> "!$n"
                else -> null
            }
        }.joinToString(" & ")

    private fun color(rgb: String): String = DotText.quoted(rgb)
}
