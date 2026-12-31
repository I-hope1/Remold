package remold.jvmti;

import org.junit.jupiter.api.Test;
import remold.jni.JNIEnv;
import remold.jni.helper.GlobalRef;

import java.io.*;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.ref.WeakReference;
import com.sun.jdi.LongValue;
import com.sun.jdi.ReferenceType;
import com.sun.jdi.ThreadReference;
import com.sun.jdi.VirtualMachine;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicReference;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for {@code panama} module audit findings in {@link JdwpClient},
 * {@link CrashVariableInterceptor}, {@link FrameLocals}, and {@link StackCapture}.
 */
class PanamaAuditTest {

	@Test
	void crashVariableInterceptorIsInternalMatchesBothSlashAndDotNames() {
		assertTrue(CrashVariableInterceptor.isInternal("java/lang/String"));
		assertTrue(CrashVariableInterceptor.isInternal("javax/swing/JPanel"));
		assertTrue(CrashVariableInterceptor.isInternal("sun/misc/Unsafe"));
		assertTrue(CrashVariableInterceptor.isInternal("com/sun/proxy/$Proxy0"));
		assertTrue(CrashVariableInterceptor.isInternal("jdk/internal/misc/Unsafe"));

		assertTrue(CrashVariableInterceptor.isInternal("java.lang.String"));
		assertTrue(CrashVariableInterceptor.isInternal("jdk.internal.misc.Unsafe"));

		assertFalse(CrashVariableInterceptor.isInternal("remold/RemoldAgent"));
		assertFalse(CrashVariableInterceptor.isInternal("arc/backend/sdl/SdlApplication"));
		assertFalse(CrashVariableInterceptor.isInternal(null));
	}

	@Test
	void stackCaptureParseJdwpPortHandlesIpv4WildcardBareAndIpv6() {
		assertEquals(5005, StackCapture.parseJdwpPort(List.of("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=5005")));
		assertEquals(5005, StackCapture.parseJdwpPort(List.of("-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005")));
		assertEquals(5005, StackCapture.parseJdwpPort(List.of("-agentlib:jdwp=transport=dt_socket,server=y,address=127.0.0.1:5005,suspend=n")));
		assertEquals(5005, StackCapture.parseJdwpPort(List.of("-agentlib:jdwp=transport=dt_socket,server=y,address=[::1]:5005,suspend=n")));
		assertNull(StackCapture.parseJdwpPort(List.of("-Xmx1g")));
		assertNull(StackCapture.parseJdwpPort(null));
	}

	@Test
	void frameLocalsCloseHandlesNullAndEmptyGracefully() throws Exception {
		FrameLocals nullLocals = new FrameLocals("com/example/Foo", 1L, "bar", "()V", 0, 0L, null);
		assertDoesNotThrow(nullLocals::close);

		FrameLocals emptyLocals = new FrameLocals("com/example/Foo", 1L, "bar", "()V", 0, 0L, List.of());
		assertDoesNotThrow(emptyLocals::close);
	}

