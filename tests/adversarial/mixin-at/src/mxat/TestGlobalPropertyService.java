package mxat;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.spongepowered.asm.service.IGlobalPropertyService;
import org.spongepowered.asm.service.IPropertyKey;

/**
 * Test-side global property service: Mixin refuses to initialise without one ({@code No mixin global property service
 * is available}), and in a launch platform this is usually the same object as the mixin service. Keys are compared by
 * name so a key resolved twice behaves the same.
 */
public final class TestGlobalPropertyService implements IGlobalPropertyService {

	private final Map<String, Object> values = new ConcurrentHashMap<>();
	private final Map<String, TestKey> keys = new ConcurrentHashMap<>();

	@Override
	public IPropertyKey resolveKey(String name) {
		return keys.computeIfAbsent(name, TestKey::new);
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T> T getProperty(IPropertyKey key) {
		return key == null ? null : (T) values.get(nameOf(key));
	}

	@Override
	public void setProperty(IPropertyKey key, Object value) {
		if (key == null) return;
		if (value == null) values.remove(nameOf(key));
		else values.put(nameOf(key), value);
	}

	@Override
	@SuppressWarnings("unchecked")
	public <T> T getProperty(IPropertyKey key, T defaultValue) {
		Object value = key == null ? null : values.get(nameOf(key));
		return value == null ? defaultValue : (T) value;
	}

	@Override
	public String getPropertyString(IPropertyKey key, String defaultValue) {
		Object value = key == null ? null : values.get(nameOf(key));
		return value == null ? defaultValue : String.valueOf(value);
	}

	/** {@code IPropertyKey} is a bare marker: the name only exists on our own implementation. */
	private static String nameOf(IPropertyKey key) {
		return key instanceof TestKey ? ((TestKey) key).name : String.valueOf(key);
	}

	/** Name-keyed property key. */
	static final class TestKey implements IPropertyKey {

		private final String name;

		TestKey(String name) {
			this.name = name;
		}

		String getName() {
			return name;
		}

		@Override
		public String toString() {
			return name;
		}
	}
}
