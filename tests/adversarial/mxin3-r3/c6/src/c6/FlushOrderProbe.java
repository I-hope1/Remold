package c6;

import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.Instrumentation;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * C6 probe: enqueue three hosts through the product's own external entry and record, in arrival order, which classes
 * the JVM actually redefined.
 *
 * DECLARED is written here as a constant before anything runs. OBSERVED comes from the JVM's class-file-load hook -
 * it is the order the flush snapshot was executed in, not a read of the product's internal pending set.
 *
 * Argument: a comma-separated trigger order (default A,B,C). Repeat a name to test first-appearance dedup.
 */
public final class FlushOrderProbe {

	static final String[] ALL = {"c6.HostA", "c6.HostB", "c6.HostQ"};
	static final List<String> OBSERVED = Collections.synchronizedList(new ArrayList<String>());

	public static void main(String[] args) throws Exception {
		String[] declared = args.length > 0 ? args[0].split(",") : new String[] {"c6.HostA", "c6.HostB", "c6.HostQ"};
		for (String name : ALL) {
			Class.forName(name);
		}

		Instrumentation inst = (Instrumentation) Class.forName("remold.RemoldAgent")
			.getMethod("getInstrumentation").invoke(null);
		say("instrumentation", String.valueOf(inst != null));
		inst.addTransformer(new ClassFileTransformer() {
			@Override
			public byte[] transform(ClassLoader loader, String name, Class<?> beingRedefined,
				ProtectionDomain domain, byte[] bytes) {
				if (beingRedefined != null) {
					OBSERVED.add(beingRedefined.getName() + "@" + System.identityHashCode(beingRedefined));
				}
				return null;
			}
		}, false);

		say("declared", Arrays.toString(declared));
		Class<?> swap = Class.forName("remold.mixin.MixinHotSwap");
		java.lang.reflect.Method schedule = swap.getDeclaredMethod("scheduleTargets", List.class);
		schedule.setAccessible(true);
		schedule.invoke(null, new ArrayList<String>(Arrays.asList(declared)));

		long deadline = System.currentTimeMillis() + 20000L;
		while (System.currentTimeMillis() < deadline && distinct() < distinctDeclared(declared)) {
			Thread.sleep(25L);
		}
		// let a second (empty) flush task run through, so a stray extra redefine would show up
		Thread.sleep(500L);

		StringBuilder sb = new StringBuilder();
		for (String line : OBSERVED) {
			if (sb.length() > 0) {
				sb.append(' ');
			}
			sb.append(line);
		}
		say("observed", sb.toString());
		say("observed.count", String.valueOf(OBSERVED.size()));
		say("observed.distinct", String.valueOf(distinct()));

		String[] observedNames = new String[OBSERVED.size()];
		for (int i = 0; i < OBSERVED.size(); i++) {
			String line = OBSERVED.get(i);
			observedNames[i] = line.substring(0, line.indexOf('@'));
		}
		System.out.println("OBS declared.order=" + String.join(",", declared));
		System.out.println("OBS observed.order=" + String.join(",", observedNames));
		System.out.println("OBS match=" + String.join(",", declared).equals(expected(declared)));
		System.out.println("OBS observed.equals.expected=" + String.join(",", observedNames).equals(expected(declared)));
	}

	/** First-appearance projection of the trigger order: this is what the capture list promises. */
	static String expected(String[] declared) {
		List<String> seen = new ArrayList<String>();
		for (String name : declared) {
			if (!seen.contains(name)) {
				seen.add(name);
			}
		}
		return String.join(",", seen);
	}

	static int distinctDeclared(String[] declared) {
		List<String> seen = new ArrayList<String>();
		for (String name : declared) {
			if (!seen.contains(name)) {
				seen.add(name);
			}
		}
		return seen.size();
	}

	static int distinct() {
		List<String> seen = new ArrayList<String>();
		synchronized (OBSERVED) {
			for (String line : OBSERVED) {
				String name = line.substring(0, line.indexOf('@'));
				if (!seen.contains(name)) {
					seen.add(name);
				}
			}
		}
		return seen.size();
	}

	static void say(String key, String value) {
		System.out.println("OBS " + key + " = " + value);
	}
}
