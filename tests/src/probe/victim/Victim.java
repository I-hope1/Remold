package probe.victim;

/**
 * Class-name mirror of the T10 victim fixture, used <b>only</b> by the pure-JVM JUnit corpus check.
 *
 * <p>{@code RemoldAgent.definitionProblem(Class, byte[])} compares the class file's {@code this_class}
 * name against the target {@code Class}'s binary name. The real corpus payloads are generated from
 * {@code tests/adversarial/reject/fixtures/v1} (compiled by that directory's {@code build.sh} into its
 * own output tree, never on the Gradle classpath), so the unit test needs a class with the same name on
 * the Gradle classpath to exercise the gate at all. Structure is irrelevant here — only the binary name
 * is read; the behavioural half of the batch runs against the real fixture in a subprocess.</p>
 */
public class Victim {

	public int value() {
		return 1;
	}
}
