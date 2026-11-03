package dev.rtlume.run.cocotb

/**
 * Finds where a cocotb test is defined (PLAN.md M22). Text scanning only: the
 * standalone IDE has no Python PSI.
 */
object RtlumeCocotbTestLocations {
    /**
     * 0-based line of the last `def <testName>(` or `async def <testName>(` in
     * [fileText], null when there is none. A parametrized test name (`func/arg=1.5`) is cut at
     * the first `/`: the `def` is of the function. Limits: a `def` inside a comment or
     * a string is matched too, and so is a method of a class or a nested
     * function with the same name (the last one wins, as in Python where a later definition replaces an
     * earlier one; a method or nested function defined after the test also wins).
     */
    fun findDefLine(fileText: CharSequence, testName: String): Int? {
        val def = testName.substringBefore('/')
        val pattern = Regex("""^\s*(?:async\s+)?def\s+${Regex.escape(def)}\s*\(""")
        var found: Int? = null
        var index = 0
        for (line in fileText.lineSequence()) {
            if (pattern.containsMatchIn(line)) found = index
            index++
        }
        return found
    }

    /**
     * Relative file paths (with `/`) a Python module name may live in:
     * `tests.test_dff` gives `tests/test_dff.py` and `tests/test_dff/__init__.py`.
     * Empty for a blank module and for a name that would leave the root (`..`, leading `/` or `.`).
     */
    fun candidatePaths(module: String): List<String> {
        if (module.isBlank() || module.startsWith("/") || module.startsWith(".") || module.contains("..")) {
            return emptyList()
        }
        val base = module.replace('.', '/')
        return listOf("$base.py", "$base/__init__.py")
    }
}
