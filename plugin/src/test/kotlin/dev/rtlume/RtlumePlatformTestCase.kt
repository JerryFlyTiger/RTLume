package dev.rtlume

import com.intellij.openapi.application.AccessToken
import com.intellij.testFramework.fixtures.BasePlatformTestCase

/**
 * Common base for our light-fixture platform tests. See
 * [installUltimateObfuscationWorkaround] for why every test built on this
 * needs the error-processor workaround.
 */
abstract class RtlumePlatformTestCase : BasePlatformTestCase() {

    private var errorProcessorToken: AccessToken? = null

    override fun setUp() {
        errorProcessorToken = installUltimateObfuscationWorkaround()
        super.setUp()
    }

    override fun tearDown() {
        // UsefulTestCase.tearDown() nulls our non-final reference fields (clearFields),
        // so read the token before calling it or finish() never runs.
        val token = errorProcessorToken
        errorProcessorToken = null
        try {
            super.tearDown()
        } finally {
            token?.finish()
        }
    }
}
