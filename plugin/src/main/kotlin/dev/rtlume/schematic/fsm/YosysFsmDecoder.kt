package dev.rtlume.schematic.fsm

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.math.BigInteger

/** One FSM state. [encoding] is the state code, MSB on the left, as yosys prints it. */
data class FsmState(
    val index: Int,
    val encoding: String,
    val name: String,
    val isReset: Boolean,
)

/**
 * One row of the transition table. [ctrlIn] has one char per control input in
 * signal order (position 0 is `FsmMachine.ctrlInNames[0]`): '0', '1' or '-'
 * (don't care; yosys `x` is folded into '-').
 */
data class FsmTransition(
    val from: Int,
    val to: Int,
    val ctrlIn: String,
)

data class FsmMachine(
    val cellName: String,
    val name: String,
    val src: String?,
    val states: List<FsmState>,
    val transitions: List<FsmTransition>,
    val ctrlInNames: List<String>,
    /** Name of the asynchronous reset signal when `ARST` is wired to a net, else null. */
    val asyncReset: String?,
    /** Polarity of [asyncReset] (`ARST_POLARITY`): true = active high. Null when there is no async reset or the parameter is absent. */
    val asyncResetActiveHigh: Boolean? = null,
    /**
     * True when a state is marked as the reset state but [asyncReset] is null. In that case yosys
     * found the reset state by looking at the mux tree ("guessed from mux tree") and the JSON
     * cannot tell a real synchronous reset from a coincidence, so the diagram marks it as a guess.
     */
    val resetIsGuessed: Boolean = false,
)

sealed class FsmDecodeResult {
    abstract val cellName: String

    data class Ok(val machine: FsmMachine) : FsmDecodeResult() {
        override val cellName: String get() = machine.cellName
    }

    data class Error(override val cellName: String, val message: String) : FsmDecodeResult()
}

/**
 * Decodes the `$fsm` cells of one `write_json` module (`modules.<name>`) into
 * [FsmMachine]s (PLAN.md M23 D5). Bad input yields [FsmDecodeResult.Error] for
 * that cell only; nothing here throws (state and transition counts are capped before any list is built).
 */
object YosysFsmDecoder {

    private class Bad(message: String) : Exception(message)

    /** Guard against absurd `STATE_NUM` before any table is sliced. */
    private const val MAX_STATES = 4096

    /** Guard against absurd `TRANS_NUM` before the transition list is built. */
    private const val MAX_TRANSITIONS = 65536

    fun decode(module: JsonObject): List<FsmDecodeResult> {
        val cells = (module.get("cells") as? JsonObject) ?: return emptyList()
        val nets by lazy { BitNames.build(module) }
        val out = ArrayList<FsmDecodeResult>()
        for ((cellName, cell) in cells.entrySet()) {
            val obj = cell as? JsonObject ?: continue
            if ((obj.get("type") as? JsonPrimitive)?.takeIf { it.isString }?.asString != "\$fsm") continue
            out += try {
                FsmDecodeResult.Ok(decodeCell(cellName, obj, nets))
            } catch (e: Bad) {
                FsmDecodeResult.Error(cellName, e.message ?: "bad \$fsm cell")
            } catch (e: RuntimeException) {
                FsmDecodeResult.Error(cellName, "malformed \$fsm cell: ${e.javaClass.simpleName}")
            }
        }
        return out
    }

