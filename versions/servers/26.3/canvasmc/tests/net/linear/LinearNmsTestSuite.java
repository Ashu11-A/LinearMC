package net.linear;

import org.junit.platform.suite.api.ExcludeClassNamePatterns;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.SelectPackages;
import org.junit.platform.suite.api.Suite;

/**
 * Runs the tests of the adapter against this server. They come compiled, in its jar of tests, and Gradle runs only
 * suites. The two classes for the forks are named on their own, so that the suite fails when the jar does not have them.
 */
@Suite
@SelectPackages("io.linearmc.server")
@SelectClasses(names = {"io.linearmc.server.HookTest", "io.linearmc.server.CanvasTest"})
@ExcludeClassNamePatterns(".*\\.ConfigFileTest") // reads the config.yml of the plugin, so it runs with the adapter
public class LinearNmsTestSuite {
}
