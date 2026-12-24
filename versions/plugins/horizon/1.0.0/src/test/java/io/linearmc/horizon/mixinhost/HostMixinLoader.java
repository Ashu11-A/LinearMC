package io.linearmc.horizon.mixinhost;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import org.spongepowered.asm.launch.MixinBootstrap;
import org.spongepowered.asm.mixin.MixinEnvironment;
import org.spongepowered.asm.mixin.Mixins;
import org.spongepowered.asm.mixin.transformer.IMixinTransformer;
import org.spongepowered.asm.service.MixinService;

/**
 * Loads the server and the plugin a second time with {@code mixins.linearmc.json}
 * really applied by Mixin, so a test can call the host methods as they run on a
 * server. Child-first: only the JDK, JUnit, logging, Mixin and ASM come from the parent.
 */
public final class HostMixinLoader extends ClassLoader {

    private static final String[] SHARED = {
        "java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml.", "org.junit.", "org.opentest4j.",
        "org.slf4j.", "org.apache.logging.", "org.objectweb.asm.", "org.spongepowered.",
        "io.linearmc.horizon.mixinhost."
    };
    private static IMixinTransformer transformer;

    public HostMixinLoader() throws ReflectiveOperationException {
        super("host-with-mixins", HostMixinLoader.class.getClassLoader());
        startMixin();
    }

    private static synchronized void startMixin() throws ReflectiveOperationException {
        if (transformer != null) {
            return;
        }
        MixinBootstrap.init();
        Mixins.addConfiguration("mixins.linearmc.json");
        // Launchers move the phase through this method too; Mixin has no public one.
        final Method gotoPhase = MixinEnvironment.class.getDeclaredMethod("gotoPhase", MixinEnvironment.Phase.class);
        gotoPhase.setAccessible(true);
        gotoPhase.invoke(null, MixinEnvironment.Phase.INIT);
        gotoPhase.invoke(null, MixinEnvironment.Phase.DEFAULT);
        transformer = ((HostMixinService) MixinService.getService()).createTransformer();
    }

    @Override
    protected Class<?> loadClass(final String name, final boolean resolve) throws ClassNotFoundException {
        for (final String prefix : SHARED) {
            if (name.startsWith(prefix)) {
                return super.loadClass(name, resolve);
            }
        }
        synchronized (this.getClassLoadingLock(name)) {
            Class<?> type = this.findLoadedClass(name);
            if (type == null) {
                type = this.define(name);
            }
            if (resolve) {
                this.resolveClass(type);
            }
            return type;
        }
    }

    private Class<?> define(final String name) throws ClassNotFoundException {
        byte[] code;
        try (InputStream in = this.getResourceAsStream(name.replace('.', '/') + ".class")) {
            code = in == null ? null : in.readAllBytes();
        } catch (final IOException e) {
            throw new ClassNotFoundException(name, e);
        }
        synchronized (HostMixinLoader.class) {
            code = transformer.transformClassBytes(name, name, code); // null in, bytes out: a class Mixin generates
        }
        if (code == null) {
            throw new ClassNotFoundException(name);
        }
        return this.defineClass(name, code, 0, code.length);
    }
}
