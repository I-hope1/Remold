package remold;

import remold.LayoutGate.FieldInfo;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 后置校验 {@code validateRenameMap} 的"改名后字段布局"守卫。
 *
 * <p>布局门为容纳 {@code this$N} 位移比较的是**屏蔽后**描述符（宽松近似）。若屏蔽后判等、但
 * 新描述符经最终 {@code renameMap} 改写后并不等于旧描述符（即新字段其实指向被映射到别处的匿名类），
 * 那是真实的类型变更，必须在后置校验整组拒绝，不能静默放行。</p>
 */
class FieldLayoutValidationTest {

	private static AnonClassAligner.AnonInfo info(String fieldName, String desc) {
		List<FieldInfo> fs = List.of(new FieldInfo(fieldName, desc, false, true));
		return new AnonClassAligner.AnonInfo(
			"X$1", new byte[]{}, 1L, "java/lang/Object", List.of(),
			"run", "()V", List.of(), List.of(), 1, null, "X", 1, fs, fs);
	}

	private static Map<AnonClassAligner.AnonInfo, AnonClassAligner.AnonInfo> pair(String fieldName, String newDesc, String oldDesc) {
		Map<AnonClassAligner.AnonInfo, AnonClassAligner.AnonInfo> m = new LinkedHashMap<>();
		m.put(info(fieldName, newDesc), info(fieldName, oldDesc));
		return m;
	}

	private static Map<AnonClassAligner.AnonInfo, AnonClassAligner.AnonInfo> pair(String newDesc, String oldDesc) {
		return pair("val$x", newDesc, oldDesc);
	}

	@Test
	void postRenameMismatchRejected() {
		// 新 val$x:LFoo$2; 屏蔽后与旧 val$x:LFoo$1; 判等（都可配对），但 Foo$2 最终映射到 Foo$3，
		// 改名后得到 LFoo$3; != LFoo$1; —— 真实类型变更，必须整组拒绝，并准确报告新旧原始描述符。
		Map<String, String> rename = new LinkedHashMap<>();
		rename.put("Foo$2", "Foo$3");
		var ex = assertThrows(AnonClassAligner.AlignmentRejectedException.class,
			() -> AnonClassAligner.validateRenameMap(rename, "X", pair("LFoo$2;", "LFoo$1;")));
		assertTrue(ex.reason.contains("post-rename field layout mismatch"), ex.reason);
		assertTrue(ex.reason.contains("new 'LFoo$2;' rewrites to 'LFoo$3;' but old is 'LFoo$1;'"), ex.reason);
	}

	@Test
	void postRenameMatchAccepted() {
		// 正确映射：Foo$2 -> Foo$1，改名后 LFoo$2; 变成 LFoo$1; == 旧值，放行。
		Map<String, String> rename = new LinkedHashMap<>();
		rename.put("Foo$2", "Foo$1");
		assertDoesNotThrow(() -> AnonClassAligner.validateRenameMap(rename, "X", pair("LFoo$2;", "LFoo$1;")));
	}

	@Test
	void hostRenamesAppliedDuringPostRenameFieldCheck() {
		// 外层匿名类从 Host$4 对齐回旧槽位 Host$3（记录在 HOST_RENAMES 中），
		// 内层嵌套类的 this$0 原始描述符为 LHost$4;，组内 renameMap 只包含内层匿名类。
		// 校验必须与字节重写（byteMap = renameMap + HOST_RENAMES）一致，将其改写为 LHost$3; 并放行。
		Map<String, String> rename = new LinkedHashMap<>();
		rename.put("Host$3$1", "Host$3$1");
		AnonClassAligner.setHostRenames(Map.of("Host$4", "Host$3"));
		try {
			assertDoesNotThrow(() -> AnonClassAligner.validateRenameMap(
				rename, "Host$3", pair("this$0", "LHost$4;", "LHost$3;")));
		} finally {
			AnonClassAligner.clearHostRenames();
		}
	}

	@Test
	void hostRenamesMismatchStillRejectedWithActualNewDesc() {
		// 若 HOST_RENAMES 将 Host$4 改写为 Host$5（与旧描述符 LHost$3; 不符），仍应拒绝并准确打印原始新描述符。
		Map<String, String> rename = new LinkedHashMap<>();
		rename.put("Host$3$1", "Host$3$1");
		AnonClassAligner.setHostRenames(Map.of("Host$4", "Host$5"));
		try {
			var ex = assertThrows(AnonClassAligner.AlignmentRejectedException.class,
				() -> AnonClassAligner.validateRenameMap(
					rename, "Host$3", pair("this$0", "LHost$4;", "LHost$3;")));
			assertTrue(ex.reason.contains("post-rename field layout mismatch on field 'this$0'"), ex.reason);
			assertTrue(ex.reason.contains("new 'LHost$4;' rewrites to 'LHost$5;' but old is 'LHost$3;'"), ex.reason);
		} finally {
			AnonClassAligner.clearHostRenames();
		}
	}
}
