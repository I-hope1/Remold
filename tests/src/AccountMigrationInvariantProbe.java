import remold.migration.MigrationConfig;
import remold.migration.MigrationHandle;
import remold.migration.MigrationKey;
import remold.migration.MigrationReport;
import remold.migration.MigrationReport.Status;
import remold.migration.MigrationResult;
import remold.migration.RemoldMigrations;
import remold.ref.RemovedMemberReaders;
import remold.ref.RemovedMemberReaders.RemovedMember;
import remold.ref.RemovedMemberReaders.TypeInfo;
import remold.ref.migration.CustomMigrationEngine;
import remold.ref.migration.CustomMigrationEngine.GateVerdict;
import remold.ref.migration.CustomMigrationEngine.InstanceCollector;
import remold.ref.migration.CustomMigrationEngine.RedefineOp;
import remold.ref.migration.CustomMigrationEngine.SafetyGate;
import remold.ref.migration.SchemaFingerprint;
import remold.ref.migration.StageAMigrationSkeleton;
import remold.util.LibTool;

import javax.tools.DiagnosticCollector;
import javax.tools.FileObject;
import javax.tools.ForwardingJavaFileManager;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileManager;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.instrument.Instrumentation;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * End-to-end JBR verification of invariants {@code INV-01} .. {@code INV-08} on:
 * <pre>
 *   V1: Account { int balance; int reserved; String owner; }
 *   V2: Account { long available; long frozen; String owner; }
 *       available = (long) balance - (long) reserved
 *       frozen    = (long) reserved
 * </pre>
 */
public final class AccountMigrationInvariantProbe {

	private static final String ACCOUNT_NAME = "probe.inv.Account";
	private static final String ACCOUNT_INTERNAL = "probe/inv/Account";
	private static final String AUDITOR_NAME = "probe.inv.ExternalAuditor";
	private static final String AUDITOR_INTERNAL = "probe/inv/ExternalAuditor";

	private static final String ACCOUNT_V1_SRC = """
		package probe.inv;
		public class Account {
			public static int migrateCalls = 0;
			public int balance;
			public int reserved;
			public String owner;

			public Account(int balance, int reserved, String owner) {
				this.balance = balance;
				this.reserved = reserved;
				this.owner = owner;
			}

			public String summary() {
				return "V1:" + owner + ":bal=" + balance + ":res=" + reserved;
			}
		}
		""";

	private static final String ACCOUNT_V2_INLINE_SRC = """
		package probe.inv;
		import remold.annotation.RemoldMigration;
		import remold.migration.MigrationContext;
		import remold.migration.MigrationResult;
		import remold.migration.OldStateSnapshot;
		public class Account {
			public static int migrateCalls = 0;
			public long available;
			public long frozen;
			public String owner;

			public Account(int balance, int reserved, String owner) {
				this.available = (long) balance - (long) reserved;
				this.frozen = (long) reserved;
				this.owner = owner;
			}

			@RemoldMigration(
				reads  = { "balance:I", "reserved:I" },
				writes = { "available:J", "frozen:J" }
			)
			private static MigrationResult migrateV1ToV2(OldStateSnapshot old, MigrationContext ctx) {
				migrateCalls++;
				long bal = old.getInt("balance");
				long res = old.getInt("reserved");
				return MigrationResult.builder()
					.setLong("available", bal - res)
					.setLong("frozen", res)
					.build();
			}

			public String summary() {
				return "V2:" + owner + ":avail=" + available + ":frozen=" + frozen;
			}
		}
		""";

	private static final String ACCOUNT_V2_PLAIN_SRC = """
		package probe.inv;
		public class Account {
			public static int migrateCalls = 0;
			public long available;
			public long frozen;
			public String owner;

			public Account(int balance, int reserved, String owner) {
				this.available = (long) balance - (long) reserved;
				this.frozen = (long) reserved;
				this.owner = owner;
			}

			public String summary() {
				return "V2:" + owner + ":avail=" + available + ":frozen=" + frozen;
			}
		}
		""";

	private static final String AUDITOR_OLD_SRC = """
		package probe.inv;
		public class ExternalAuditor {
			public static int peekBalance(Account a) { return a.balance; }
		}
		""";

	private static final String AUDITOR_NEW_SRC = """
		package probe.inv;
		public class ExternalAuditor {
			public static long peekTotal(Account a) { return a.available + a.frozen; }
		}
		""";

	private static final class Holder {
		volatile Object ref;
	}

	private static int failures;
	private static Instrumentation inst;
	private static byte[] v1Bytes;
	private static byte[] v2InlineBytes;
	private static byte[] v2PlainBytes;
	private static byte[] auditorOldBytes;
	private static byte[] auditorNewBytes;

