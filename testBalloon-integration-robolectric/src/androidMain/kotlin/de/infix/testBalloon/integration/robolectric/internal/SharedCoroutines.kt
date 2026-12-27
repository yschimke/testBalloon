package de.infix.testBalloon.integration.robolectric.internal

import org.robolectric.internal.bytecode.InstrumentationConfiguration

/**
 * Excludes `kotlinx-coroutines-core` and `kotlinx-coroutines-test` from being re-loaded by the sandbox.
 *
 * TestBalloon runs tests, including those inside a sandbox, with coroutines from the outside JVM. If a sandbox had its
 * own incarnation of the coroutines library, the test's code could not access a `TestScope` created by TestBalloon,
 * and would not recognize the dispatcher and job in its coroutine context.
 *
 * Integrations like `kotlinx-coroutines-android` depend on classes which only exist inside the sandbox. These must still
 * be loaded there. As they share the `kotlinx.coroutines` package prefix, the shared packages are listed one by one.
 */
internal fun InstrumentationConfiguration.Builder.doNotAcquireCoroutines() = apply {
    // Classes residing directly in `kotlinx.coroutines`: These start with an uppercase letter, unlike subpackages.
    for (initial in 'A'..'Z') doNotAcquirePackage("$COROUTINES_PACKAGE.$initial")

    for (subpackage in sharedSubpackages) doNotAcquirePackage("$COROUTINES_PACKAGE.$subpackage.")
}

private const val COROUTINES_PACKAGE = "kotlinx.coroutines"

private val sharedSubpackages = listOf(
    "channels",
    "debug",
    "flow",
    "future",
    "internal",
    "intrinsics",
    "scheduling",
    "selects",
    "stream",
    "sync",
    "test",
    "time"
)
