package probe;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.instrument.ClassDefinition;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.objectweb.asm.Opcodes;

import remold.BatchReportScope;
import remold.ClassDiffUtil;
import remold.InstanceTracker;
import remold.RemoldAgent;
import remold.ref.HotswapBridge;
import remold.ref.InitFix;
import remold.ref.StageASkeleton;

/**
 * IF-X10: does the production conditional write survive a race on the same field?
 *
 * <p><b>What is exercised (no stand-in for the mechanism)</b>: every write in this probe goes through
 * {@link HotswapBridge#bootstrap}/{@code bootstrapExpected}'s linked call site - the very
 * {@code MethodHandle} the InitFix patch's {@code invokedynamic} would link to - so the CAS is the
 * shipped one ({@code compareAndSetInt/Long/...}, raw bits for {@code float}/{@code double}, sub-word
 * emulation where the platform has no sub-word CAS). The third leg additionally runs a real two-phase
 * hot swap, so the writes are produced by a patch the engine generated, not by this probe.</p>
 *
 * <p><b>Judgement</b>: only field values of published instances (plus, for the two-phase leg, the
 * initializer contract). Success counts and the engine's {@code [written, skipped]} counters are
 * recorded as precondition evidence that the race really happened - never as the verdict.</p>
 */
public final class InitFixCasProbe {

	private static final String CAS = "ic.Cas";
	private static final String HOST = "ic.Host";

	private static final int ROUNDS = Integer.getInteger("ic.rounds", 200);
	private static final int INSTANCES = Integer.getInteger("ic.instances", 20);
	private static final int TOUCHED = Integer.getInteger("ic.touched", INSTANCES / 2);
	private static final long BIZ_WINDOW_MS = Long.getLong("ic.bizWindowMs", 80L);

	private static String scenario;
	private static String control;
	private static final AtomicReference<Throwable> threadError = new AtomicReference<>();

	private InitFixCasProbe() {
	}

	public static void main(String[] args) throws Throwable {
		if (args.length < 2) {
			System.err.println("usage: InitFixCasProbe <scenario> <control|main> [fixture-root]");
			System.exit(2);
		}
		scenario = args[0];
		control = args[1];
		String root = args.length > 2 ? args[2] : "b";
		System.setProperty("ic.fixtures", root);

		RemoldAgent.initConfig();
		out("scenario", scenario);
		out("control", control);
		out("java", System.getProperty("java.vm.name") + " " + System.getProperty("java.version"));
		out("seed", "none (deterministic barrier schedule, no randomness)");
		if (ProbeAgent.INST == null) {
			usage("the probe must start with -javaagent (no Instrumentation)");
		}
		RemoldAgent.swapInstrumentationForTest(ProbeAgent.INST);

		try {
			switch (scenario) {
				case "cas-race" -> casRace();
				case "cas-business-first" -> casBusinessFirst();
				case "two-phase-race" -> twoPhaseRace();
				default -> usage("unknown scenario '" + scenario + "'");
			}
		} catch (Throwable t) {
			out("FAILURE", String.valueOf(t));
			t.printStackTrace();
			System.exit(1);
		}
		System.exit(0);
	}

	// ============================================================ leg 1: two competitors, one field

	/**
	 * Both competitors aim at the same field of the same instance, both compare against the type
	 * default, and they carry different new values. The production CAS must let exactly one of them
	 * win and must never let the loser overwrite the winner.
	 */
	private static void casRace() throws Throwable {
		Class<?> cas = Class.forName(CAS, true, InitFixCasProbe.class.getClassLoader());
		boolean plainWrite = "plain-write".equals(control);
		boolean loserOverwrites = "loser-overwrite".equals(control);
		out("mode", plainWrite ? "control: unconditional write (no CAS)"
			: loserOverwrites ? "control: the losing competitor ignores its CAS result and writes anyway"
			: "production conditional CAS");

		raceRow(cas, "i", int.class, 100, 200, plainWrite, loserOverwrites);
		raceRow(cas, "l", long.class, 100L, 200L, plainWrite, loserOverwrites);
		raceRow(cas, "f", float.class, 100.5f, 200.5f, plainWrite, loserOverwrites);
		raceRow(cas, "d", double.class, 100.5d, 200.5d, plainWrite, loserOverwrites);
		raceRow(cas, "o", Object.class, "A", "B", plainWrite, loserOverwrites);
		staticRaceRow(cas, "si", int.class, 100, 200, plainWrite, loserOverwrites);
	}

