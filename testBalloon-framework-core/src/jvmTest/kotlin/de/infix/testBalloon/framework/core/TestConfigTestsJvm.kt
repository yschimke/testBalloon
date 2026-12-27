package de.infix.testBalloon.framework.core

import de.infix.testBalloon.framework.core.internal.FrameworkTestUtilities
import de.infix.testBalloon.framework.core.internal.TestFramework
import de.infix.testBalloon.framework.core.internal.assertMessageStartsWith
import de.infix.testBalloon.framework.core.internal.initializeTestFramework
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class TestConfigTestsJvm {
    @Test
    fun singleThreadedDispatcher() {
        FrameworkTestUtilities.runTestWithTestFramework {
            @OptIn(ExperimentalCoroutinesApi::class)
            withSingleThreadedDispatcher { defaultDispatcher ->
                val testSuite by testSuite(
                    qualifiedPropertyName = "testSuite",
                    testConfig = TestConfig.coroutineContext(defaultDispatcher)
                ) {
                }

                val defaultDispatcherThreadId = testPlatform.threadId()

                TestConfig.executeWrapped(testSuite) {
                    assertEquals(defaultDispatcherThreadId, testPlatform.threadId())
                }

                TestConfig.singleThreaded().executeWrapped(testSuite) {
                    assertNotEquals(defaultDispatcherThreadId, testPlatform.threadId())
                }
            }
        }
    }

    @Test
    fun mainDispatcherRunBlocking() = runBlocking {
        testMainDispatcher()
    }

    @Test
    fun mainDispatcherRunTest() = runTest {
        testMainDispatcher()
    }

    private suspend fun testMainDispatcher() {
        initializeTestFramework()
        try {
            val testSuite by testSuite(qualifiedPropertyName = "testSuite") {}

            // Using the platform's main dispatcher.
            val platformMainThreadId = withContext(Dispatchers.Main) { testPlatform.threadId() }

            @OptIn(ExperimentalCoroutinesApi::class)
            withSingleThreadedDispatcher { alternativeMainDispatcher ->
                val alternativeMainThreadId = withContext(alternativeMainDispatcher) { testPlatform.threadId() }

                // Sanity check
                assertNotEquals(platformMainThreadId, alternativeMainThreadId)

                // Default: on original main dispatcher
                TestConfig.executeWrapped(testSuite) {
                    withContext(Dispatchers.Main) {
                        assertEquals(platformMainThreadId, testPlatform.threadId())
                    }
                }

                // Configuration: on explicit alternative main dispatcher
                TestConfig.mainDispatcher(alternativeMainDispatcher).executeWrapped(testSuite) {
                    withContext(Dispatchers.Main) {
                        assertEquals(alternativeMainThreadId, testPlatform.threadId())
                    }
                }

                // Configuration: on default alternative main dispatcher
                TestConfig.mainDispatcher().executeWrapped(testSuite) {
                    withContext(Dispatchers.Main) {
                        assertNotEquals(platformMainThreadId, testPlatform.threadId())
                        assertNotEquals(alternativeMainThreadId, testPlatform.threadId())
                    }
                }

                // Finally: back to original main dispatcher
                withContext(Dispatchers.Main) {
                    assertEquals(platformMainThreadId, testPlatform.threadId())
                }
            }
        } finally {
            // Reset global state for another round of test framework initialization.
            TestFramework.resetState()
        }
    }

    @Test
    fun mainDispatcherNested() {
        FrameworkTestUtilities.runTestWithTestFramework {
            val testSuite by testSuite(qualifiedPropertyName = "testSuite") {}

            suspend fun mainThreadId() = withContext(Dispatchers.Main) { testPlatform.threadId() }

            @OptIn(ExperimentalCoroutinesApi::class)
            withSingleThreadedDispatcher { outerDispatcher ->
                val originalThreadId = mainThreadId()
                val outerThreadId = withContext(outerDispatcher) { testPlatform.threadId() }

                TestConfig.mainDispatcher(outerDispatcher).executeWrapped(testSuite) {
                    TestConfig.mainDispatcher().executeWrapped(testSuite) {
                        val innerThreadId = mainThreadId()
                        assertNotEquals(outerThreadId, innerThreadId)

                        assertFailsWith<IllegalStateException> {
                            withMainDispatcher(outerDispatcher) {
                                assertEquals(outerThreadId, mainThreadId())
                                error("innermost")
                            }
                        }.assertMessageStartsWith("innermost")
                        assertEquals(innerThreadId, mainThreadId())
                    }
                    assertEquals(outerThreadId, mainThreadId())
                }
                assertEquals(originalThreadId, mainThreadId())
            }
        }
    }

    @Test
    fun mainDispatcherSetConcurrently() {
        suspend fun assertConcurrentInvocationFails() = coroutineScope {
            val otherInvocationMayComplete = CompletableDeferred<Unit>()
            launch(start = CoroutineStart.UNDISPATCHED) {
                withMainDispatcher(Dispatchers.Unconfined) { otherInvocationMayComplete.await() }
            }
            assertFailsWith<IllegalArgumentException> {
                withMainDispatcher(Dispatchers.Unconfined) {}
            }.assertMessageStartsWith("Another invocation of withMainDispatcher() is still active.")
            otherInvocationMayComplete.complete(Unit)
        }

        FrameworkTestUtilities.runTestWithTestFramework {
            assertConcurrentInvocationFails()
            // Siblings below a common enclosing invocation
            withMainDispatcher(Dispatchers.Unconfined) { assertConcurrentInvocationFails() }
            // Afterward, the state is clean.
            withMainDispatcher(Dispatchers.Unconfined) {}
        }
    }
}
