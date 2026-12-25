import org.jetbrains.kotlin.gradle.dsl.JvmDefaultMode

plugins {
	kotlin("jvm") version "2.5.0"
	`java-library`
}

group = "io.linearmc"
version = "2.0.0-SNAPSHOT"

repositories {
	mavenCentral()
}

// The Java core, only for ReferenceTest. It goes away together with linear-core.
val reference = sourceSets.create("reference") {
	java.setSrcDirs(listOf("format", "codec", "config", "flush", "convert").map { "../linear-core/$it/src" })
}

dependencies {
	implementation("com.github.luben:zstd-jni:1.5.6-8")
	implementation("at.yawk.lz4:lz4-java:1.10.1")
	implementation("net.openhft:zero-allocation-hashing:2026.0")
	compileOnly("org.slf4j:slf4j-api:2.0.17") // every server ships it
	"referenceImplementation"("com.github.luben:zstd-jni:1.5.6-8")
	"referenceImplementation"("at.yawk.lz4:lz4-java:1.10.1")
	"referenceImplementation"("net.openhft:zero-allocation-hashing:2026.0")
	"referenceImplementation"("org.slf4j:slf4j-api:2.0.17")
	testImplementation(reference.output)
	testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
	testRuntimeOnly("org.junit.platform:junit-platform-launcher")
	testRuntimeOnly("org.slf4j:slf4j-simple:2.0.17")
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
		events("failed", "standard_out")
		exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
	}
}