	private static void raceRow(
	 Class<?> owner, String field, Class<?> type, Object aValue, Object bValue, boolean plainWrite,
	 boolean loserOverwrites
	) throws Throwable {
		MethodHandle a = plainWrite ? linkForce(owner, field, type, false) : linkConditionalBatch(owner, field, type, false);
		MethodHandle b = plainWrite ? linkForce(owner, field, type, false) : linkConditionalBatch(owner, field, type, false);
		MethodHandle loser = loserOverwrites ? linkForce(owner, field, type, false) : null;
		Field slot = owner.getDeclaredField(field);
		slot.setAccessible(true);

		int aWins = 0, bWins = 0, bothWins = 0, neitherWins = 0, wrongFinal = 0, arrivedBoth = 0;
		String firstBadFinal = "-";
		List<String> loserOverwrote = new ArrayList<>();

		for (int round = 0; round < ROUNDS; round++) {
			Object target = owner.getDeclaredConstructor().newInstance();
			CyclicBarrier barrier = new CyclicBarrier(2);
			AtomicInteger arrivals = new AtomicInteger();
			AtomicInteger success = new AtomicInteger();
			AtomicReference<String> winner = new AtomicReference<>("-");
			AtomicReference<Throwable> err = new AtomicReference<>();

			Thread ta = writer("A", barrier, arrivals, success, winner, err, a, target, aValue, "A", plainWrite, loser);
			Thread tb = writer("B", barrier, arrivals, success, winner, err, b, target, bValue, "B", plainWrite, loser);
			ta.start();
			tb.start();
			ta.join();
			tb.join();
			if (err.get() != null) throw new IllegalStateException("competitor threw", err.get());
			if (arrivals.get() == 2) arrivedBoth++;

			String won = winner.get();
			int ok = success.get();
			if (ok == 2) bothWins++;
			else if (ok == 0) neitherWins++;
			if (won.startsWith("A")) aWins++;
			if (won.startsWith("B")) bWins++;

			Object finalValue = slot.get(target);
			Object expected = won.startsWith("A") ? aValue : won.startsWith("B") ? bValue : null;
			if (expected == null || !sameValue(type, expected, finalValue)) {
				wrongFinal++;
				if ("-".equals(firstBadFinal)) {
					firstBadFinal = "round " + round + ": winner=" + won + " final=" + render(finalValue);
				}
			}
			// The loser must not have overwritten the winner: a losing CAS reports false, so a final
			// value equal to the loser's payload would mean the write path ignored its own result.
			if (ok == 1 && won.startsWith("A") && sameValue(type, bValue, finalValue)) {
				loserOverwrote.add("round " + round + ": B overwrote A's " + render(aValue));
			}
			if (ok == 1 && won.startsWith("B") && sameValue(type, aValue, finalValue)) {
				loserOverwrote.add("round " + round + ": A overwrote B's " + render(bValue));
			}
		}

		String row = field + "(" + type.getSimpleName() + ")";
		out("race." + row + ".rounds", ROUNDS);
		out("race." + row + ".a_wins", aWins);
		out("race." + row + ".b_wins", bWins);
		out("race." + row + ".both_succeeded", bothWins);
		out("race." + row + ".neither_succeeded", neitherWins);
		out("race." + row + ".arrivals_both", arrivedBoth);
		out("race." + row + ".wrong_final", wrongFinal);
		out("race." + row + ".loser_overwrote", loserOverwrote.size());
		if (!"-".equals(firstBadFinal)) out("race." + row + ".first_bad", firstBadFinal);

		// Judgement: business-observable end state only.
		String label = "cas-race[" + row + "]";
		check(arrivedBoth == ROUNDS, label + ": both competitors reached the barrier in every round ("
			+ arrivedBoth + "/" + ROUNDS + "); a race that never starts proves nothing");
		// The control row (plain-write) runs the *same* assertions on purpose: with unconditional
		// writes both competitors succeed, so the exclusion below must break and the row must go red.
		{
			check(bothWins == 0, label + ": at most one competitor won in every round (both_succeeded="
				+ bothWins + ")");
			check(neitherWins == 0, label + ": a round always produced one winner (neither_succeeded="
				+ neitherWins + ")");
			check(wrongFinal == 0, label + ": the surviving value is the winner's (" + firstBadFinal + ")");
			check(loserOverwrote.isEmpty(), label + ": the loser never overwrote the winner ("
				+ (loserOverwrote.isEmpty() ? "-" : loserOverwrote.get(0)) + ")");
			check(aWins > 0 && bWins > 0, label + ": both orders occurred, so the exclusion is not just"
				+ " 'the first thread always wins' (a=" + aWins + ", b=" + bWins + ")");
		}
	}

