package mxat;

import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.spongepowered.asm.launch.platform.container.IContainerHandle;

/**
 * The container handle Mixin's platform manager insists on: {@code MixinPlatformManager.init()} dereferences the value
 * of {@code IMixinService.getPrimaryContainer()} without a null check, so a service that returns {@code null} dies with
 * an NPE before anything is woven (measured). Attributes are answered from a small map and default to {@code null},
 * which is what "this container declares nothing extra" means downstream.
 */
public final class TestContainerHandle implements IContainerHandle {

	private final Map<String, String> attributes = new HashMap<>();

	public TestContainerHandle() {
		attributes.put("id", "mxat-test-container");
	}

	@Override
	public String getAttribute(String name) {
		return attributes.get(name);
	}

	@Override
	public Collection<IContainerHandle> getNestedContainers() {
		return Collections.emptyList();
	}

	@Override
	public String toString() {
		return "mxat-test-container";
	}
}
