package io.linearmc.horizon.mixinhost;

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.util.Collection;
import java.util.List;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.launch.platform.container.ContainerHandleVirtual;
import org.spongepowered.asm.launch.platform.container.IContainerHandle;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.mixin.transformer.IMixinTransformerFactory;
import org.spongepowered.asm.service.IAdviceProvider;
import org.spongepowered.asm.service.IClassBytecodeProvider;
import org.spongepowered.asm.service.IClassProvider;
import org.spongepowered.asm.service.IClassTracker;
import org.spongepowered.asm.service.IFeatureValidator;
import org.spongepowered.asm.service.IMixinAuditTrail;
import org.spongepowered.asm.service.ITransformerProvider;
import org.spongepowered.asm.service.MixinServiceAbstract;

/** The smallest Mixin service: reads classes from the test class path, no launcher. */
public final class HostMixinService extends MixinServiceAbstract implements IClassProvider, IClassBytecodeProvider {

    private static final ClassLoader LOADER = HostMixinService.class.getClassLoader();

    IMixinTransformer createTransformer() {
        return this.getInternal(IMixinTransformerFactory.class).createTransformer();
    }

    @Override
    public String getName() {
        return "LinearMC tests";
    }

    @Override
    public boolean isValid() {
        return true;
    }

    @Override
    public MixinEnvironment.CompatibilityLevel getMaxCompatibilityLevel() {
        return MixinEnvironment.CompatibilityLevel.JAVA_25;
    }

    @Override
    public ClassNode getClassNode(final String name) throws ClassNotFoundException, IOException {
        return this.getClassNode(name, true, 0);
    }

    @Override
    public ClassNode getClassNode(final String name, final boolean transform) throws ClassNotFoundException, IOException {
        return this.getClassNode(name, transform, 0);
    }

    @Override
    public ClassNode getClassNode(final String name, final boolean transform, final int flags)
        throws ClassNotFoundException, IOException {
        try (InputStream in = this.getResourceAsStream(name.replace('.', '/') + ".class")) {
            if (in == null) {
                throw new ClassNotFoundException(name);
            }
            final ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, flags);
            return node;
        }
    }

    @Override
    public URL[] getClassPath() {
        return new URL[0];
    }

    @Override
    public Class<?> findClass(final String name) throws ClassNotFoundException {
        return Class.forName(name, true, LOADER);
    }

    @Override
    public Class<?> findClass(final String name, final boolean initialize) throws ClassNotFoundException {
        return Class.forName(name, initialize, LOADER);
    }

    @Override
    public Class<?> findAgentClass(final String name, final boolean initialize) throws ClassNotFoundException {
        return this.findClass(name, initialize);
    }

    @Override
    public InputStream getResourceAsStream(final String name) {
        return LOADER.getResourceAsStream(name);
    }

    @Override
    public IClassProvider getClassProvider() {
        return this;
    }

    @Override
    public IClassBytecodeProvider getBytecodeProvider() {
        return this;
    }

    @Override
    public ITransformerProvider getTransformerProvider() {
        return null;
    }

    @Override
    public IClassTracker getClassTracker() {
        return null;
    }

    @Override
    public IMixinAuditTrail getAuditTrail() {
        return null;
    }

    @Override
    public IFeatureValidator getFeatureValidator() {
        return null;
    }

    @Override
    public IAdviceProvider getAdviceProvider() {
        return null;
    }

    @Override
    public Collection<String> getPlatformAgents() {
        return List.of();
    }

    @Override
    public IContainerHandle getPrimaryContainer() {
        return new ContainerHandleVirtual(this.getName());
    }
}