	private static Thread writer(
	 String name, CyclicBarrier barrier, AtomicInteger arrivals, AtomicInteger success,
	 AtomicReference<String> winner, AtomicReference<Throwable> err,
	 MethodHandle handle, Object target, Object value, String tag, boolean forced, MethodHandle loser
	) {
		return new Thread(() -> {
			try {
				arrivals.incrementAndGet();
				barrier.await();
				boolean ok = (boolean) handle.invoke(target, value);
				if (forced) ok = true;   // control: an unconditional write always lands
				if (!ok && loser != null) {
					// control: the bridge ignores the CAS result and writes anyway, while still
					// reporting the CAS outcome - so the winner is unchanged and the end state is wrong.
					loser.invoke(target, value);
				}
				if (ok) {
					success.incrementAndGet();
					winner.compareAndSet("-", tag);
				}
			} catch (Throwable t) {
				err.compareAndSet(null, t);
			}
		}, "competitor-" + name);
	}

	private static void staticRaceRow(
	 Class<?> owner, String field, Class<?> type, Object aValue, Object bValue, boolean plainWrite,
	 boolean loserOverwrites
	) throws Throwable {
		MethodHandle a = plainWrite ? linkForce(owner, field, type, true) : linkConditionalBatch(owner, field, type, true);
		MethodHandle b = plainWrite ? linkForce(owner, field, type, true) : linkConditionalBatch(owner, field, type, true);
		MethodHandle loser = loserOverwrites ? linkForce(owner, field, type, true) : null;
		Field slot = owner.getDeclaredField(field);
		slot.setAccessible(true);

		int aWins = 0, bWins = 0, bothWins = 0, wrongFinal = 0;
		String firstBadFinal = "-";
		for (int round = 0; round < ROUNDS; round++) {
			slot.setInt(null, 0);
			CyclicBarrier barrier = new CyclicBarrier(2);
			AtomicInteger arrivals = new AtomicInteger();
			AtomicInteger success = new AtomicInteger();
			AtomicReference<String> winner = new AtomicReference<>("-");
			AtomicReference<Throwable> err = new AtomicReference<>();
			Thread ta = staticWriter("A", barrier, arrivals, success, winner, err, a, aValue, "A", plainWrite, loser);
			Thread tb = staticWriter("B", barrier, arrivals, success, winner, err, b, bValue, "B", plainWrite, loser);
			ta.start();
			tb.start();
			ta.join();
			tb.join();
			if (err.get() != null) throw new IllegalStateException("competitor threw", err.get());
			String won = winner.get();
			if (success.get() == 2) bothWins++;
			if (won.startsWith("A")) aWins++;
			if (won.startsWith("B")) bWins++;
			int finalValue = slot.getInt(null);
			int expected = won.startsWith("B") ? 200 : 100;
			if (finalValue != expected) {
				wrongFinal++;
				if ("-".equals(firstBadFinal)) firstBadFinal = "round " + round + ": winner=" + won + " final=" + finalValue;
			}
		}
		String row = field + "(static " + type.getSimpleName() + ")";
		out("race." + row + ".a_wins", aWins);
		out("race." + row + ".b_wins", bWins);
		out("race." + row + ".both_succeeded", bothWins);
		out("race." + row + ".wrong_final", wrongFinal);
		String label = "cas-race[" + row + "]";
		{
			check(bothWins == 0, label + ": at most one competitor won (both_succeeded=" + bothWins + ")");
			check(wrongFinal == 0, label + ": the surviving value is the winner's (" + firstBadFinal + ")");
			check(aWins > 0 && bWins > 0, label + ": both orders occurred (a=" + aWins + ", b=" + bWins + ")");
		}
	}

