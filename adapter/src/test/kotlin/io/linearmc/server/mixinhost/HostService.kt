package io.linearmc.server.mixinhost

import java.io.InputStream
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import org.spongepowered.asm.launch.platform.container.ContainerHandleVirtual
import org.spongepowered.asm.launch.platform.container.IContainerHandle
import org.spongepowered.asm.mixin.MixinEnvironment.CompatibilityLevel
import org.spongepowered.asm.mixin.transformer.IMixinTransformer
import org.spongepowered.asm.mixin.transformer.IMixinTransformerFactory
import org.spongepowered.asm.service.IClassBytecodeProvider
import org.spongepowered.asm.service.IClassProvider
import org.spongepowered.asm.service.IGlobalPropertyService
import org.spongepowered.asm.service.IPropertyKey
import org.spongepowered.asm.service.MixinServiceAbstract

/** The smallest service that Mixin runs on. It reads classes from the class path of the tests. */
class HostService : MixinServiceAbstract(), IClassProvider, IClassBytecodeProvider {
	private val loader = javaClass.classLoader

	fun transformer(): IMixinTransformer = getInternal(IMixinTransformerFactory::class.java).createTransformer()

	override fun getName() = "LinearMC tests"
	override fun isValid() = true
	override fun getMaxCompatibilityLevel() = CompatibilityLevel.JAVA_25
	override fun getClassNode(name: String): ClassNode = getClassNode(name, true, 0)
	override fun getClassNode(name: String, transform: Boolean): ClassNode = getClassNode(name, transform, 0)

	override fun getClassNode(name: String, transform: Boolean, flags: Int): ClassNode {
		val code = getResourceAsStream(name.replace('.', '/') + ".class") ?: throw ClassNotFoundException(name)
		return ClassNode().also { node -> code.use { ClassReader(it).accept(node, flags) } }
	}

	@Deprecated("Deprecated in Mixin")
	override fun getClassPath() = emptyArray<URL>()
	override fun findClass(name: String): Class<*> = findClass(name, true)
	override fun findClass(name: String, initialize: Boolean): Class<*> = Class.forName(name, initialize, loader)
	override fun findAgentClass(name: String, initialize: Boolean) = findClass(name, initialize)
	override fun getResourceAsStream(name: String): InputStream? = loader.getResourceAsStream(name)
	override fun getClassProvider() = this
	override fun getBytecodeProvider() = this
	override fun getTransformerProvider() = null
	override fun getClassTracker() = null
	override fun getAuditTrail() = null
	override fun getFeatureValidator() = null
	override fun getAdviceProvider() = null
	override fun getPlatformAgents() = emptyList<String>()
	override fun getPrimaryContainer(): IContainerHandle = ContainerHandleVirtual(name)
}

/** The global properties of Mixin in a map. */
class HostProperties : IGlobalPropertyService {
	private val values = ConcurrentHashMap<IPropertyKey, Any>()

	private data class Key(val name: String) : IPropertyKey

	override fun resolveKey(name: String): IPropertyKey = Key(name)

	@Suppress("UNCHECKED_CAST")
	override fun <T> getProperty(key: IPropertyKey): T? = values[key] as T?

	@Suppress("UNCHECKED_CAST")
	override fun <T> getProperty(key: IPropertyKey, default: T?): T? = values[key] as T? ?: default

	override fun setProperty(key: IPropertyKey, value: Any) {
		values[key] = value
	}

	override fun getPropertyString(key: IPropertyKey, default: String?): String? = values[key]?.toString() ?: default
}