	public static void main(String[] args) throws Exception {
		inst = P05Agent.instrumentation();
		System.out.println("=== Account Migration Invariant Probe (INV-01 .. INV-08) ===");
		System.out.printf(Locale.ROOT, "   java.version=%s  libtool=%s%n",
			System.getProperty("java.version"),
			System.getProperty("remold.path.libtool", "<default>"));
		check("P05Agent instrumentation attached", inst != null);
		check("native LibTool initialized", LibTool.initialized() || LibTool.tryInit());

		Map<String, byte[]> c1 = compileAll(Map.of(ACCOUNT_NAME, ACCOUNT_V1_SRC, AUDITOR_NAME, AUDITOR_OLD_SRC));
		Map<String, byte[]> c2Inline = compileAll(Map.of(ACCOUNT_NAME, ACCOUNT_V2_INLINE_SRC, AUDITOR_NAME, AUDITOR_NEW_SRC));
		Map<String, byte[]> c2Plain = compileAll(Map.of(ACCOUNT_NAME, ACCOUNT_V2_PLAIN_SRC));
		v1Bytes = c1.get(ACCOUNT_NAME);
		auditorOldBytes = c1.get(AUDITOR_NAME);
		v2InlineBytes = c2Inline.get(ACCOUNT_NAME);
		auditorNewBytes = c2Inline.get(AUDITOR_NAME);
		v2PlainBytes = c2Plain.get(ACCOUNT_NAME);

		verifyInv01To04And08HappyPath();
		gcUntilNoLoaded(ACCOUNT_NAME);
		verifyInv05CrossClassLoaderAndClassIsolation();
		gcUntilNoLoaded(ACCOUNT_NAME);
		verifyInv06And08FailureSemantics();
		gcUntilNoLoaded(ACCOUNT_NAME);
		verifyInv07NoGcRootLeakOrHeapCorruption();

		check("final JVMTI taggedObjectCount == 0", LibTool.taggedObjectCount() == 0);
		System.out.println("\n=== ACCOUNT INVARIANT PROBE SUMMARY: "
			+ (failures == 0 ? "ALL 8 INVARIANTS PASSED" : failures + " CHECK(S) FAILED") + " ===");
		if (failures != 0) System.exit(1);
	}