	private static Thread staticWriter(
	 String name, CyclicBarrier barrier, AtomicInteger arrivals, AtomicInteger success,
	 AtomicReference<String> winner, AtomicReference<Throwable> err,
	 MethodHandle handle, Object value, String tag, boolean forced, MethodHandle loser
	) {
		return new Thread(() -> {
			try {
				arrivals.incrementAndGet();
				barrier.await();
				boolean ok = (boolean) handle.invoke(value);
				if (forced) ok = true;   // control: an unconditional write always lands
				if (!ok && loser != null) {
					// control: write anyway, keep reporting the CAS outcome
					loser.invoke(value);
				}
				if (ok) {
					success.incrementAndGet();
					winner.compareAndSet("-", tag);
				}
			} catch (Throwable t) {
				err.compareAndSet(null, t);
			}
		}, "competitor-" + tag);
	}

	// ============================================================ leg 2: business wrote first

	/**
	 * The business thread stores a non-default value first; the production conditional write runs
	 * afterwards with the type default as its comparison basis. The field must keep the business
	 * value. The engine's {@code [written, skipped]} counter is recorded only as evidence that the
	 * write really was attempted and skipped.
	 */
	private static void casBusinessFirst() throws Throwable {
		Class<?> cas = Class.forName(CAS, true, InitFixCasProbe.class.getClassLoader());
		boolean force = "force-write".equals(control);
		out("mode", force ? "control: @RemoldReinit OVERWRITE-style unconditional write"
			: "production conditional CAS against the type default");

		businessRow(cas, "i", int.class, 42, 100, "ic.Cas#i", force);
		businessRow(cas, "l", long.class, 42L, 100L, "ic.Cas#l", force);
		businessRow(cas, "b", boolean.class, true, false, "ic.Cas#b", force);
		businessRow(cas, "f", float.class, 42.5f, 100.5f, "ic.Cas#f", force);
		businessRow(cas, "d", double.class, 42.5d, 100.5d, "ic.Cas#d", force);
		businessRow(cas, "o", Object.class, "biz", "init", "ic.Cas#o", force);
		negativeZeroRow(cas);
	}

	private static void businessRow(
	 Class<?> owner, String field, Class<?> type, Object businessValue, Object patchValue,
	 String counterKey, boolean force
	) throws Throwable {
		MethodHandle handle = force ? linkForce(owner, field, type, false) : linkConditional(owner, field, type, false);
		Field slot = owner.getDeclaredField(field);
		slot.setAccessible(true);

		int preserved = 0, overwritten = 0;
		for (int round = 0; round < ROUNDS; round++) {
			Object target = owner.getDeclaredConstructor().newInstance();
			slot.set(target, businessValue);            // business thread writes first (plain store)
			Object before = slot.get(target);
			handle.invoke(target, patchValue);          // InitFix patch runs afterwards
			Object after = slot.get(target);
			outOnce("business." + field + ".before.round0", render(before));
			if (sameValue(type, businessValue, after)) preserved++;
			else {
				overwritten++;
				outOnce("business." + field + ".first_overwrite", "patch value " + render(patchValue)
					+ " replaced the business value " + render(businessValue));
			}
		}
		long[] counters = counters(counterKey);
		out("business." + field + ".rounds", ROUNDS);
		out("business." + field + ".preserved", preserved);
		out("business." + field + ".overwritten", overwritten);
		out("business." + field + ".engine_written", counters == null ? -1 : counters[0]);
		out("business." + field + ".engine_skipped", counters == null ? -1 : counters[1]);

		String label = "business-first[" + field + "]";
		// Same oracle in both modes on purpose: the force-write control replaces the conditional write
		// with an unconditional one, so exactly this assertion has to break.
		check(preserved == ROUNDS, label + ": the business value survived the patch in every round ("
			+ preserved + "/" + ROUNDS + "; " + (overwritten > 0 ? "first overwrite: patch won" : "-") + ")");
	}

