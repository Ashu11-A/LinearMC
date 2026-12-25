import java.io.PrintWriter
import java.io.StringWriter
import java.util.spi.ToolProvider
import org.apache.tools.ant.filters.ReplaceTokens

plugins {
	`java-library`
	kotlin("jvm") version "2.5.0"
	id("io.canvasmc.weaver.userdev") version "2.5.1"
	id("io.canvasmc.horizon") version "1.1.0"
	id("xyz.jpenilla.run-paper") version "3.1.0" // only for runServer
}

version = providers.environmentVariable("LINEARMC_PROJECT_VERSION").getOrElse("1.0.0-SNAPSHOT")

repositories {
	mavenCentral()
	maven("https://repo.papermc.io/repository/maven-public/")
	maven("https://maven.canvasmc.io/public/")
}

// One jar serves every 26.x server, so it is compiled against the oldest one: the default is HORIZON_DEV_BUNDLE of upstream.horizon.properties.
// The tests also run with the bundles of the other upstream.horizon-*.properties, where "folia:" before the version means a bundle of Folia.
val bundle = providers.gradleProperty("devBundle").getOrElse("26.1.2.build.74-stable")
require(Regex("""(folia:)?\d+\.\d+(\.\d+)?\.build\.\d+-(stable|beta|alpha)""").matches(bundle)) { "devBundle '$bundle' is not a <mc>.build.<n>-<channel> pin (see upstream.horizon*.properties)" }
logger.lifecycle("LinearMC Horizon: paperDevBundle=$bundle")

dependencies {
	if (bundle.startsWith("folia:")) paperweight.foliaDevBundle(bundle.removePrefix("folia:")) else paperweight.paperDevBundle(bundle)
	horizon.horizonApi("1.0.0+90")
	implementation("net.fabricmc:sponge-mixin:0.17.3+mixin.0.8.7") // the one that Horizon uses
	// The jar with the core, the adapter and a renamed Kotlin library, and what it needs. The server may load its own LZ4, so ours has the same version.
	includeLibrary("io.linearmc:adapter:2.0.0-SNAPSHOT") {
		attributes { attribute(Bundling.BUNDLING_ATTRIBUTE, objects.named(Bundling.SHADOWED)) }
	}
	includeLibrary("com.github.luben:zstd-jni:1.5.6-8")
	includeLibrary("at.yawk.lz4:lz4-java:1.10.1")
	includeLibrary("net.openhft:zero-allocation-hashing:2026.0")
	testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

kotlin {
	jvmToolchain(25)
	compilerOptions { freeCompilerArgs.addAll("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions") }
}

horizon { splitPluginSourceSets() }

// Both builds prepare the same server files in the Gradle cache, and the second one fails while the first holds the lock.
tasks.named("paperweightUserdevSetup") { dependsOn(gradle.includedBuild("adapter").task(":paperweightUserdevSetup")) }

// The test applies the mixins like the tests of the adapter do.
sourceSets.test {
	kotlin.srcDir("../../../../adapter/src/test/kotlin/io/linearmc/server/mixinhost")
	resources.srcDir("../../../../adapter/src/test/resources")
	resources.exclude("mixins.test.json")
}

tasks.test {
	useJUnitPlatform()
	maxHeapSize = "1g"
	testLogging {
		events("passed", "failed")
		exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
	}
}

// Paper loads the classes of src/plugin with the class loader of the plugin, which has no Kotlin library.
val checkPlugin = tasks.register("checkPlugin") {
	val classes = sourceSets["plugin"].output.classesDirs.asFileTree.matching { include("**/*.class") }
	inputs.files(classes)
	doLast {
		val code = StringWriter()
		val output = PrintWriter(code)
		check(ToolProvider.findFirst("javap").get().run(output, output, "-p", "-c", *classes.map { "$it" }.toTypedArray()) == 0) { "$code" }
		val uses = code.toString().lines().filter { "kotlin" in it }
		check(uses.isEmpty()) { "The plugin classes use the Kotlin library:\n${uses.joinToString("\n")}" }
	}
}
tasks.check { dependsOn(checkPlugin) }

// Both descriptors get the version of the release.
for (name in listOf("processResources", "processPluginResources")) tasks.named<ProcessResources>(name) {
	inputs.property("projectVersion", "$version")
	filesMatching(listOf("horizon.plugin.json", "paper-plugin.yml")) { filter<ReplaceTokens>("tokens" to mapOf("PROJECT_VERSION" to "$version")) }
}

tasks.runServer {
	minecraftVersion("26.3")
	jvmArgs("-Dlinearmc.format=LINEAR")
}
