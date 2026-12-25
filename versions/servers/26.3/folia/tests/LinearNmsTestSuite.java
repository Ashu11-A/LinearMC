package net.linear;

import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

/**
 * Runs the tests of the adapter against this server. They come compiled, in its jar of tests, and Gradle runs only
 * suites. HookTest is named on its own, so that the suite fails when the jar does not have it.
 */
@Suite
@SelectPackages("io.linearmc.server")
@SelectClasses(names = "io.linearmc.server.HookTest")
public class LinearNmsTestSuite {
}