	/**
	 * {@code -0.0f} is the documented raw-bits case: its bit pattern is non-zero, so the production
	 * write must treat the field as already having a value and skip it.
	 */
	private static void negativeZeroRow(Class<?> owner) throws Throwable {
		MethodHandle handle = linkConditional(owner, "f", float.class, false);
		Field slot = owner.getDeclaredField("f");
		slot.setAccessible(true);
		Object target = owner.getDeclaredConstructor().newInstance();
		slot.setFloat(target, -0.0f);
		handle.invoke(target, 100.5f);
		float after = slot.getFloat(target);
		out("business.f.negative_zero_bits", Float.floatToRawIntBits(after));
		out("business.f.negative_zero_kept", after == -0.0f && Float.floatToRawIntBits(after) != 0);
		check(after == -0.0f && Float.floatToRawIntBits(after) != 0,
		 "business-first[f]: -0.0f has non-zero raw bits, so the conditional write must skip it"
			+ " (after=" + after + ", bits=" + Float.floatToRawIntBits(after) + ")");
	}

	// ============================================================ leg 3: real two-phase hot swap

	/**
	 * Real patch, real patch-generated writes: v1 {@code ic.Host} has no {@code added*} fields, v2 adds
	 * six of them with initializers. Between stage A and the patch, business threads write a different
	 * non-default value into the fresh slots of half of the published instances.
	 *
	 * <p>Terminal oracle: an untouched instance carries exactly the new initializer (the patch did not
	 * get silently dropped), a touched instance carries either the initializer or the business value,
	 * and no instance ever carries a third value.</p>
	 */
	private static void twoPhaseRace() throws Throwable {
		Class<?> host = Class.forName(HOST, true, InitFixCasProbe.class.getClassLoader());
		boolean noBusiness = "no-business".equals(control);
		boolean noPatch = "no-patch".equals(control);
		out("mode", noBusiness ? "control: no business writes during the round"
			: noPatch ? "control: the patch step is skipped (de-trigger for the initializer contract)"
			: "business writes between stage A and the patch");

		Object[] instances = new Object[INSTANCES];
		for (int i = 0; i < INSTANCES; i++) {
			instances[i] = host.getDeclaredConstructor().newInstance();
			// The engine enumerates live instances through LibTool's JVMTI scan or, when that native
			// library is absent (this probe process), through InstanceTracker - the same test-only
			// registration the other carriers use. Without it the patch would find no target and skip.
			InstanceTracker.register(instances[i]);
		}

		AtomicInteger bizWrites = new AtomicInteger();
		AtomicInteger[] writesPerInstance = new AtomicInteger[INSTANCES];
		for (int i = 0; i < INSTANCES; i++) writesPerInstance[i] = new AtomicInteger();
		Runnable window = () -> {
			if (noBusiness) return;
			try {
				Field fInt = host.getDeclaredField("added");
				Field fLong = host.getDeclaredField("addedLong");
				Field fBool = host.getDeclaredField("addedFlag");
				Field fFloat = host.getDeclaredField("addedFloat");
				Field fDouble = host.getDeclaredField("addedDouble");
				Field fRef = host.getDeclaredField("addedRef");
				for (Field f : new Field[]{fInt, fLong, fBool, fFloat, fDouble, fRef}) f.setAccessible(true);
				long deadline = System.nanoTime() + BIZ_WINDOW_MS * 1_000_000L;
				long startNs = System.nanoTime();
				long minWrites = 20L * TOUCHED;   // each touched instance is written many times
				List<Thread> threads = new ArrayList<>();
				for (int t = 0; t < 2; t++) {
					final int offset = t;
					threads.add(thread("business-" + t, () -> {
						while (System.nanoTime() < deadline || bizWrites.get() < minWrites) {
							for (int i = offset; i < TOUCHED; i += 2) {
								Object o = instances[i];
								try {
									fInt.setInt(o, 42);
									fLong.setLong(o, 42L);
									fBool.setBoolean(o, false);
									fFloat.setFloat(o, 42.5f);
									fDouble.setDouble(o, 42.5d);
									fRef.set(o, "biz");
								} catch (Throwable e) {
									threadError.compareAndSet(null, e);
									return;
								}
								bizWrites.incrementAndGet();
								writesPerInstance[i].incrementAndGet();
							}
						}
					}));
				}
				for (Thread th : threads) th.start();
				joinAll(threads.toArray(new Thread[0]));
				out("business.window_ms", (System.nanoTime() - startNs) / 1_000_000L);
			} catch (Throwable e) {
				threadError.compareAndSet(null, e);
			}
		};

		boolean twoPhase = hotSwap(host, window, noPatch);
		if (threadError.get() != null) throw new IllegalStateException("business thread threw", threadError.get());
		out("two_phase", twoPhase);
		out("business.writes", bizWrites.get());

		Field fInt = host.getDeclaredField("added");
		Field fLong = host.getDeclaredField("addedLong");
		Field fBool = host.getDeclaredField("addedFlag");
		Field fFloat = host.getDeclaredField("addedFloat");
		Field fDouble = host.getDeclaredField("addedDouble");
		Field fRef = host.getDeclaredField("addedRef");
		for (Field f : new Field[]{fInt, fLong, fBool, fFloat, fDouble, fRef}) f.setAccessible(true);

		int patchedClean = 0, carriedBusiness = 0, thirdValue = 0;
		String firstThird = "-";
		for (int i = 0; i < INSTANCES; i++) {
			Object o = instances[i];
			boolean touched = writesPerInstance[i].get() > 0;
			if (!touched) {
				boolean clean = fInt.getInt(o) == 100 && fLong.getLong(o) == 100L && fBool.getBoolean(o)
					&& fFloat.getFloat(o) == 100.5f && fDouble.getDouble(o) == 100.5d
					&& "init".equals(fRef.get(o));
				if (clean) patchedClean++;
				else thirdValue++;
				if (!clean && "-".equals(firstThird)) {
					firstThird = "instance " + i + " untouched but carries " + renderAll(fInt, fLong, fBool, fFloat, fDouble, fRef, o);
				}
				continue;
			}
			boolean ok = fieldOk(fInt.getInt(o), 100, 42)
			 && fieldOk(fLong.getLong(o), 100L, 42L)
			 && fieldOk(fBool.getBoolean(o), true, false)
			 && fieldOk(fFloat.getFloat(o), 100.5f, 42.5f)
			 && fieldOk(fDouble.getDouble(o), 100.5d, 42.5d)
			 && fieldOk(fRef.get(o), "init", "biz");
			if (ok) carriedBusiness++;
			else {
				thirdValue++;
				if ("-".equals(firstThird)) {
					firstThird = "instance " + i + " touched but carries " + renderAll(fInt, fLong, fBool, fFloat, fDouble, fRef, o);
				}
			}
		}
		out("instances.total", INSTANCES);
		out("instances.touched", TOUCHED);
		out("instances.patched_clean", patchedClean);
		out("instances.carried_business", carriedBusiness);
		out("instances.third_value", thirdValue);
		if (!"-".equals(firstThird)) out("instances.first_third", firstThird);
		long[] written = counters("ic.Host#added");
		if (written != null) {
			out("engine.written.added", written[0]);
			out("engine.skipped.added", written[1]);
		}

		String label = "two-phase-race";
		if (noPatch) {
			check(patchedClean == INSTANCES, label + " CONTROL: without the patch step no instance carries"
				+ " the new initializer (" + patchedClean + "/" + INSTANCES + "), so the initializer"
				+ " assertion is caused by the patch and not by the redefinition alone");
		} else if (noBusiness) {
			check(patchedClean == INSTANCES, label + " CONTROL: with no business writes every instance"
				+ " carries the new initializer (" + patchedClean + "/" + INSTANCES + ")");
		} else {
			check(bizWrites.get() > 0, label + ": business threads really wrote during the round ("
				+ bizWrites.get() + " writes)");
			check(thirdValue == 0, label + ": no instance carries a value outside {initializer, business}"
				+ " (" + (thirdValue == 0 ? "-" : firstThird) + ")");
			check(patchedClean + carriedBusiness == INSTANCES, label + ": every instance is accounted for ("
				+ (patchedClean + carriedBusiness) + "/" + INSTANCES + ")");
			check(carriedBusiness > 0, label + ": at least one business write survived the patch ("
				+ carriedBusiness + ")");
			check(patchedClean > 0, label + ": untouched instances were still patched to the initializer ("
				+ patchedClean + ")");
		}
	}