	/**
	 * Verifies:
	 * - INV-01: in-place identity preserved (==, IdentityHashMap, identityHashCode, holder ref)
	 * - INV-02: untouched field `owner` (exact String ref == and null) never corrupted
	 * - INV-03: pre-migration state read accurately (normal, zero, negative avail, 32-bit int overflow widened to long)
	 * - INV-04: no accidental duplicate execution within round or on repeat same-schema call
	 * - INV-08: MigrationReport matches ground-truth heap & class state field-for-field
	 */
	private static void verifyInv01To04And08HappyPath() throws Exception {
		System.out.println("\n--- [INV-01 / INV-02 / INV-03 / INV-04 / INV-08] Account V1 -> V2 Happy Path ---");
		ClassLoader loader = new SingleMapClassLoader(Map.of(ACCOUNT_NAME, v1Bytes));
		Class<?> cls = Class.forName(ACCOUNT_NAME, true, loader);
		Constructor<?> ctor = cls.getConstructor(int.class, int.class, String.class);
		Method summary = cls.getMethod("summary");

		int[][] inputs = {
			{ 1000, 350 },                        // normal -> avail=650, frozen=350
			{ 0, 0 },                             // zero -> avail=0, frozen=0
			{ 100, 250 },                         // negative available -> avail=-150, frozen=250
			{ Integer.MAX_VALUE, -100 },          // 32-bit int overflow -> 2147483747L, -100L
			{ Integer.MIN_VALUE, 100 },           // 32-bit int underflow -> -2147483748L, 100L
			{ 42, 42 }                            // zero available with non-zero frozen -> 0L, 42L
		};
		// Use non-interned String instances so reference identity `==` detects any unintended replacement!
		String[] owners = {
			new String("alice"),
			new String("bob"),
			new String("charlie"),
			new String("max-overflow"),
			new String("min-underflow"),
			null
		};

		List<Object> accounts = new ArrayList<>();
		IdentityHashMap<Object, Integer> idMap = new IdentityHashMap<>();
		int[] idHashes = new int[inputs.length];
		Holder[] holders = new Holder[inputs.length];

		for (int i = 0; i < inputs.length; i++) {
			Object acc = ctor.newInstance(inputs[i][0], inputs[i][1], owners[i]);
			accounts.add(acc);
			idMap.put(acc, i);
			idHashes[i] = System.identityHashCode(acc);
			holders[i] = new Holder();
			holders[i].ref = acc;
		}
		// Pre-migration baseline check.
		check("[INV-03] V1 baseline summary matches", "V1:alice:bal=1000:res=350".equals(summary.invoke(accounts.get(0))));

		List<Object> windowAccounts = new ArrayList<>();
		String winOwner = new String("window-user");
		SafetyGate cleanGate = buildReadersGate(v1Bytes, v2InlineBytes, auditorNewBytes);

		MigrationReport report = CustomMigrationEngine.execute(
			cls, v1Bytes, v2InlineBytes, null, cleanGate,
			RedefineOp.of(inst), InstanceCollector.defaultNative(),
			() -> {
				try {
					// Create 2 Stage-A window instances (including (0, 0) whose available==0L && frozen==0L!).
					windowAccounts.add(ctor.newInstance(500, 100, winOwner));
					windowAccounts.add(ctor.newInstance(0, 0, new String("window-zero")));
				} catch (Exception e) {
					throw new RuntimeException(e);
				}
			}
		);

		// INV-08: Diagnostic report vs real Class & Heap state.
		check("[INV-08] report status == APPLIED (" + report + ")", report.status() == Status.APPLIED);
		check("[INV-08] report schemas match canonical fingerprints",
			report.fromSchema().equals(SchemaFingerprint.compute(v1Bytes))
				&& report.toSchema().equals(SchemaFingerprint.compute(v2InlineBytes)));
		check("[INV-08] report stageA==true, stageC==true matches actual class schema (old fields dropped)",
			report.stageAApplied() && report.stageCApplied()
				&& fieldAbsent(cls, "balance")
				&& fieldAbsent(cls, "reserved")
				&& fieldAbsent(cls, StageAMigrationSkeleton.markerFieldName(cls)));

		Field fAvail = cls.getField("available");
		Field fFrozen = cls.getField("frozen");
		Field fOwner = cls.getField("owner");

		int actualMigrated = 0;
		for (int i = 0; i < inputs.length; i++) {
			Object acc = accounts.get(i);
			long expectedAvail = (long) inputs[i][0] - (long) inputs[i][1];
			long expectedFrozen = (long) inputs[i][1];
			long actualAvail = fAvail.getLong(acc);
			long actualFrozen = fFrozen.getLong(acc);
			Object actualOwner = fOwner.get(acc);

			// INV-01: In-place identity preserved.
			boolean sameIdentity = (acc == holders[i].ref)
				&& Integer.valueOf(i).equals(idMap.get(acc))
				&& System.identityHashCode(acc) == idHashes[i];
			if (!sameIdentity) fail("[INV-01] object identity changed for index " + i);

			// INV-02: Untouched `owner` field exact reference identity preserved.
			if (actualOwner != owners[i]) {
				fail("[INV-02] untouched field owner corrupted at index " + i + ": " + actualOwner);
			}

			// INV-03: Exact long widening arithmetic + conservation invariant (available + frozen == balance).
			if (actualAvail == expectedAvail && actualFrozen == expectedFrozen
				&& (actualAvail + actualFrozen) == (long) inputs[i][0]) {
				actualMigrated++;
			} else {
				fail("[INV-03] wrong migrated values at index " + i
					+ ": got (" + actualAvail + "," + actualFrozen + "), expected ("
					+ expectedAvail + "," + expectedFrozen + ")");
			}
		}
		check("[INV-01] all 6 pre-existing accounts preserved exact object identity (==, IdentityHashMap, hash)",
			failures == 0);
		check("[INV-02] untouched String owner preserved exact reference identity (including null)",
			fOwner.get(accounts.get(0)) == owners[0] && fOwner.get(accounts.get(5)) == null);
		check("[INV-03] all 6 accounts (incl. int overflow/underflow) satisfy avail=bal-res & avail+frozen==bal",
			actualMigrated == inputs.length);
		check("[INV-03] V2 summary() returns migrated business view",
			"V2:alice:avail=650:frozen=350".equals(summary.invoke(accounts.get(0)))
				&& "V2:max-overflow:avail=2147483747:frozen=-100".equals(summary.invoke(accounts.get(3))));

		// Window instances check + INV-04 execution cardinality.
		check("[INV-04] window instances kept V2 ctor state",
			fAvail.getLong(windowAccounts.get(0)) == 400L
				&& fFrozen.getLong(windowAccounts.get(0)) == 100L
				&& fOwner.get(windowAccounts.get(0)) == winOwner
				&& fAvail.getLong(windowAccounts.get(1)) == 0L
				&& fFrozen.getLong(windowAccounts.get(1)) == 0L);

		int callsAfterRound1 = cls.getField("migrateCalls").getInt(null);
		check("[INV-04] migrateV1ToV2 ran exactly 6 times (once per pre-existing, 0 for window)",
			callsAfterRound1 == inputs.length);
		check("[INV-08] report counts match ground truth (scanned=8, windowSkipped=2, migrated=6, failed=0)",
			report.totalScanned() == 8 && report.windowSkipped() == 2
				&& report.migratedCount() == actualMigrated && report.failedCount() == 0);

		// INV-04 repeat check: mutating live state then re-invoking on V2 -> V2 must NOT re-run migration!
		fAvail.setLong(accounts.get(0), 99999L);
		MigrationReport repeatReport = CustomMigrationEngine.execute(cls, v2InlineBytes, v2InlineBytes, inst);
		check("[INV-04] repeat V2->V2 does not re-execute migration (calls stayed 6, live 99999 untouched)",
			(repeatReport.status() == Status.REJECTED_SCHEMA_MISMATCH || repeatReport.status() == Status.NO_MIGRATION)
				&& cls.getField("migrateCalls").getInt(null) == inputs.length
				&& fAvail.getLong(accounts.get(0)) == 99999L);
	}

