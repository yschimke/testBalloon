package de.infix.testBalloon.framework.core

import de.infix.testBalloon.framework.core.internal.FrameworkTestUtilities
import de.infix.testBalloon.framework.core.internal.integration.TestBalloonJUnit4Runner
import de.infix.testBalloon.framework.core.internal.integration.ThrowingTestSetupReport
import de.infix.testBalloon.framework.core.internal.integration.newPlatformDescription
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFails
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class JUnit4TestSuiteTests {
    @Test
    fun fixtureWithTestRule() = try {
        FrameworkTestUtilities.runTestWithTestFramework {
            val trace = FrameworkTestUtilities.ConcurrentList<String>()

            class TestMethodLoggingRule : TestRule {
                override fun apply(base: Statement, description: Description) = object : Statement() {
                    override fun evaluate() {
                        log("Before test: $description")
                        try {
                            base.evaluate()
                        } finally {
                            log("After test: $description")
                        }
                    }
                }

                fun log(message: String) = trace.add(message)
            }

            val suite1 by testSuite(qualifiedPropertyName = "suite1") {
                testFixture {
                    object : JUnit4RulesContext() {
                        val myRule = rule(TestMethodLoggingRule())
                    }
                } asContextForEach {
                    test("test with TestScope") {
                        myRule.log("from ${it.test.testElementName}, timeout ${it.testTimeout}")
                    }

                    test("test without TestScope", testConfig = TestConfig.testScope(isEnabled = false)) {
                        assertFailsWith<IllegalStateException> { it.testScope }
                        myRule.log("from ${it.test.testElementName}")
                    }
                }
            }

            val suite2 by testSuite(qualifiedPropertyName = "suite2") {
                testFixture {
                    JUnit4RulesContext() // A context without rules should work just fine
                } asContextForEach {
                    test("test 1") {
                        trace.add("no rule from test 1")
                    }
                }
            }

            listOf(suite1, suite2) // Make suites register with the TestSession.
            TestSession.global.setUp(TestElement.AllInSelection, ThrowingTestSetupReport())
            TestSession.global.newPlatformDescription()

            FrameworkTestUtilities.withTestReport(suite1, suite2, invokeSetup = false) { frameworkFailure ->
                assertNull(frameworkFailure)
                finishedTestEvents().assertAllSucceeded()
                assertContentEquals(
                    listOf(
                        "Before test: test with TestScope(suite1)",
                        "from test with TestScope, timeout 1m",
                        "After test: test with TestScope(suite1)",
                        "Before test: test without TestScope(suite1)",
                        "from test without TestScope",
                        "After test: test without TestScope(suite1)",
                        "no rule from test 1"
                    ),
                    trace.elements()
                )
            }
        }
    } finally {
        TestBalloonJUnit4Runner.reset()
    }
}
