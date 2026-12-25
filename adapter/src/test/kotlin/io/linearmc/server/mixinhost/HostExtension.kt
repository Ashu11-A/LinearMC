package io.linearmc.server.mixinhost

import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.InvocationInterceptor
import org.junit.jupiter.api.extension.ReflectiveInvocationContext
import org.spongepowered.asm.launch.MixinBootstrap
import org.spongepowered.asm.mixin.MixinEnvironment
import org.spongepowered.asm.mixin.Mixins
import org.spongepowered.asm.service.MixinService

/**
 * Runs each test on a copy of its class that sees the server with the mixins applied. The copy gets the fields of the original,
 * and methods for before and after a test do not run on it.
 */
class HostExtension : InvocationInterceptor {
	override fun interceptTestMethod(invocation: InvocationInterceptor.Invocation<Void>, context: ReflectiveInvocationContext<Method>, extension: ExtensionContext) {
		invocation.skip()
		val thread = Thread.currentThread()
		val previous = thread.contextClassLoader
		thread.contextClassLoader = HostLoader
		try {
			val original = extension.requiredTestInstance
			val type = HostLoader.loadClass(original.javaClass.name)
			val copy = type.getConstructor().newInstance()
			for (field in original.javaClass.fields) type.getField(field.name).set(copy, field.get(original))
			type.getMethod(context.executable.name).invoke(copy)
		} catch (e: InvocationTargetException) {
			throw e.cause!!
		} finally {
			thread.contextClassLoader = previous
		}
	}
}

// Loads its own copy of everything except what the tests, Mixin and the log share.
object HostLoader : ClassLoader("host", HostExtension::class.java.classLoader) {
	private val SHARED = listOf(
		"java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml.", "org.junit.", "org.opentest4j.", "org.slf4j.",
		"org.apache.logging.", "org.objectweb.asm.", "org.spongepowered.", "io.linearmc.server.mixinhost.",
	)
	private val transformer = run {
		MixinBootstrap.init()
		listOf("mixins.linearmc.json", "mixins.test.json").filter { javaClass.classLoader.getResource(it) != null }.forEach(Mixins::addConfiguration)
		// Launchers use this method too. Mixin has no public one.
		val phase = MixinEnvironment::class.java.getDeclaredMethod("gotoPhase", MixinEnvironment.Phase::class.java).apply { isAccessible = true }
		phase.invoke(null, MixinEnvironment.Phase.INIT)
		phase.invoke(null, MixinEnvironment.Phase.DEFAULT)
		(MixinService.getService() as HostService).transformer()
	}

	override fun loadClass(name: String, resolve: Boolean): Class<*> {
		if (SHARED.any(name::startsWith)) return super.loadClass(name, resolve)
		return synchronized(getClassLoadingLock(name)) { findLoadedClass(name) ?: define(name) }
	}

	private fun define(name: String): Class<*> = code(name).let { defineClass(name, it, 0, it.size) }

	/** The class with its mixins applied. */
	fun code(name: String): ByteArray {
		val found = getResourceAsStream(name.replace('.', '/') + ".class")?.use { it.readBytes() }
		return synchronized(this) { transformer.transformClassBytes(name, name, found) } ?: throw ClassNotFoundException(name) // Mixin also creates classes
	}
}
