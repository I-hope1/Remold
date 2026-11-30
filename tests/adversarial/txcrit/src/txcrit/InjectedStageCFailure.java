package txcrit;

import java.lang.instrument.ClassDefinition;
import java.lang.instrument.UnmodifiableClassException;
import java.nio.file.Files;
import java.nio.file.Paths;

/**
 * Injected stage C redefine failure used by {@code tests/adversarial/txcrit}.
 *
 * <p>Throws {@link UnmodifiableClassException} - a type the JVM itself throws from
 * {@code Instrumentation.redefineClasses} - so the value thrown at the boundary is realistic even though the
 * failure is injected.</p>
 *
 * <p><b>Arming is explicit and reversible.</b> The seam throws only while the file named by
 * {@code -Dtxcrit.armFile} exists, and returns {@code false} (meaning "let the real redefine run") otherwise.
 * The probe creates that file at the exact moment it wants a failing round and deletes it again for the
 * recovery round, so the baseline rounds that run before the experiment are never injected into. Without the
 * property the seam always delegates to the real JVM call.</p>
 */
public final class InjectedStageCFailure {

	public InjectedStageCFailure() {
	}

	/** @return false when the probe has not armed the seam, so the caller performs the real redefine. */
	public boolean redefine(ClassDefinition[] definitions) throws UnmodifiableClassException {
		String arm = System.getProperty("txcrit.armFile");
		if (arm == null || !Files.exists(Paths.get(arm))) {
			return false;
		}
		String first = definitions != null && definitions.length > 0
			? definitions[0].getDefinitionClass().getName() : "<none>";
		throw new UnmodifiableClassException("txcrit injected stage C failure for " + first
			+ " (" + (definitions == null ? 0 : definitions.length) + " definition(s))");
	}
}