    private fun decodeCell(cellName: String, cell: JsonObject, nets: BitNames): FsmMachine {
        val params = cell.get("parameters") as? JsonObject ?: throw Bad("missing parameters")
        val attrs = cell.get("attributes") as? JsonObject
        val conns = cell.get("connections") as? JsonObject ?: throw Bad("missing connections")

        val stateBits = intParam(params, "STATE_BITS")
        val stateNum = intParam(params, "STATE_NUM")
        val stateLog2 = intParam(params, "STATE_NUM_LOG2")
        val ctrlInWidth = intParam(params, "CTRL_IN_WIDTH")
        val ctrlOutWidth = intParam(params, "CTRL_OUT_WIDTH")
        val transNum = intParam(params, "TRANS_NUM")
        if (stateNum <= 0) throw Bad("STATE_NUM must be positive")
        if (stateNum > MAX_STATES) throw Bad("STATE_NUM $stateNum is too large (limit $MAX_STATES)")
        if (stateBits <= 0) throw Bad("STATE_BITS must be positive")
        if (stateLog2 < 0 || ctrlInWidth < 0 || ctrlOutWidth < 0 || transNum < 0) {
            throw Bad("negative size parameter")
        }
        if (transNum > MAX_TRANSITIONS) throw Bad("TRANS_NUM $transNum is too large (limit $MAX_TRANSITIONS)")
        // STATE_NUM_LOG2 must be able to index every state. Only compare when the shift cannot wrap
        // (`1 shl 31` is negative, `1 shl 32` is 1); an index that wide covers any STATE_NUM anyway.
        if (stateLog2 < 31 && stateNum > (1 shl stateLog2)) {
            throw Bad("STATE_NUM_LOG2 $stateLog2 cannot index $stateNum states")
        }
        // yosys writes all ones (reset_state -1) when no reset state was found; out of range means the same.
        val stateRstBig = bigParam(params, "STATE_RST")
        val stateRst = if (stateRstBig.signum() >= 0 && stateRstBig < BigInteger.valueOf(stateNum.toLong())) stateRstBig.toInt() else -1

        val stateTable = bitsParam(params, "STATE_TABLE", stateNum.toLong() * stateBits)
        val entryWidth = ctrlInWidth.toLong() + 2L * stateLog2 + ctrlOutWidth
        val transTable = bitsParam(params, "TRANS_TABLE", transNum.toLong() * entryWidth)

        // Vectors are MSB-left strings, so LSB-first slice i is the substring ending i*width from the right.
        val states = (0 until stateNum).map { i ->
            val code = slice(stateTable, i, stateBits)
            val name = (attrs?.get("enum_value_$code") as? JsonPrimitive)?.takeIf { it.isString }?.asString
                ?.removePrefix("\\")
                ?: "$stateBits'b$code"
            FsmState(i, code, name, i == stateRst)
        }

        val w = entryWidth.toInt()
        val transitions = (0 until transNum).map { i ->
            val e = slice(transTable, i, w)
            // Left to right: state_in, ctrl_in, state_out, ctrl_out.
            val stateIn = stateIndex(e.substring(0, stateLog2), stateNum, i)
            val ctrl = e.substring(stateLog2, stateLog2 + ctrlInWidth)
            val stateOut = stateIndex(e.substring(stateLog2 + ctrlInWidth, 2 * stateLog2 + ctrlInWidth), stateNum, i)
            FsmTransition(stateIn, stateOut, ctrl.reversed().map { if (it == '0' || it == '1') it else '-' }.joinToString(""))
        }

        // With no control inputs yosys 0.70 writes `[]`; other versions may leave the key out.
        val ctrlIn = (conns.get("CTRL_IN") as? JsonArray)
            ?: if (ctrlInWidth == 0) JsonArray() else throw Bad("missing CTRL_IN connection")
        if (ctrlIn.size() != ctrlInWidth) throw Bad("CTRL_IN has ${ctrlIn.size()} bits, CTRL_IN_WIDTH is $ctrlInWidth")
        val names = ctrlIn.map { nets.nameOf(it) }

        val arst = (conns.get("ARST") as? JsonArray)?.firstOrNull()
        val asyncReset = if (arst != null && arst.isJsonPrimitive && arst.asJsonPrimitive.isNumber) nets.nameOf(arst) else null

        val polarity = if (asyncReset == null) null else optionalBigParam(params, "ARST_POLARITY")?.let { it.signum() != 0 }

        val rawName = (params.get("NAME") as? JsonPrimitive)?.takeIf { it.isString }?.asString
        val src = (attrs?.get("src") as? JsonPrimitive)?.takeIf { it.isString }?.asString
        return FsmMachine(
            cellName = cellName,
            name = rawName?.removePrefix("\\") ?: cellName,
            src = src,
            states = states,
            transitions = transitions,
            ctrlInNames = names,
            asyncReset = asyncReset,
            asyncResetActiveHigh = polarity,
            resetIsGuessed = states.any { it.isReset } && asyncReset == null,
        )
    }

    private fun slice(msbLeft: String, index: Int, width: Int): String {
        val end = msbLeft.length - index * width
        return msbLeft.substring(end - width, end)
    }

    private fun stateIndex(bits: String, stateNum: Int, row: Int): Int {
        if (bits.any { it != '0' && it != '1' }) throw Bad("TRANS_TABLE row $row has a non-binary state index '$bits'")
        val v = if (bits.isEmpty()) BigInteger.ZERO else BigInteger(bits, 2)
        if (v >= BigInteger.valueOf(stateNum.toLong())) throw Bad("TRANS_TABLE row $row refers to state $v, only $stateNum states")
        return v.toInt()
    }

    /** yosys writes parameters as MSB-left binary strings; other versions may write JSON integers. */
    private fun intParam(params: JsonObject, key: String): Int {
        val big = bigParam(params, key)
        if (big.bitLength() > 30) throw Bad("parameter $key is too large")
        return big.toInt()
    }

