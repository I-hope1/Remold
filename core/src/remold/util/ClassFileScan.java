package remold.util;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Scan-layer rejection reporting for changed class files.
 *
 * <p><b>Why this exists.</b> The batch scan reads every changed file and parses its class name before any
 * gate can see it. A malformed payload (truncated file, bad magic, unsupported version) and an unreadable
 * file (permissions, vanished, a directory) both used to be swallowed by a bare
 * {@code catch (Throwable ignored)}: the class simply never appeared in the round, no warn was printed and
 * the skip ledger stayed empty. That is indistinguishable from "the file was not part of the save", which is
 * the failure mode this class removes.</p>
 *
 * <p><b>Contract.</b> A file that cannot be read or parsed is <b>never dropped silently</b>: every rejection
 * (1) enters the round's skip ledger with a code and the root cause, and (2) is handed to the caller's
 * {@link Warner} as one English line naming the file. Callers treat a {@code null} return as "not a class
 * file for this round" and must not feed the bytes to any later stage. Reporting never throws: a broken
 * logger must not abort the scan.</p>
 *
 * <p><b>Dependency direction.</b> This is a bottom-layer utility: it must not know about the agent. The log
 * sink is injected ({@code Warner}) exactly like {@link Ledger} and {@link ClassSink}, so this package keeps
 * no reverse dependency on the driver.</p>
 */
public final class ClassFileScan {

	/** The file could not be read at all (I/O error, directory, vanished between debounce and scan). */
	public static final String UNREADABLE = "UNREADABLE-CLASS";

	/** The bytes were read but the class file structure could not be parsed. */
	public static final String MALFORMED = "MALFORMED-CLASS";

	/** Parsed structurally, but no class name could be recovered (bad magic / version / truncated pool). */
	public static final String NO_CLASS_NAME = "NO-CLASS-NAME";

	/** Two files for the same class could not be ordered by modification time. */
	public static final String TIMESTAMP_UNKNOWN = "TIMESTAMP-UNKNOWN";

	/** A scanned class could not be recorded/queued by the startup sync (hash or queue failure). */
	public static final String SYNC_FAILED = "SYNC-FAILED";

	/** Recompiling is the only action that can make the same path loadable again. */
	public static final String ACTION = "recompile it and hot-swap again";

	/** Receives every file that survived the scan: it was read and its class name was parsed. */
	public interface ClassSink {
		void accept(Path file, byte[] bytes, String className);
	}

	/** The round's skip ledger sink: production passes the batch ledger, tests pass a collector. */
	public interface Ledger {
		/** @param subject file path (the scan layer has no class name yet) */
		/** @param verdict {@code CODE: detail - action} */
		void add(String subject, String verdict);
	}

	/** Log sink for one rejection line; production passes the agent's warn channel. */
	public interface Warner {
		void warn(String message);
	}

	private static final int MAX_DETAIL = 200;

	private ClassFileScan() {
	}

	/**
	 * Scans the round's changed files: reads and parses each one, reports every rejection, and hands the
	 * survivors to {@code sink}. One bad file never aborts the scan and never reaches the sink.
	 *
	 * <p>This is the whole scan-layer contract in one call (read -&gt; parse -&gt; report or hand on), so a test can
	 * pin "a malformed payload is reported and NOT handed to later stages" without an agent JVM.</p>
	 */
	public static void scan(Iterable<Path> changedFiles, Ledger ledger, Warner warner, ClassSink sink) {
		if (changedFiles == null || sink == null) return;
		for (Path file : changedFiles) {
			byte[] bytes = read(file, ledger, warner);
			if (bytes == null) continue;
			String name = className(file, bytes, ledger, warner);
			if (name == null) continue;
			try {
				sink.accept(file, bytes, name);
			} catch (Throwable t) {
				failed(file, t, ledger, warner);
			}
		}
	}

	/** Reads one changed file; a read failure is reported as {@link #UNREADABLE} and yields {@code null}. */
	public static byte[] read(Path file, Ledger ledger, Warner warner) {
		try {
			return Files.readAllBytes(file);
		} catch (Throwable t) {
			report(String.valueOf(file), UNREADABLE, describe(t), ledger, warner);
			return null;
		}
	}

	/**
	 * Parses the class name of already-read bytes.
	 *
	 * @return the binary name (dot separated), or {@code null} when the file was rejected and reported
	 */
	public static String className(Path file, byte[] bytes, Ledger ledger, Warner warner) {
		String subject = String.valueOf(file);
		String name;
		try {
			name = Utils.getClassNameASM(bytes);
		} catch (Throwable t) {
			// 解析器抛出的越界/非法项：fail-closed，绝不把"没解析完"当成"没有这个文件"。
			report(subject, MALFORMED, describe(t), ledger, warner);
			return null;
		}
		if (name == null || name.isEmpty()) {
			report(subject, NO_CLASS_NAME,
			 "not a valid class file (magic, version or constant pool could not be read)", ledger, warner);
			return null;
		}
		return name;
	}

	/** Reports any other failure that aborts the per-file scan step. */
	public static void failed(Path file, Throwable t, Ledger ledger, Warner warner) {
		report(String.valueOf(file), MALFORMED, describe(t), ledger, warner);
	}

	/** Warn-only variant for scan sites that have no round ledger (jar / init-sync scans). */
	public static void warnOnly(String subject, String code, String detail, Warner warner) {
		emit(line(subject, code, detail), warner);
	}

	/** Emits the warn and records the ledger entry; both sides are unconditional by contract. */
	public static void report(String subject, String code, String detail, Ledger ledger, Warner warner) {
		emit(line(subject, code, detail), warner);
		if (ledger != null) {
			try {
				ledger.add(subject, code + ": " + detail + " - " + ACTION);
			} catch (Throwable ignored) {
				// 台账是诊断用；它坏了也不能让扫描中断（warn 已在上一行发出，不会变成静默）。
			}
		}
	}

	/** Root cause of {@code t} as one bounded English fragment (no stack trace, no locale-dependent text). */
	public static String describe(Throwable t) {
		if (t == null) return "unknown cause";
		Throwable root = t;
		while (root.getCause() != null && root.getCause() != root) root = root.getCause();
		String message = root.getMessage();
		String text = root.getClass().getSimpleName() + (message == null || message.isEmpty() ? "" : ": " + message);
		return text.length() > MAX_DETAIL ? text.substring(0, MAX_DETAIL) + "..." : text;
	}

	private static String line(String subject, String code, String detail) {
		return "[SCAN] " + code + " " + subject + ": " + detail + " - the file is skipped, " + ACTION;
	}

	private static void emit(String text, Warner warner) {
		if (warner == null) return;
		try {
			warner.warn(text);
		} catch (Throwable ignored) {
			// 日志实现不可用时不升级为扫描失败；调用方仍有台账与返回值两条判据。
		}
	}
}