	/**
	 * Verifies INV-05:
	 * - Two separate ClassLoaders loading the exact same binary name `probe.inv.Account` do not cross-talk;
	 * - A different class in the same ClassLoader is untouched;
	 * - Sequential migration rounds do not bleed state across loaders.
	 */
	private static void verifyInv05CrossClassLoaderAndClassIsolation() throws Exception {
		System.out.println("\n--- [INV-05] Cross-ClassLoader & Cross-Class Isolation ---");
		String siblingName = "probe.inv.OtherAccount";
		byte[] siblingBytes = compileAll(Map.of(siblingName, """
			package probe.inv;
			public class OtherAccount {
				public int balance = 777;
				public int reserved = 77;
				public String owner = "sibling";
			}
			""")).get(siblingName);

		ClassLoader loaderA = new SingleMapClassLoader(Map.of(ACCOUNT_NAME, v1Bytes, siblingName, siblingBytes));
		ClassLoader loaderB = new SingleMapClassLoader(Map.of(ACCOUNT_NAME, v1Bytes));

		Class<?> clsA = Class.forName(ACCOUNT_NAME, true, loaderA);
		Class<?> clsB = Class.forName(ACCOUNT_NAME, true, loaderB);
		Class<?> siblingCls = Class.forName(siblingName, true, loaderA);

		Object accA1 = clsA.getConstructor(int.class, int.class, String.class).newInstance(1000, 200, "A-1");
		Object accA2 = clsA.getConstructor(int.class, int.class, String.class).newInstance(500, 50, "A-2");
		Object accB1 = clsB.getConstructor(int.class, int.class, String.class).newInstance(9000, 1000, "B-1");
		Object siblingInst = siblingCls.getConstructor().newInstance();

		String fromFp = SchemaFingerprint.compute(v1Bytes);
		String toFp = SchemaFingerprint.compute(v2PlainBytes);
		AtomicInteger loaderACalls = new AtomicInteger();

		// Register programmatic migration ONLY for loaderA!
		try (MigrationHandle ignored = RemoldMigrations.register(
			loaderA, ACCOUNT_NAME,
			MigrationKey.of(fromFp, toFp, Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> {
				loaderACalls.incrementAndGet();
				long b = old.getInt("balance");
				long r = old.getInt("reserved");
				return MigrationResult.builder().setLong("available", b - r).setLong("frozen", r).build();
			}
		)) {
			// Verify loaderB cannot see loaderA's registry entry at all!
			check("[INV-05] loaderB registry lookup does not pick up loaderA's binding",
				RemoldMigrations.lookup(loaderB, ACCOUNT_NAME).isEmpty());

			// Pre-flight Cross-ClassLoader Conflict Gate blocks structural redefine while BOTH loaderA & loaderB
			// define probe.inv.Account (preventing JBR Dictionary::update_klass poisoning)!
			SafetyGate cleanGate = buildReadersGate(v1Bytes, v2PlainBytes, auditorNewBytes);
			MigrationReport rConflict = CustomMigrationEngine.execute(
				clsA, v1Bytes, v2PlainBytes, null, cleanGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[INV-05] pre-flight cross-loader gate rejects simultaneous same-named Account across loaderA/loaderB ("
				+ rConflict.status() + ")",
				rConflict.status() == Status.REJECTED_CROSS_LOADER_CONFLICT
					&& !rConflict.stageAApplied() && loaderACalls.get() == 0);

			// Drop loaderB and unload it; once only loaderA defines probe.inv.Account, migration succeeds cleanly!
			accB1 = null;
			clsB = null;
			loaderB = null;
			gcUntilAtMostOneLoaded(ACCOUNT_NAME);

			MigrationReport rA = CustomMigrationEngine.execute(
				clsA, v1Bytes, v2PlainBytes, null, cleanGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			check("[INV-05] after loaderB unload, loaderA migrated its own 2 instances cleanly (scanned="
				+ rA.totalScanned() + ")",
				rA.status() == Status.APPLIED && rA.totalScanned() == 2 && rA.migratedCount() == 2
					&& loaderACalls.get() == 2);
			check("[INV-05] loaderA instances migrated cleanly",
				clsA.getField("available").getLong(accA1) == 800L
					&& clsA.getField("frozen").getLong(accA1) == 200L
					&& clsA.getField("available").getLong(accA2) == 450L);

			// Sibling class MUST remain completely untouched on V1!
			check("[INV-05] sibling OtherAccount in loaderA stayed completely untouched",
				siblingCls.getField("balance").getInt(siblingInst) == 777
					&& "sibling".equals(siblingCls.getField("owner").get(siblingInst)));
		}
	}

	/**
	 * Verifies INV-06 & INV-08:
	 * 1. Strict mode business failure -> 0 instances written, Stage A kept, report matches heap;
	 * 2. Chunked opt-in partial failure -> healthy instances migrated, failed instances stay 0, report counts match heap;
	 * 3. Out-of-batch reader blocks deletion -> REJECTED_SAFETY_GATE, 0 calls, V1 untouched.
	 */
	private static void verifyInv06And08FailureSemantics() throws Exception {
		System.out.println("\n--- [INV-06 / INV-08] Failure Semantics & Report Ground-Truth Consistency ---");
		verifyInv06StrictCase();
		gcUntilNoLoaded(ACCOUNT_NAME);
		verifyInv06ChunkedCase();
		gcUntilNoLoaded(ACCOUNT_NAME);
		verifyInv06BlockedCase();
	}

	private static void verifyInv06StrictCase() throws Exception {
		String fromFp = SchemaFingerprint.compute(v1Bytes);
		String toFp = SchemaFingerprint.compute(v2PlainBytes);
		SafetyGate cleanGate = buildReadersGate(v1Bytes, v2PlainBytes, auditorNewBytes);

		// Case 1: Strict pre-compute failure on bad negative reserved -> 0 instances written!
		ClassLoader strictLoader = new SingleMapClassLoader(Map.of(ACCOUNT_NAME, v1Bytes));
		Class<?> strictCls = Class.forName(ACCOUNT_NAME, true, strictLoader);
		Constructor<?> strictCtor = strictCls.getConstructor(int.class, int.class, String.class);
		List<Object> strictList = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			int res = (i == 4) ? -50 : i * 10; // index 4 violates business rule reserved >= 0
			strictList.add(strictCtor.newInstance(1000, res, "strict-" + i));
		}
		try (MigrationHandle ignored = RemoldMigrations.register(
			strictLoader, ACCOUNT_NAME,
			MigrationKey.of(fromFp, toFp, Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> {
				int res = old.getInt("reserved");
				if (res < 0) throw new IllegalArgumentException("Negative reserved not allowed: " + res);
				long bal = old.getInt("balance");
				return MigrationResult.builder().setLong("available", bal - res).setLong("frozen", res).build();
			}
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				strictCls, v1Bytes, v2PlainBytes, null, cleanGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			Field fAvail = strictCls.getField("available");
			Field fFrozen = strictCls.getField("frozen");
			int actualNonZero = 0;
			for (Object o : strictList) {
				if (fAvail.getLong(o) != 0L || fFrozen.getLong(o) != 0L) actualNonZero++;
			}
			check("[INV-06/08] strict failure: status==ABORTED_EXECUTION, stageA=true, stageC=false, 0 heap writes",
				r.status() == Status.ABORTED_EXECUTION && r.stageAApplied() && !r.stageCApplied()
					&& r.migratedCount() == 0 && actualNonZero == 0);
			check("[INV-06] V1 summary() still works safely at Stage A after abort",
				"V1:strict-0:bal=1000:res=0".equals(strictCls.getMethod("summary").invoke(strictList.get(0))));
		}
	}

	private static void verifyInv06ChunkedCase() throws Exception {
		String fromFp = SchemaFingerprint.compute(v1Bytes);
		String toFp = SchemaFingerprint.compute(v2PlainBytes);
		SafetyGate cleanGate = buildReadersGate(v1Bytes, v2PlainBytes, auditorNewBytes);

		// Case 2: Chunked opt-in mode with 2 invalid accounts out of 10 -> PARTIAL_COMMIT, exact ground truth!
		ClassLoader chunkLoader = new SingleMapClassLoader(Map.of(ACCOUNT_NAME, v1Bytes));
		Class<?> chunkCls = Class.forName(ACCOUNT_NAME, true, chunkLoader);
		Constructor<?> chunkCtor = chunkCls.getConstructor(int.class, int.class, String.class);
		List<Object> chunkList = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			int res = (i == 2 || i == 7) ? -1 : 100;
			chunkList.add(chunkCtor.newInstance(500 + i * 10, res, "chunk-" + i));
		}
		MigrationConfig chunkCfg = MigrationConfig.builder().chunked(true).chunkSize(4).maxFailuresPerRound(5).build();
		try (MigrationHandle ignored = RemoldMigrations.register(
			chunkLoader, ACCOUNT_NAME,
			MigrationKey.of(fromFp, toFp, Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> {
				int res = old.getInt("reserved");
				if (res < 0) throw new IllegalArgumentException("Negative reserved");
				long bal = old.getInt("balance");
				return MigrationResult.builder().setLong("available", bal - res).setLong("frozen", res).build();
			}, chunkCfg
		)) {
			MigrationReport r = CustomMigrationEngine.execute(
				chunkCls, v1Bytes, v2PlainBytes, null, cleanGate, RedefineOp.of(inst),
				InstanceCollector.defaultNative(), null
			);
			Field fAvail = chunkCls.getField("available");
			Field fFrozen = chunkCls.getField("frozen");
			int actualMigrated = 0;
			int actualZero = 0;
			for (int i = 0; i < 10; i++) {
				long av = fAvail.getLong(chunkList.get(i));
				long fr = fFrozen.getLong(chunkList.get(i));
				if (i == 2 || i == 7) {
					if (av == 0L && fr == 0L) actualZero++;
				} else if (av == (500L + i * 10L - 100L) && fr == 100L) {
					actualMigrated++;
				}
			}
			check("[INV-06/08] chunked partial failure: report(migrated=8,failed=2) matches real heap(8,2)",
				r.status() == Status.PARTIAL_COMMIT
					&& r.migratedCount() == 8 && r.failedCount() == 2
					&& actualMigrated == 8 && actualZero == 2);
		}
	}

	private static void verifyInv06BlockedCase() throws Exception {
		// Case 3: Out-of-batch ExternalAuditor still reading Account.balance -> REJECTED_SAFETY_GATE!
		ClassLoader blockedLoader = new SingleMapClassLoader(Map.of(ACCOUNT_NAME, v1Bytes));
		Class<?> blockedCls = Class.forName(ACCOUNT_NAME, true, blockedLoader);
		Object blockedAcc = blockedCls.getConstructor(int.class, int.class, String.class)
			.newInstance(300, 50, "blocked");
		SafetyGate blockedGate = buildReadersGate(v1Bytes, v2InlineBytes, auditorOldBytes);
		MigrationReport blockedReport = CustomMigrationEngine.execute(
			blockedCls, v1Bytes, v2InlineBytes, null, blockedGate, RedefineOp.of(inst),
			InstanceCollector.defaultNative(), null
		);
		check("[INV-06/08] out-of-batch reader triggers REJECTED_SAFETY_GATE, 0 calls, V1 intact",
			blockedReport.status() == Status.REJECTED_SAFETY_GATE
				&& !blockedReport.stageAApplied()
				&& blockedCls.getField("migrateCalls").getInt(null) == 0
				&& "V1:blocked:bal=300:res=50".equals(blockedCls.getMethod("summary").invoke(blockedAcc)));
	}

	/**
	 * Verifies INV-07:
	 * - Zero lingering JVMTI tags;
	 * - Full GC cycles after migration succeed with zero heap/oop corruption;
	 * - Even while keeping the returned MigrationReport strongly referenced, dropping the migrated
	 *   Account instance, Class, and ClassLoader allows GC to collect ALL THREE (zero GC root leak!).
	 */
	private static final class EphemeralOutcome {
		final WeakReference<ClassLoader> weakLoader;
		final WeakReference<Class<?>> weakClass;
		final WeakReference<Object> weakInstance;
		final MigrationReport report;

		EphemeralOutcome(WeakReference<ClassLoader> weakLoader, WeakReference<Class<?>> weakClass,
		                 WeakReference<Object> weakInstance, MigrationReport report) {
			this.weakLoader = weakLoader;
			this.weakClass = weakClass;
			this.weakInstance = weakInstance;
			this.report = report;
		}
	}

	/** Isolated helper frame so no local variable slot can pin ephemeralLoader/cls/acc on the caller's stack. */
	private static EphemeralOutcome runEphemeralMigration() throws Exception {
		ClassLoader ephemeralLoader = new SingleMapClassLoader(Map.of(ACCOUNT_NAME, v1Bytes));
		Class<?> cls = Class.forName(ACCOUNT_NAME, true, ephemeralLoader);
		Object acc = cls.getConstructor(int.class, int.class, String.class)
			.newInstance(12345, 2345, new String("ephemeral-owner"));

		String fromFp = SchemaFingerprint.compute(v1Bytes);
		String toFp = SchemaFingerprint.compute(v2PlainBytes);
		// Register WITHOUT closing the handle: WeakHashMap MUST still allow GC once loader is unreachable!
		RemoldMigrations.register(
			ephemeralLoader, ACCOUNT_NAME,
			MigrationKey.of(fromFp, toFp, Set.of("balance:I", "reserved:I"), Set.of("available:J", "frozen:J")),
			(old, ctx) -> {
				long b = old.getInt("balance");
				long r = old.getInt("reserved");
				return MigrationResult.builder().setLong("available", b - r).setLong("frozen", r).build();
			}
		);
		SafetyGate cleanGate = buildReadersGate(v1Bytes, v2PlainBytes, auditorNewBytes);
		MigrationReport retainedReport = CustomMigrationEngine.execute(
			cls, v1Bytes, v2PlainBytes, null, cleanGate, RedefineOp.of(inst),
			InstanceCollector.defaultNative(), null
		);
		check("[INV-07] ephemeral migration succeeded", retainedReport.status() == Status.APPLIED);

		// Exercise GC while object is alive -> verifies oop map integrity & no heap corruption!
		System.gc();
		check("[INV-07] live migrated Account survives GC with intact fields & owner",
			cls.getField("available").getLong(acc) == 10000L
				&& cls.getField("frozen").getLong(acc) == 2345L
				&& "ephemeral-owner".equals(cls.getField("owner").get(acc)));

		return new EphemeralOutcome(
			new WeakReference<>(ephemeralLoader),
			new WeakReference<>(cls),
			new WeakReference<>(acc),
			retainedReport
		);
	}

	private static void verifyInv07NoGcRootLeakOrHeapCorruption() throws Exception {
		System.out.println("\n--- [INV-07] Zero GC Root Leak & Post-Migration GC Heap Integrity ---");
		EphemeralOutcome out = runEphemeralMigration();
		MigrationReport retainedReport = out.report; // Deliberately kept alive (Invariant 3)!

		// Force GC cycles + allocation pressure to trigger class unloading while retainedReport stays alive.
		for (int i = 0; i < 30 && (out.weakInstance.get() != null || out.weakClass.get() != null || out.weakLoader.get() != null); i++) {
			byte[] pressure = new byte[1024 * 1024];
			if (pressure.length == 0) System.out.println(pressure.length);
			System.gc();
			Thread.sleep(20);
		}

		// Diagnostic output if anything survived GC: use LibTool.getStrongReferrersAsWeak!
		if (out.weakInstance.get() != null) {
			System.err.println("   [DIAG] surviving instance referrers: "
				+ LibTool.getStrongReferrersAsWeak(out.weakInstance.get()));
		}
		if (out.weakLoader.get() != null) {
			System.err.println("   [DIAG] surviving loader referrers: "
				+ LibTool.getStrongReferrersAsWeak(out.weakLoader.get()));
		}

		check("[INV-07] zero lingering JVMTI tags", LibTool.taggedObjectCount() == 0);
		check("[INV-07] migrated Account instance reclaimed by GC while MigrationReport stays alive",
			out.weakInstance.get() == null);
		check("[INV-07] migrated Account Class<?> reclaimed by GC while MigrationReport stays alive",
			out.weakClass.get() == null);
		check("[INV-07] ephemeral ClassLoader reclaimed by GC despite unclosed registry entry",
			out.weakLoader.get() == null);
		check("[INV-07] retained MigrationReport still readable after class unloading",
			retainedReport.status() == Status.APPLIED && retainedReport.migratedCount() == 1);
	}

	// ---- Helpers ----

	private static SafetyGate buildReadersGate(byte[] oldAcc, byte[] newAcc, byte[] auditorBytes) {
		return diff -> {
			if (!diff.typeChanged().isEmpty()) {
				return GateVerdict.reject("Field type change forbidden: " + diff.typeChanged().keySet());
			}
			if (diff.removed().isEmpty()) return GateVerdict.pass();
			Map<String, TypeInfo> preWorld = RemovedMemberReaders.universe(Map.of(
				ACCOUNT_INTERNAL, oldAcc,
				AUDITOR_INTERNAL, auditorBytes
			));
			Map<String, TypeInfo> postWorld = RemovedMemberReaders.universe(Map.of(
				ACCOUNT_INTERNAL, newAcc,
				AUDITOR_INTERNAL, auditorBytes
			));
			List<RemovedMember> removed = new ArrayList<>();
			for (SchemaFingerprint.FieldSpec f : diff.removed().values()) {
				removed.add(new RemovedMember(ACCOUNT_INTERNAL, f.name(), f.desc(), true, false, false));
			}
			RemovedMemberReaders.Result res = RemovedMemberReaders.find(
				preWorld, postWorld,
				Map.of(AUDITOR_INTERNAL, auditorBytes, ACCOUNT_INTERNAL, newAcc),
				removed
			);
			if (!res.isConclusiveFor(ACCOUNT_INTERNAL)) {
				return GateVerdict.reject("RemovedMemberReaders inconclusive");
			}
			if (res.hasReaders()) {
				return GateVerdict.reject("Out-of-batch reader hits: " + res.hits());
			}
			return GateVerdict.waiveNoReaders("RemovedMemberReaders verified 0 out-of-batch readers");
		};
	}

	private static boolean fieldAbsent(Class<?> cls, String name) {
		try {
			cls.getDeclaredField(name);
			return false;
		} catch (NoSuchFieldException expected) {
			return true;
		}
	}

	private static void gcUntilNoLoaded(String className) throws Exception {
		for (int i = 0; i < 40 && countLoaded(className) > 0; i++) {
			byte[] p = new byte[512 * 1024];
			if (p.length == 0) System.out.print("");
			System.gc();
			Thread.sleep(15);
		}
	}

	private static void gcUntilAtMostOneLoaded(String className) throws Exception {
		for (int i = 0; i < 40 && countLoaded(className) > 1; i++) {
			byte[] p = new byte[512 * 1024];
			if (p.length == 0) System.out.print("");
			System.gc();
			Thread.sleep(15);
		}
	}

	private static int countLoaded(String className) {
		int n = 0;
		for (Class<?> c : inst.getAllLoadedClasses()) {
			if (className.equals(c.getName())) n++;
		}
		return n;
	}

	private static final class SingleMapClassLoader extends ClassLoader {
		private final Map<String, byte[]> classes;

		SingleMapClassLoader(Map<String, byte[]> classes) {
			super(AccountMigrationInvariantProbe.class.getClassLoader());
			this.classes = classes;
		}

		@Override
		protected Class<?> findClass(String name) throws ClassNotFoundException {
			byte[] bytes = classes.get(name);
			if (bytes != null) return defineClass(name, bytes, 0, bytes.length);
			return super.findClass(name);
		}
	}

	private static Map<String, byte[]> compileAll(Map<String, String> sources) throws Exception {
		JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
		DiagnosticCollector<JavaFileObject> diags = new DiagnosticCollector<>();
		StandardJavaFileManager std = compiler.getStandardFileManager(diags, Locale.ROOT, StandardCharsets.UTF_8);
		Map<String, ByteArrayOutputStream> out = new LinkedHashMap<>();
		JavaFileManager fm = new ForwardingJavaFileManager<>(std) {
			@Override
			public JavaFileObject getJavaFileForOutput(
				Location location, String name, JavaFileObject.Kind kind, FileObject sibling
			) {
				ByteArrayOutputStream baos = new ByteArrayOutputStream();
				out.put(name, baos);
				return new SimpleJavaFileObject(
					URI.create("mem:///" + name.replace('.', '/') + kind.extension), kind
				) {
					@Override public OutputStream openOutputStream() { return baos; }
				};
			}
		};
		List<JavaFileObject> units = new ArrayList<>();
		for (Map.Entry<String, String> e : sources.entrySet()) {
			units.add(new SimpleJavaFileObject(
				URI.create("string:///" + e.getKey().replace('.', '/') + ".java"), JavaFileObject.Kind.SOURCE
			) {
				@Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return e.getValue(); }
			});
		}
		Boolean ok = compiler.getTask(null, fm, diags, List.of("-g", "-proc:none"), null, units).call();
		try { fm.close(); } catch (IOException ignored) { }
		if (!Boolean.TRUE.equals(ok)) {
			throw new IllegalStateException("Compilation failed: " + diags.getDiagnostics());
		}
		Map<String, byte[]> result = new LinkedHashMap<>();
		for (Map.Entry<String, ByteArrayOutputStream> e : out.entrySet()) {
			result.put(e.getKey(), e.getValue().toByteArray());
		}
		return result;
	}

	private static void check(String desc, boolean ok) {
		if (ok) {
			System.out.println("   [OK]   " + desc);
		} else {
			fail(desc);
		}
	}

	private static void fail(String desc) {
		failures++;
		System.err.println("   [FAIL] " + desc);
	}
}