    private fun bigParam(params: JsonObject, key: String): BigInteger {
        val p = params.get(key) as? JsonPrimitive ?: throw Bad("missing parameter $key")
        return bigValue(p) ?: throw Bad("parameter $key is not an integer")
    }

    /** Null when the parameter is absent or not an integer. */
    private fun optionalBigParam(params: JsonObject, key: String): BigInteger? =
        (params.get(key) as? JsonPrimitive)?.let { bigValue(it) }

    private fun bigValue(p: JsonPrimitive): BigInteger? = when {
        p.isNumber -> runCatching { p.asBigInteger }.getOrNull()
        p.isString -> p.asString.takeIf { it.isNotEmpty() && it.all { c -> c == '0' || c == '1' } }?.let { BigInteger(it, 2) }
        else -> null
    }

    private fun bitsParam(params: JsonObject, key: String, width: Long): String {
        val p = params.get(key) as? JsonPrimitive ?: throw Bad("missing parameter $key")
        if (width > 1_000_000L) throw Bad("parameter $key is too wide")
        val n = width.toInt()
        if (p.isNumber) {
            val big = runCatching { p.asBigInteger }.getOrNull()?.takeIf { it.signum() >= 0 }
                ?: throw Bad("parameter $key is not a non-negative integer")
            val s = if (n == 0) "" else big.toString(2)
            if (s.length > n && big.signum() != 0) throw Bad("parameter $key does not fit in $n bits")
            return if (n == 0) "" else s.padStart(n, '0')
        }
        if (!p.isString) throw Bad("parameter $key is not a bit string")
        val s = p.asString
        if (s.any { it != '0' && it != '1' && it != '-' && it != 'x' && it != 'X' }) throw Bad("parameter $key has non-bit characters")
        if (s.length != n) throw Bad("parameter $key has ${s.length} bits, expected $n")
        return s
    }

    /** Maps a `write_json` bit id to a readable signal name. */
    private class BitNames private constructor(private val byBit: Map<Int, String>) {

        fun nameOf(bit: JsonElement): String {
            if (!bit.isJsonPrimitive) throw Bad("unexpected connection bit")
            val p = bit.asJsonPrimitive
            if (p.isString) return p.asString
            val id = runCatching { p.asInt }.getOrNull() ?: throw Bad("unexpected connection bit")
            return byBit[id] ?: "?$id"
        }

        companion object {
            /**
             * Name of a bit: among the visible nets that contain it, one named like a port of this module,
             * else the one with the fewest bits, else the first in JSON order. Hidden nets only fill bits
             * that no visible net covers.
             */
            fun build(module: JsonObject): BitNames {
                val netnames = module.get("netnames") as? JsonObject
                val ports = (module.get("ports") as? JsonObject)?.keySet().orEmpty()
                class Pick(val label: String, val isPort: Boolean, val width: Int)
                val visible = HashMap<Int, Pick>()
                val hiddenMap = HashMap<Int, String>()
                for ((name, el) in netnames?.entrySet().orEmpty()) {
                    val net = el as? JsonObject ?: continue
                    val bits = net.get("bits") as? JsonArray ?: continue
                    val hidden = (net.get("hide_name") as? JsonPrimitive)?.let { runCatching { it.asInt }.getOrNull() } == 1
                    val offset = (net.get("offset") as? JsonPrimitive)?.let { runCatching { it.asInt }.getOrNull() } ?: 0
                    val upto = (net.get("upto") as? JsonPrimitive)?.let { runCatching { it.asInt }.getOrNull() } == 1
                    bits.forEachIndexed { i, b ->
                        val id = (b as? JsonPrimitive)?.takeIf { it.isNumber }?.let { runCatching { it.asInt }.getOrNull() }
                            ?: return@forEachIndexed
                        val label = if (bits.size() == 1) {
                            name
                        } else {
                            "$name[${if (upto) offset + (bits.size() - 1 - i) else offset + i}]"
                        }
                        if (hidden) {
                            hiddenMap.putIfAbsent(id, label)
                        } else {
                            val cand = Pick(label, name in ports, bits.size())
                            val cur = visible[id]
                            val better = cur == null ||
                                (cand.isPort && !cur.isPort) ||
                                (cand.isPort == cur.isPort && cand.width < cur.width)
                            if (better) visible[id] = cand
                        }
                    }
                }
                val map = HashMap<Int, String>()
                for ((id, pick) in visible) map[id] = pick.label
                for ((id, label) in hiddenMap) map.putIfAbsent(id, label)
                return BitNames(map)
            }
        }
    }
}
