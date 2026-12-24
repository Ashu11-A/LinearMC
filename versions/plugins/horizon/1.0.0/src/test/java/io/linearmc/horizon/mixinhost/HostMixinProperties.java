package io.linearmc.horizon.mixinhost;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.spongepowered.asm.service.IGlobalPropertyService;
import org.spongepowered.asm.service.IPropertyKey;

/** Mixin's global properties for {@link HostMixinService}: a plain map. */
public final class HostMixinProperties implements IGlobalPropertyService {

    private static final Map<IPropertyKey, Object> VALUES = new ConcurrentHashMap<>();

    private record Key(String name) implements IPropertyKey {
    }

    @Override
    public IPropertyKey resolveKey(final String name) {
        return new Key(name);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getProperty(final IPropertyKey key) {
        return (T) VALUES.get(key);
    }

    @Override
    public void setProperty(final IPropertyKey key, final Object value) {
        VALUES.put(key, value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getProperty(final IPropertyKey key, final T defaultValue) {
        return (T) VALUES.getOrDefault(key, defaultValue);
    }

    @Override
    public String getPropertyString(final IPropertyKey key, final String defaultValue) {
        return VALUES.getOrDefault(key, defaultValue).toString();
    }
}