	private static boolean fieldOk(Object actual, Object init, Object biz) {
		return init.equals(actual) || biz.equals(actual);
	}

	private static String renderAll(Field fInt, Field fLong, Field fBool, Field fFloat, Field fDouble,
	                                Field fRef, Object o) {
		try {
			return "{added=" + fInt.getInt(o) + ", addedLong=" + fLong.getLong(o) + ", addedFlag="
				+ fBool.getBoolean(o) + ", addedFloat=" + fFloat.getFloat(o) + ", addedDouble="
				+ fDouble.getDouble(o) + ", addedRef=" + fRef.get(o) + "}";
		} catch (Throwable t) {
			return "<unreadable: " + t + ">";
		}
	}

	/**
	 * Drives the production pipeline for {@code host} from its v1 bytes to v2, with a race window.
	 * {@code skipPatch} drops only the patch step, which is the de-trigger control for the
	 * "initializer landed" assertion.
	 */
	private static boolean hotSwap(Class<?> host, Runnable window, boolean skipPatch) throws Exception {
		byte[] oldBytes = bytes("v1", host);
		byte[] newBytes = bytes("v2", host);
		boolean twoPhase = false;
		BatchReportScope.begin();
		try {
			RemoldAgent.bytecodeCache.put(host.getName(), newBytes);
			ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldBytes, newBytes);
			InitFix.transform(host, newBytes, diff);
			out("plan", String.valueOf(InitFix.getLastReport(host)));
			twoPhase = InitFix.requiresTwoPhase(host);
			if (skipPatch) out("patch", "skipped (de-trigger control)");
			if (twoPhase) {
				ProbeAgent.INST.redefineClasses(new ClassDefinition[]{
					new ClassDefinition(host, StageASkeleton.buildWithLiveConstructors(oldBytes, newBytes))
				});
				out("stageA", "ok");
				if (window != null) window.run();
				if (!skipPatch) {
					InitFix.afterRedefine(host);
					out("patch", "ok");
				}
			}
			ProbeAgent.INST.redefineClasses(new ClassDefinition[]{new ClassDefinition(host, newBytes)});
			out("stageC", "ok");
			if (!twoPhase) {
				if (window != null) window.run();
				if (!skipPatch) {
					InitFix.afterRedefine(host);
					out("patch", "ok");
				}
			}
			return twoPhase;
		} finally {
			if (BatchReportScope.isActive()) BatchReportScope.discard();
		}
	}

	// ============================================================ production call sites

	/** {@code KIND_CONDITIONAL} exactly as a patch links it (void desc, counter attached). */
	private static MethodHandle linkConditional(Class<?> owner, String field, Class<?> type, boolean isStatic)
	 throws Throwable {
		MethodType csType = isStatic
			? MethodType.methodType(void.class, type)
			: MethodType.methodType(void.class, owner, type);
		CallSite cs = HotswapBridge.bootstrap(MethodHandles.lookup(), field, csType,
			HotswapBridge.KIND_CONDITIONAL, isStatic ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD, owner, owner);
		return cs.getTarget();
	}

	/**
	 * {@code KIND_CONDITIONAL_BATCH}: the production variant whose linked type returns the CAS result.
	 * Used where the probe has to know per-competitor outcomes; the write itself is the same template.
	 */
	private static MethodHandle linkConditionalBatch(Class<?> owner, String field, Class<?> type, boolean isStatic)
	 throws Throwable {
		MethodType csType = isStatic
			? MethodType.methodType(boolean.class, type)
			: MethodType.methodType(boolean.class, owner, type);
		CallSite cs = HotswapBridge.bootstrap(MethodHandles.lookup(), field, csType,
			HotswapBridge.KIND_CONDITIONAL_BATCH, isStatic ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD, owner, owner);
		return cs.getTarget();
	}

	/** {@code KIND_FORCE}: the unconditional write used only by the carrier's negative controls. */
	private static MethodHandle linkForce(Class<?> owner, String field, Class<?> type, boolean isStatic)
	 throws Throwable {
		MethodType csType = isStatic
			? MethodType.methodType(boolean.class, type)
			: MethodType.methodType(boolean.class, owner, type);
		CallSite cs = HotswapBridge.bootstrap(MethodHandles.lookup(), field, csType,
			HotswapBridge.KIND_FORCE, isStatic ? Opcodes.PUTSTATIC : Opcodes.PUTFIELD, owner, owner);
		return cs.getTarget();
	}

	// ============================================================ harness

	private static long[] counters(String key) {
		Map<String, long[]> stats = HotswapBridge.drainConditionalStats();
		return stats == null ? null : stats.get(key);
	}

	private static byte[] bytes(String ver, Class<?> c) throws Exception {
		Path p = Path.of(System.getProperty("ic.fixtures", "b"))
		 .resolve(ver).resolve(c.getName().replace('.', '/') + ".class");
		return Files.readAllBytes(p);
	}

	private static boolean sameValue(Class<?> type, Object expected, Object actual) {
		if (expected == null || actual == null) return expected == actual;
		if (type == float.class) return Float.floatToRawIntBits((Float) expected) == Float.floatToRawIntBits((Float) actual);
		if (type == double.class) return Double.doubleToRawLongBits((Double) expected) == Double.doubleToRawLongBits((Double) actual);
		return expected.equals(actual);
	}

	private static String render(Object v) {
		if (v == null) return "null";
		if (v instanceof Float f) return f + "(bits " + Float.floatToRawIntBits(f) + ")";
		if (v instanceof Double d) return d + "(bits " + Double.doubleToRawLongBits(d) + ")";
		return String.valueOf(v);
	}

	private static Thread thread(String name, Runnable body) {
		Thread t = new Thread(() -> {
			try {
				body.run();
			} catch (Throwable e) {
				threadError.compareAndSet(null, e);
			}
		}, name);
		t.setDaemon(true);
		return t;
	}

	private static void joinAll(Thread... threads) {
		for (Thread t : threads) {
			try {
				t.join();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException("interrupted while joining " + t.getName(), e);
			}
		}
	}

	private static void outOnce(String key, String value) {
		if (!ONCE.contains(key)) {
			ONCE.add(key);
			out(key, value);
		}
	}

	private static final Set<String> ONCE = ConcurrentHashMap.newKeySet();

	private static void out(String key, Object value) {
		System.out.println("OBS " + key + " = " + value);
	}

	/** A failed assertion: the reason is printed once and the probe exits non-zero. */
	private static void check(boolean ok, String reason) {
		if (ok) {
			System.out.println("CHECK ok: " + reason);
			return;
		}
		System.out.println("CHECK FAILED: " + reason);
		System.exit(1);
	}

	private static void usage(String reason) {
		System.out.println("FAILURE " + reason);
		System.exit(2);
	}
}
