package dev.rtlume.run.cocotb

import dev.rtlume.RtlumePlatformTestCase

/**
 * The cocotb run configuration builds its test tree with the platform's SMTRunner and
 * TestRunner classes. This only proves that these classes exist in the test sandbox and that
 * their names are spelled right. It does *not* guard the gradle `bundledModule` declarations:
 * the test classpath has both jars with or without them (2026-10-31 mutation: deleting the
 * declaration left this test green). It does not guard the `plugin.xml` declaration either.
 *
 * The guard for the gradle declaration is the compile of production code (M22-B2) that
 * imports these classes. The guard for `plugin.xml` is [RtlumePluginXmlDependenciesTest]
 * plus runIde.
 */
class RtlumeSmRunnerAvailabilityTest : RtlumePlatformTestCase() {

    fun testSmRunnerAndTestRunnerClassesAreLoadable() {
        for (name in listOf(
            "com.intellij.execution.testframework.sm.SMTestRunnerConnectionUtil",
            "com.intellij.execution.testframework.sm.runner.SMTRunnerConsoleProperties",
            "com.intellij.execution.testframework.sm.runner.OutputToGeneralTestEventsConverter",
            "com.intellij.execution.testframework.sm.FileUrlProvider",
            "com.intellij.execution.testframework.TestConsoleProperties",
            "com.intellij.execution.testframework.AbstractTestProxy",
        )) {
            // Throws ClassNotFoundException (test error) when missing.
            Class.forName(name)
        }
    }
}
