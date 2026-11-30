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
 * failure is injected. Armed only in a test child JVM via
 * {@code -Dremold.test.stageCInjectedFailure=txcrit.InjectedStageCFailure}.</p>
 *
 * <p>The probe disarms it by creating the file named by {@code -Dtxcrit.disarmFile}: while that file is absent
 * every stage C call fails (the bulk call and every per-class retry of every requeued round), which is what
 * makes the failed state observable at all - a single-shot failure is simply retried by Remold and the class
 * converges to the new body within one shake window. Once the file exists the seam returns {@code false} and
 * the real JVM redefine runs, so the recovery round is a genuine hot swap.</p>
 */
public final class InjectedStageCFailure {

	public InjectedStageCFailure() {
	}

	/** @return false when the probe disarmed the seam, so the caller performs the real redefine. */
	public boolean redefine(ClassDefinition[] definitions) throws UnmodifiableClassException {
		String disarm = System.getProperty("txcrit.disarmFile");
		if (disarm != null && Files.exists(Paths.get(disarm))) {
			return false;
		}
		String first = definitions != null && definitions.length > 0
			? definitions[0].getDefinitionClass().getName() : "<none>";
		throw new UnmodifiableClassException("txcrit injected stage C failure for " + first
			+ " (" + (definitions == null ? 0 : definitions.length) + " definition(s))");
	}
}
