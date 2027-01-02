package remold;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import remold.vcs.LoadFrontier;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S2：空 {@code offsetIndex} 不等于"没有偏移持有者"——新类出生可能带来新绑定。
 *
 * <p>判据是加载前沿：只有水位线相对"上次判空"推进过才重扫；水位线不变时不得重扫
 * （否则每次无偏移的普通热更都会白跑一遍全量预测）。</p>
 */
class OffsetIndexFrontierRescanTest {

	@BeforeEach
	void setUp() {
		LoadFrontier.reset();
		BatchLayoutCoordinator.clearOffsetIndex();
		BatchLayoutCoordinator.resetEmptyIndexWatermarkForTest();
	}

	@AfterEach
	void tearDown() {
		LoadFrontier.reset();
		BatchLayoutCoordinator.clearOffsetIndex();
		BatchLayoutCoordinator.resetEmptyIndexWatermarkForTest();
	}

	/** 水位线不变：判定为"确实没有偏移持有者"，不再重扫。 */
	@Test
	void unchangedFrontierDoesNotRescan() {
		LoadFrontier.birth(1L, "probe/NoOffsets", "");
		assertTrue(BatchLayoutCoordinator.getOffsetIndex().isEmpty());

		// 第一次判定必须重扫一次：此前从没在这个水位线上判过空。
		assertEquals(1, BatchLayoutCoordinator.rescanOnEmptyIndexForTest());
		assertEquals(0, BatchLayoutCoordinator.rescanOnEmptyIndexForTest(),
		 "with an unchanged frontier the empty index is a final answer, not a stale one");
		assertEquals(1, BatchLayoutCoordinator.rescanCountForTest());
	}

	/** 水位线推进：允许重扫一次；重扫后再判定就不再重复。 */
	@Test
	void advancedFrontierTriggersAtMostOneRescan() {
		LoadFrontier.birth(1L, "probe/First", "");
		BatchLayoutCoordinator.rescanOnEmptyIndexForTest();

		LoadFrontier.birth(1L, "probe/Second", "");
		BatchLayoutCoordinator.rescanOnEmptyIndexForTest();

		// 每次水位线推进各触发一次：First 一次、Second 一次。
		assertEquals(2, BatchLayoutCoordinator.rescanCountForTest(),
		 "each frontier advance must trigger exactly one rescan");
		assertEquals(0, BatchLayoutCoordinator.rescanOnEmptyIndexForTest());
		assertEquals(2, BatchLayoutCoordinator.rescanCountForTest(),
		 "the same watermark must not trigger another rescan");
	}

	/** 类重定义后新增 Unsafe.objectFieldOffset 绑定时，不得命中旧扫描摘要缓存而漏报。 */
	@Test
	void rescanRedefinedClassDetectsNewlyAddedOffsetBinding() {
		String holder = "probe/RedefinedOffsetHolder";
		String target = "probe/RedefinedOffsetTarget";
		byte[] v1 = genUnsafeHolderClass(holder, target, "x", false);
		byte[] v2 = genUnsafeHolderClass(holder, target, "x", true);

		BatchLayoutCoordinator.scanLoadedClassForOffsets(v1);
		assertTrue(BatchLayoutCoordinator.getOffsetIndex().isEmpty(),
			"v1 has no offset binding yet");

		BatchLayoutCoordinator.scanLoadedClassForOffsets(v2);
		assertFalse(BatchLayoutCoordinator.getOffsetIndex().isEmpty(),
			"v2 adds an offset binding and must not be masked by stale OffsetScanner caches");
		assertFalse(BatchLayoutCoordinator.getOffsetIndex().lookup(target, "x").isEmpty(),
			"expected binding for probe/RedefinedOffsetTarget.x after rescanning redefined holder");
	}

	/** 多线程并发触发 scanLoadedClassForOffsets 时不得因共享 OffsetScanner 竞态丢失绑定。 */
	@Test
	void concurrentOffsetScansDoNotLoseBindings() throws Exception {
		int count = 32;
		String target = "probe/ConcurrentOffsetTarget";
		List<byte[]> classes = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			classes.add(genUnsafeHolderClass("probe/ConcurrentHolder" + i, target, "f" + i, true));
		}

		ExecutorService pool = Executors.newFixedThreadPool(8);
		CountDownLatch start = new CountDownLatch(1);
		List<Future<?>> futures = new ArrayList<>(count);
		try {
			for (int i = 0; i < count; i++) {
				byte[] bytes = classes.get(i);
				futures.add(pool.submit(() -> {
					try {
						start.await(5, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return;
					}
					BatchLayoutCoordinator.scanLoadedClassForOffsets(bytes);
				}));
			}
			start.countDown();
			for (Future<?> f : futures) {
				f.get(15, TimeUnit.SECONDS);
			}
		} finally {
			pool.shutdownNow();
		}

		for (int i = 0; i < count; i++) {
			assertFalse(BatchLayoutCoordinator.getOffsetIndex().lookup(target, "f" + i).isEmpty(),
				"missing offset binding for field f" + i + " after concurrent scans");
		}
	}

	private static byte[] genUnsafeHolderClass(String holderInternal, String targetInternal,
			String fieldName, boolean withBinding) {
		ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
		cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, holderInternal, null, "java/lang/Object", null);
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "U", "Lsun/misc/Unsafe;", null, null).visitEnd();
		cw.visitField(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "OFF", "J", null, null).visitEnd();

		var clinit = cw.visitMethod(Opcodes.ACC_STATIC, "<clinit>", "()V", null, null);
		clinit.visitCode();
		if (withBinding) {
			clinit.visitFieldInsn(Opcodes.GETSTATIC, holderInternal, "U", "Lsun/misc/Unsafe;");
			clinit.visitLdcInsn(Type.getObjectType(targetInternal));
			clinit.visitLdcInsn(fieldName);
			clinit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "java/lang/Class", "getDeclaredField",
				"(Ljava/lang/String;)Ljava/lang/reflect/Field;", false);
			clinit.visitMethodInsn(Opcodes.INVOKEVIRTUAL, "sun/misc/Unsafe", "objectFieldOffset",
				"(Ljava/lang/reflect/Field;)J", false);
			clinit.visitFieldInsn(Opcodes.PUTSTATIC, holderInternal, "OFF", "J");
		} else {
			// Ensure CONSTANT_Class("sun/misc/Unsafe") is present so OffsetScanner.shouldScan() runs and caches v1.
			clinit.visitLdcInsn(Type.getObjectType("sun/misc/Unsafe"));
			clinit.visitInsn(Opcodes.POP);
			clinit.visitInsn(Opcodes.LCONST_0);
			clinit.visitFieldInsn(Opcodes.PUTSTATIC, holderInternal, "OFF", "J");
		}
		clinit.visitInsn(Opcodes.RETURN);
		clinit.visitMaxs(0, 0);
		clinit.visitEnd();
		cw.visitEnd();
		return cw.toByteArray();
	}
}
