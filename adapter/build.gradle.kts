import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
	kotlin("jvm") version "2.5.0"
	id("io.canvasmc.weaver.userdev") version "2.5.1"
	id("com.gradleup.shadow") version "9.6.1"
	`maven-publish`
}

group = "io.linearmc"
version = providers.environmentVariable("LINEARMC_PROJECT_VERSION").getOrElse("2.0.0-SNAPSHOT")

repositories {
	mavenCentral()
	maven("https://repo.papermc.io/repository/maven-public/")
	maven("https://maven.canvasmc.io/public/")
}

// One jar serves every 26.x server, so it is compiled against the oldest one.
// With -PtestBundle=<another> the tests run on that server with the classes that the last build without it compiled.
val oldest = "26.1.2.build.74-stable"
val bundle = providers.gradleProperty("testBundle").getOrElse(oldest)
if (bundle != oldest) {
	require(file("build/classes/kotlin/test").exists()) { "Run the tests without -PtestBundle first" }
	tasks.withType<KotlinCompile> { enabled = false }
	tasks.withType<JavaCompile> { enabled = false }
}

// The tests run with the hooks of the plugin.
sourceSets.test {
	java.srcDir("../versions/plugins/horizon/1.0.0/src/main/java")
	resources.srcDir("../versions/plugins/horizon/1.0.0/src/main/resources")
}

dependencies {
	paperweight.paperDevBundle(bundle)
	implementation("io.linearmc:core:2.0.0-SNAPSHOT")
	testImplementation("net.fabricmc:sponge-mixin:0.17.3+mixin.0.8.7")
	testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// The server may load its own LZ4 instead of ours: -Plz4=1.16.0 runs the tests with it.
providers.gradleProperty("lz4").orNull?.let { lz4 ->
	configurations.testRuntimeClasspath { resolutionStrategy.force("at.yawk.lz4:lz4-java:$lz4") }
}

kotlin {
	jvmToolchain(25)
	compilerOptions {
		jvmDefault = JvmDefaultMode.NO_COMPATIBILITY
		freeCompilerArgs.addAll("-Xno-param-assertions", "-Xno-call-assertions", "-Xno-receiver-assertions")
	}
}

tasks.test {
	useJUnitPlatform()
	maxHeapSize = "1g"
	jvmArgs("--enable-native-access=ALL-UNNAMED", "--sun-misc-unsafe-memory-access=allow")
	testLogging {
		events("passed", "failed")
		exceptionFormat = TestExceptionFormat.FULL
	}
}

tasks.jar { archiveClassifier = "plain" }

// The core, the adapter and a renamed Kotlin library, so that no plugin sees our copy of it. The server or the leg brings zstd, LZ4 and the hash.
tasks.shadowJar {
	archiveClassifier = ""
	relocate("kotlin", "io.linearmc.lib.kotlin")
	dependencies {
		include(dependency("io.linearmc:core"))
		include(dependency("org.jetbrains.kotlin:kotlin-stdlib"))
	}
	exclude("META-INF/maven/**", "META-INF/versions/**", "META-INF/*.kotlin_module")
}

// In the jar of the tests, so that Mixin finds the service of the tests before its own, with the parts of ASM that a server does not have.
val mixin = configurations.create("mixin") { isTransitive = false }
dependencies {
	mixin("net.fabricmc:sponge-mixin:0.17.3+mixin.0.8.7")
	mixin("org.ow2.asm:asm-util:9.10.1")
	mixin("org.ow2.asm:asm-analysis:9.10.1")
}

// The tests for the forks, which run them on their own server. They need the names of the renamed Kotlin library too, but not the hooks of the plugin.
val testJar = tasks.register<com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar>("testJar") {
	archiveClassifier = "tests"
	from(sourceSets.test.map { it.output })
	from("../core/src/test/resources") { include("golden/**") }
	configurations = listOf(mixin)
	relocate("kotlin", "io.linearmc.lib.kotlin")
	exclude("io/linearmc/horizon/**", "mixins.linearmc.json", "META-INF/*.kotlin_module")
	exclude("io/linearmc/server/ConfigFileTest*") // needs the sources of the plugin, and no server
}

// The build tools of the forks leave out a jar that is not in a Maven repository.
publishing {
	publications.create<MavenPublication>("adapter") {
		from(components["shadow"])
		artifact(testJar)
	}
	repositories.maven(layout.buildDirectory.dir("repo")) { name = "folder" }
}