	@Test
	void jdwpClientRejectsMalformedPacketLengthWithIOException() throws Exception {
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			ExecutorService exec = Executors.newSingleThreadExecutor();
			try {
				Future<?> serverTask = exec.submit(() -> {
					try (Socket s = server.accept()) {
						DataInputStream in = new DataInputStream(s.getInputStream());
						DataOutputStream out = new DataOutputStream(s.getOutputStream());
						byte[] hs = new byte[14];
						in.readFully(hs);
						out.write(hs);
						out.flush();

						// Read IDSizes command header (11 bytes)
						byte[] cmd = new byte[11];
						in.readFully(cmd);
						int id = ByteBuffer.wrap(cmd).getInt(4);

						// Reply with malformed length = 4 (< 11)
						ByteBuffer bad = ByteBuffer.allocate(11);
						bad.putInt(4);
						bad.putInt(id);
						bad.put((byte) 0x80);
						bad.putShort((short) 0);
						out.write(bad.array());
						out.flush();
					} catch (IOException ignored) { }
				});

				IOException ex = assertThrows(IOException.class, () -> new JdwpClient("127.0.0.1", server.getLocalPort()));
				assertTrue(ex.getMessage().contains("Invalid JDWP packet length"));
				serverTask.get(5, TimeUnit.SECONDS);
			} finally {
				exec.shutdownNow();
			}
		}
	}

	@Test
	void jdwpClientThrowsEofOnTruncatedReplyAndDecodesUtf8ThreadNames() throws Exception {
		// 1. Truncated reply throws EOFException
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			ExecutorService exec = Executors.newSingleThreadExecutor();
			try {
				Future<?> serverTask = exec.submit(() -> {
					try (Socket s = server.accept()) {
						DataInputStream in = new DataInputStream(s.getInputStream());
						DataOutputStream out = new DataOutputStream(s.getOutputStream());
						byte[] hs = new byte[14];
						in.readFully(hs);
						out.write(hs);
						out.flush();

						byte[] cmd = new byte[11];
						in.readFully(cmd);
						int id = ByteBuffer.wrap(cmd).getInt(4);

						// Claim 31 bytes (20-byte payload), write only 4 payload bytes then close
						ByteBuffer partial = ByteBuffer.allocate(15);
						partial.putInt(31);
						partial.putInt(id);
						partial.put((byte) 0x80);
						partial.putShort((short) 0);
						partial.putInt(8);
						out.write(partial.array());
						out.flush();
					} catch (IOException ignored) { }
				});

				assertThrows(EOFException.class, () -> new JdwpClient("127.0.0.1", server.getLocalPort()));
				serverTask.get(5, TimeUnit.SECONDS);
			} finally {
				exec.shutdownNow();
			}
		}

		// 2. Valid UTF-8 thread name decodes cleanly
		String expectedName = "主线程-Remold";
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			ExecutorService exec = Executors.newSingleThreadExecutor();
			try {
				Future<?> serverTask = exec.submit(() -> {
					try (Socket s = server.accept()) {
						DataInputStream in = new DataInputStream(s.getInputStream());
						DataOutputStream out = new DataOutputStream(s.getOutputStream());
						byte[] hs = new byte[14];
						in.readFully(hs);
						out.write(hs);
						out.flush();

						// 1) IDSizes
						int id1 = readCommandId(in);
						ByteBuffer idSizes = ByteBuffer.allocate(20);
						idSizes.putInt(8).putInt(8).putInt(8).putInt(8).putInt(8);
						writeReply(out, id1, idSizes.array());

						// 2) AllThreads -> 1 thread (id = 42L)
						int id2 = readCommandId(in);
						ByteBuffer allThreads = ByteBuffer.allocate(12);
						allThreads.putInt(1).putLong(42L);
						writeReply(out, id2, allThreads.array());

						// 3) ThreadReference.Name -> UTF-8 string
						int id3 = readCommandId(in);
						byte[] utf8 = expectedName.getBytes(StandardCharsets.UTF_8);
						ByteBuffer nameBuf = ByteBuffer.allocate(4 + utf8.length);
						nameBuf.putInt(utf8.length).put(utf8);
						writeReply(out, id3, nameBuf.array());
					} catch (IOException ignored) { }
				});

				Map<Long, String> observed = new HashMap<>();
				try (JdwpClient client = new JdwpClient("127.0.0.1", server.getLocalPort())) {
					client.allThreads((name, id) -> observed.put(id, name));
				}
				assertEquals(Map.of(42L, expectedName), observed);
				serverTask.get(5, TimeUnit.SECONDS);
			} finally {
				exec.shutdownNow();
			}
		}
	}

	private static final class JniLeakProbeTarget {
		static Object staticObj;
		Object instanceObj;

		JniLeakProbeTarget() { }

		Object createInstancePayload() {
			return new Object();
		}

		static Object createStaticPayload() {
			return new Object();
		}
	}

	@Test
	void jniEnvPromotionsDoNotLeakLocalReferences() throws Exception {
		try (Arena arena = Arena.ofConfined()) {
			JNIEnv env = JNIEnv.getInstance(arena);
			assertDoesNotThrow(() -> env.DeleteLocalRef(null));
			assertDoesNotThrow(() -> env.DeleteLocalRef(MemorySegment.NULL));

			// 1. JavaObjectToJObject
			WeakReference<Object> objWeak;
			{
				Object payload = new Object();
				objWeak = new WeakReference<>(payload);
				try (GlobalRef ref = env.JavaObjectToJObject(payload)) {
					assertSame(payload, env.jObjectToJavaObject(ref.ref()));
				}
				payload = null;
			}
			assertTrue(awaitCleared(objWeak), "JavaObjectToJObject leaked JNI local reference");

			// 2. GetFieldByName
			Field instanceField = JniLeakProbeTarget.class.getDeclaredField("instanceObj");
			WeakReference<Object> fieldWeak;
			{
				JniLeakProbeTarget holder = new JniLeakProbeTarget();
				Object payload = new Object();
				holder.instanceObj = payload;
				fieldWeak = new WeakReference<>(payload);
				try (GlobalRef holderRef = env.JavaObjectToJObject(holder);
				     GlobalRef fieldRef = env.GetFieldByName(instanceField, holderRef)) {
					assertSame(payload, env.jObjectToJavaObject(fieldRef.ref()));
				}
				holder.instanceObj = null;
				payload = null;
			}
			assertTrue(awaitCleared(fieldWeak), "GetFieldByName leaked JNI local reference");

			// 3. GetStaticFieldByName
			Field staticField = JniLeakProbeTarget.class.getDeclaredField("staticObj");
			WeakReference<Object> staticFieldWeak;
			try {
				Object payload = new Object();
				JniLeakProbeTarget.staticObj = payload;
				staticFieldWeak = new WeakReference<>(payload);
				try (GlobalRef fieldRef = env.GetStaticFieldByName(staticField)) {
					assertSame(payload, env.jObjectToJavaObject(fieldRef.ref()));
				}
				JniLeakProbeTarget.staticObj = null;
				payload = null;
			} finally {
				JniLeakProbeTarget.staticObj = null;
			}
			assertTrue(awaitCleared(staticFieldWeak), "GetStaticFieldByName leaked JNI local reference");

			// 4. CallMethodByName
			Method instanceMethod = JniLeakProbeTarget.class.getDeclaredMethod("createInstancePayload");
			WeakReference<Object> methodWeak;
			{
				JniLeakProbeTarget holder = new JniLeakProbeTarget();
				try (GlobalRef holderRef = env.JavaObjectToJObject(holder);
				     GlobalRef retRef = env.CallMethodByName(instanceMethod, holderRef.ref())) {
					Object created = env.jObjectToJavaObject(retRef.ref());
					assertNotNull(created);
					methodWeak = new WeakReference<>(created);
					created = null;
				}
			}
			assertTrue(awaitCleared(methodWeak), "CallMethodByName leaked JNI local reference");

			// 5. CallStaticMethodByName
			Method staticMethod = JniLeakProbeTarget.class.getDeclaredMethod("createStaticPayload");
			WeakReference<Object> staticMethodWeak;
			try (GlobalRef retRef = env.CallStaticMethodByName(staticMethod)) {
				Object created = env.jObjectToJavaObject(retRef.ref());
				assertNotNull(created);
				staticMethodWeak = new WeakReference<>(created);
				created = null;
			}
			assertTrue(awaitCleared(staticMethodWeak), "CallStaticMethodByName leaked JNI local reference");

			// 6. newObject
			Constructor<JniLeakProbeTarget> ctor = JniLeakProbeTarget.class.getDeclaredConstructor();
			WeakReference<Object> ctorWeak;
			try (GlobalRef objRef = env.newObject(ctor)) {
				Object created = env.jObjectToJavaObject(objRef.ref());
				assertInstanceOf(JniLeakProbeTarget.class, created);
				ctorWeak = new WeakReference<>(created);
				created = null;
			}
			assertTrue(awaitCleared(ctorWeak), "newObject leaked JNI local reference");
		}
	}

	@Test
	void crashVariableInterceptorCloseAllReleasesAllFrameGlobalRefs() throws Exception {
		assertDoesNotThrow(() -> CrashVariableInterceptor.closeAll(null));
		try (Arena arena = Arena.ofConfined()) {
			JNIEnv env = JNIEnv.getInstance(arena);
			GlobalRef ref1 = env.JavaObjectToJObject(new Object());
			GlobalRef ref2 = env.JavaObjectToJObject(new Object());
			FrameLocals f1 = new FrameLocals("com/example/A", 1L, "m1", "()V", 0, 0L,
			 List.of(new LocalVariable("a", "Ljava/lang/Object;", 0, ref1, 1)));
			FrameLocals f2 = new FrameLocals("com/example/B", 2L, "m2", "()V", 1, 0L,
			 List.of(new LocalVariable("b", "Ljava/lang/Object;", 0, ref2, 2)));

			List<FrameLocals> frames = new ArrayList<>();
			frames.add(f1);
			frames.add(null);
			frames.add(f2);
			CrashVariableInterceptor.closeAll(frames);

			assertTrue(ref1.isClosed(), "First frame GlobalRef should be closed");
			assertTrue(ref2.isClosed(), "Second frame GlobalRef should be closed");
		}
	}

	@Test
	void jdwpClientRejectsMalformedIdSizesThreadCountAndStringLength() throws Exception {
		// 1. Truncated IDSizes reply
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			ExecutorService exec = Executors.newSingleThreadExecutor();
			try {
				Future<?> serverTask = exec.submit(() -> {
					try (Socket s = server.accept()) {
						DataInputStream in = new DataInputStream(s.getInputStream());
						DataOutputStream out = new DataOutputStream(s.getOutputStream());
						byte[] hs = new byte[14];
						in.readFully(hs);
						out.write(hs);
						out.flush();
						int id1 = readCommandId(in);
						writeReply(out, id1, new byte[8]); // < 20 bytes
					} catch (IOException ignored) { }
				});
				IOException ex = assertThrows(IOException.class, () -> new JdwpClient("127.0.0.1", server.getLocalPort()));
				assertTrue(ex.getMessage().contains("Truncated JDWP IDSizes"));
				serverTask.get(5, TimeUnit.SECONDS);
			} finally {
				exec.shutdownNow();
			}
		}

		// 2. Oversized thread count in AllThreads reply
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			ExecutorService exec = Executors.newSingleThreadExecutor();
			try {
				Future<?> serverTask = exec.submit(() -> {
					try (Socket s = server.accept()) {
						DataInputStream in = new DataInputStream(s.getInputStream());
						DataOutputStream out = new DataOutputStream(s.getOutputStream());
						byte[] hs = new byte[14];
						in.readFully(hs);
						out.write(hs);
						out.flush();
						int id1 = readCommandId(in);
						ByteBuffer idSizes = ByteBuffer.allocate(20);
						idSizes.putInt(8).putInt(8).putInt(8).putInt(8).putInt(8);
						writeReply(out, id1, idSizes.array());

						int id2 = readCommandId(in);
						ByteBuffer badCount = ByteBuffer.allocate(4);
						badCount.putInt(1_000_000); // claims 1M threads with 0 trailing bytes
						writeReply(out, id2, badCount.array());
					} catch (IOException ignored) { }
				});
				try (JdwpClient client = new JdwpClient("127.0.0.1", server.getLocalPort())) {
					IOException ex = assertThrows(IOException.class, () -> client.allThreads((n, id) -> { }));
					assertTrue(ex.getMessage().contains("Invalid JDWP thread count"));
				}
				serverTask.get(5, TimeUnit.SECONDS);
			} finally {
				exec.shutdownNow();
			}
		}

		// 3. Oversized string length in ThreadReference.Name reply
		try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
			ExecutorService exec = Executors.newSingleThreadExecutor();
			try {
				Future<?> serverTask = exec.submit(() -> {
					try (Socket s = server.accept()) {
						DataInputStream in = new DataInputStream(s.getInputStream());
						DataOutputStream out = new DataOutputStream(s.getOutputStream());
						byte[] hs = new byte[14];
						in.readFully(hs);
						out.write(hs);
						out.flush();
						int id1 = readCommandId(in);
						ByteBuffer idSizes = ByteBuffer.allocate(20);
						idSizes.putInt(8).putInt(8).putInt(8).putInt(8).putInt(8);
						writeReply(out, id1, idSizes.array());

						int id2 = readCommandId(in);
						ByteBuffer allThreads = ByteBuffer.allocate(12);
						allThreads.putInt(1).putLong(7L);
						writeReply(out, id2, allThreads.array());

						int id3 = readCommandId(in);
						ByteBuffer badStr = ByteBuffer.allocate(6);
						badStr.putInt(500).put((byte) 'a').put((byte) 'b');
						writeReply(out, id3, badStr.array());
					} catch (IOException ignored) { }
				});
				try (JdwpClient client = new JdwpClient("127.0.0.1", server.getLocalPort())) {
					IOException ex = assertThrows(IOException.class, () -> client.allThreads((n, id) -> { }));
					assertTrue(ex.getMessage().contains("Invalid JDWP string length"));
				}
				serverTask.get(5, TimeUnit.SECONDS);
			} finally {
				exec.shutdownNow();
			}
		}
	}

	@Test
	void stackCaptureThreadIdDoesNotCacheNegativeAndInvalidateVmClearsState() throws Exception {
		long uniqueId = 987654321L;
		com.sun.jdi.Field tidField = (com.sun.jdi.Field) Proxy.newProxyInstance(
		 com.sun.jdi.Field.class.getClassLoader(),
		 new Class<?>[]{com.sun.jdi.Field.class},
		 (proxy, method, args) -> null);
		ReferenceType refType = (ReferenceType) Proxy.newProxyInstance(
		 ReferenceType.class.getClassLoader(),
		 new Class<?>[]{ReferenceType.class},
		 (proxy, method, args) -> "fieldByName".equals(method.getName()) ? tidField : null);
		AtomicReference<Object> currentValue = new AtomicReference<>(null);
		ThreadReference tr = (ThreadReference) Proxy.newProxyInstance(
		 ThreadReference.class.getClassLoader(),
		 new Class<?>[]{ThreadReference.class},
		 (proxy, method, args) -> switch (method.getName()) {
			 case "uniqueID" -> uniqueId;
			 case "referenceType" -> refType;
			 case "getValue" -> currentValue.get();
			 default -> null;
		 });
		LongValue validTid = (LongValue) Proxy.newProxyInstance(
		 LongValue.class.getClassLoader(),
		 new Class<?>[]{LongValue.class},
		 (proxy, method, args) -> "value".equals(method.getName()) ? 777L : null);

		// First call: getValue returns null -> should return -1 without throwing and without poisoning cache
		assertEquals(-1L, StackCapture.threadID(tr));

		// Second call: getValue returns LongValue(777) -> should resolve and cache 777
		currentValue.set(validTid);
		assertEquals(777L, StackCapture.threadID(tr));

		// Verify invalidateVM clears cachedVM and threadIDs only when matching
		Field cachedVmField = StackCapture.class.getDeclaredField("cachedVM");
		cachedVmField.setAccessible(true);
		VirtualMachine fakeVm = (VirtualMachine) Proxy.newProxyInstance(
		 VirtualMachine.class.getClassLoader(),
		 new Class<?>[]{VirtualMachine.class},
		 (proxy, method, args) -> null);
		VirtualMachine otherVm = (VirtualMachine) Proxy.newProxyInstance(
		 VirtualMachine.class.getClassLoader(),
		 new Class<?>[]{VirtualMachine.class},
		 (proxy, method, args) -> null);
		Object prevVm = cachedVmField.get(null);
		try {
			cachedVmField.set(null, fakeVm);
			StackCapture.invalidateVM(otherVm);
			assertSame(fakeVm, cachedVmField.get(null));

			StackCapture.invalidateVM(fakeVm);
			assertNull(cachedVmField.get(null));

			// Cache cleared: null value should again return -1 instead of stale 777
			currentValue.set(null);
			assertEquals(-1L, StackCapture.threadID(tr));
		} finally {
			cachedVmField.set(null, prevVm);
		}
	}

	@Test
	void jvmtiEnvWalkAndCatchClassCheckWorkWithoutLeaking() throws Exception {
		JVMTIEnv jvmti = JVMTIEnv.getInstance();
		List<String> frames = new ArrayList<>();
		jvmti.walkThreadFrames(MemorySegment.NULL, 8, 1, (cls, method, sig, thisAddr) -> {
			frames.add(cls + "." + method);
			return true;
		});
		assertFalse(frames.isEmpty(), "JVMTI walkThreadFrames should observe active stack frames");
		assertTrue(frames.stream().anyMatch(f -> f.contains("PanamaAuditTest")),
		 "Observed frames should include PanamaAuditTest, got: " + frames);

		try (Arena arena = Arena.ofConfined()) {
			List<FrameLocals> captured = jvmti.captureThreadLocals(MemorySegment.NULL, 8, 1);
			try {
				assertFalse(captured.isEmpty(), "captureThreadLocals should return stack frames");
				FrameLocals selfFrame = captured.stream()
				 .filter(f -> f.className().contains("PanamaAuditTest"))
				 .findFirst()
				 .orElseThrow();
				MemorySegment mid = MemorySegment.ofAddress(selfFrame.methodID());
				assertTrue(CrashVariableInterceptor.isCatchMethodInClass(
				 arena, jvmti, mid, "remold/jvmti/PanamaAuditTest"));
				assertFalse(CrashVariableInterceptor.isCatchMethodInClass(
				 arena, jvmti, mid, "java/lang/String"));
			} finally {
				CrashVariableInterceptor.closeAll(captured);
			}
		}
	}

	private static boolean awaitCleared(WeakReference<?> ref) throws InterruptedException {
		for (int i = 0; i < 40; i++) {
			if (ref.get() == null) return true;
			System.gc();
			Thread.sleep(25);
		}
		return ref.get() == null;
	}

	private static int readCommandId(DataInputStream in) throws IOException {
		int len = in.readInt();
		int id = in.readInt();
		in.readByte(); // flags
		in.readByte(); // cmdSet
		in.readByte(); // cmd
		if (len > 11) {
			in.readFully(new byte[len - 11]);
		}
		return id;
	}

	private static void writeReply(DataOutputStream out, int id, byte[] payload) throws IOException {
		ByteBuffer pkt = ByteBuffer.allocate(11 + payload.length);
		pkt.putInt(11 + payload.length);
		pkt.putInt(id);
		pkt.put((byte) 0x80);
		pkt.putShort((short) 0);
		pkt.put(payload);
		out.write(pkt.array());
		out.flush();
	}
}
