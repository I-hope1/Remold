package remold.jvmti;

import com.sun.jdi.*;
import com.sun.jdi.connect.AttachingConnector;
import com.sun.jdi.connect.Connector.Argument;

import java.lang.management.ManagementFactory;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Convenient entry point for capturing stack-frame local variables.
 *
 * <pre>{@code
 * // Typical one-liner (skip our own frame + StackCapture.capture frame = 2)
 * try (Arena a = Arena.ofConfined()) {
 *     JNIEnv jni = new JNIEnv(a);
 *     List<FrameLocals> frames = StackCapture.capture(jni);
 *     frames.forEach(System.out::println);
 * }
 * }</pre>
 *
 * <h3>Requirements</h3>
 * <ul>
 *   <li>JDK 22+ (Panama FFI + JVMTI)</li>
 *   <li>Classes compiled with {@code -g} for local-variable debug info.
 *       Frames without debug info produce an empty {@code locals} list.</li>
 *   <li>JVM flag: {@code --enable-native-access=ALL-UNNAMED} (or the module
 *       that owns this code).</li>
 * </ul>
 */
public final class StackCapture {

	private StackCapture() { }

	static final boolean CAPTURE_LOCALS = Boolean.parseBoolean(System.getProperty("remold.agent.capture_locals"));


	//region utils

	private static Integer findJdwpPort() {
		return parseJdwpPort(ManagementFactory.getRuntimeMXBean().getInputArguments());
	}

	static Integer parseJdwpPort(List<String> args) {
		if (args == null) return null;
		for (String arg : args) {
			if (arg != null && arg.contains("jdwp") && arg.contains("address=")) {
				try {
					String address = arg.substring(arg.indexOf("address=") + 8);
					int commaIdx = address.indexOf(',');
					if (commaIdx >= 0) address = address.substring(0, commaIdx);
					int colonIdx = address.lastIndexOf(':');
					if (colonIdx >= 0) address = address.substring(colonIdx + 1);
					return Integer.parseInt(address.trim());
				} catch (Exception ignored) { }
			}
		}
		return null;
	}

	private static VirtualMachine attachLocal(int port) throws Exception {
		AttachingConnector connector = Bootstrap.virtualMachineManager().attachingConnectors().stream()
		 .filter(c -> c.name().equals("com.sun.jdi.SocketAttach"))
		 .findFirst().orElseThrow();
		Map<String, Argument> args = connector.defaultArguments();
		args.get("port").setValue(String.valueOf(port));
		args.get("hostname").setValue("127.0.0.1");
		return connector.attach(args);
	}

	private static volatile VirtualMachine              cachedVM  = null;
	private static final    ConcurrentHashMap<Long, Long> threadIDs = new ConcurrentHashMap<>(16);
	private static synchronized VirtualMachine getVM(int port) throws Exception {
		if (cachedVM == null) {
			cachedVM = attachLocal(port);
		}
		return cachedVM;
	}

	static synchronized void invalidateVM(VirtualMachine failed) {
		if (failed != null && cachedVM == failed) {
			cachedVM = null;
			threadIDs.clear();
		}
	}

	static <T> T withSuspend(Thread thread, Supplier<T> r) {
		if (!CAPTURE_LOCALS || thread == Thread.currentThread()) {
			return r.get();
		}
		Integer port = findJdwpPort();
		if (port == null) {
			return r.get();
		}
		VirtualMachine vm = null;
		try {
			vm = getVM(port);
			List<ThreadReference> list = vm.allThreads();
			for (ThreadReference tr : list) {
				if (threadID(tr) != thread.threadId()) continue;

				tr.suspend(); // 借助 JDWP 的力量挂起
				try {
					return r.get();
				} finally {
					tr.resume();
				}
			}
		} catch (Throwable e) {
			invalidateVM(vm);
			// System.err.println("[StackCapture] JDI bridge failed: " + e.getMessage());
			// 回退到原生尝试
			return r.get();
		}
		// 线程已退出或未被 JDWP 列表捕获时回退到直接调用，避免静默返回 null
		return r.get();
	}
	static long threadID(ThreadReference threadRef) {
		long uniqueId = threadRef.uniqueID();
		Long cached = threadIDs.get(uniqueId);
		if (cached != null) {
			return cached;
		}
		ReferenceType threadType = threadRef.referenceType();
		Field tidField = threadType != null ? threadType.fieldByName("tid") : null;
		if (tidField != null) {
			Value raw = threadRef.getValue(tidField);
			if (raw instanceof LongValue jdiTid) {
				long tid = jdiTid.value();
				if (tid >= 0) {
					threadIDs.put(uniqueId, tid);
				}
				return tid;
			}
		}
		return -1;
	}
	//endregion
}