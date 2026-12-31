package remold;

import arc.scene.Element;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.BasicValue;
import org.objectweb.asm.tree.analysis.SimpleVerifier;
import remold.ref.UpdateRef;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 回归测试：{@link LambdaRef#registerDefaultTasks()} 注册的所有 {@link Injector} 注入任务必须：
 * <ol>
 *   <li>全部精确命中目标类真实存在的方法（防止返回类型或内部名/描述符误传导致静默未注入）；</li>
 *   <li>所注入的 {@link UpdateRef} 静态包装方法真实存在且签名一致；</li>
 *   <li>静态方法（如 {@code Actions.run}）使用正确的参数槽位，非 {@link Element} 宿主
 *       （如 {@code RunnableAction.setRunnable}）不把 {@code this} 当 {@link Element} 传入；</li>
 *   <li>注入后的每个类字节码都能通过 ASM {@link SimpleVerifier} 栈帧与类型校验，避免
 *       {@code Instrumentation.redefineClasses} 整批抛出 {@link VerifyError} 导致所有 UI 熔断钩子失效。</li>
 * </ol>
 */
public class LambdaRefInjectionTest {

	@Test
	void allDefaultTasksMatchRealMethodsAndPassBytecodeVerification() throws Exception {
		Map<Class<?>, List<Injector.Todo>> snapshot = new LinkedHashMap<>();
		Injector.todos.clear();
		try {
			LambdaRef.registerDefaultTasks();
			for (var entry : Injector.todos.entrySet()) {
				snapshot.put(entry.getKey(), new ArrayList<>(entry.getValue()));
			}
		} finally {
			Injector.todos.clear();
		}

		assertFalse(snapshot.isEmpty(), "LambdaRef.registerDefaultTasks() must register injection tasks");

		ClassLoader loader = LambdaRefInjectionTest.class.getClassLoader();
		for (var entry : snapshot.entrySet()) {
			Class<?> targetClass = entry.getKey();
			boolean passElement = Element.class.isAssignableFrom(targetClass);
			byte[] bytecode = readClassBytes(targetClass);
			assertNotNull(bytecode, "Could not load bytecode for " + targetClass.getName());

			for (Injector.Todo todo : entry.getValue()) {
				int methodAccess = findMethodAccess(bytecode, todo.methodName(), todo.methodDesc());
				assertTrue(methodAccess >= 0,
					() -> "Task did not match any method: " + targetClass.getName() + "#" + todo.methodName() + todo.methodDesc());

				boolean isStatic = (methodAccess & Opcodes.ACC_STATIC) != 0;
				boolean useElementArg = !isStatic && passElement;
				assertUpdateRefMethodExists(todo.wrapMethodName(), useElementArg, todo.lambdaType());

				bytecode = Injector.injectForElement(
					bytecode, passElement, todo.methodName(), todo.methodDesc(),
					todo.lambdaType(), todo.lambdaSlot(), todo.wrapMethodName());
			}

			verifyBytecode(targetClass, bytecode, loader);
		}
	}

	private static byte[] readClassBytes(Class<?> clazz) throws Exception {
		String resource = clazz.getName().replace('.', '/') + ".class";
		try (InputStream in = clazz.getClassLoader().getResourceAsStream(resource)) {
			return in != null ? in.readAllBytes() : null;
		}
	}

	private static int findMethodAccess(byte[] bytecode, String targetName, String targetDesc) {
		int[] found = { -1 };
		new ClassReader(bytecode).accept(new ClassVisitor(Opcodes.ASM9) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
				if (targetName.equals(name) && targetDesc.equals(descriptor)) {
					found[0] = access;
				}
				return null;
			}
		}, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return found[0];
	}

	private static void assertUpdateRefMethodExists(String methodName, boolean useElementArg, String lambdaInternalName) throws Exception {
		Class<?> lambdaClass = Class.forName(lambdaInternalName.replace('/', '.'));
		Method m = useElementArg
			? UpdateRef.class.getMethod(methodName, Element.class, lambdaClass)
			: UpdateRef.class.getMethod(methodName, lambdaClass);
		assertTrue(Modifier.isStatic(m.getModifiers()), "UpdateRef." + methodName + " must be static");
		assertEquals(lambdaClass, m.getReturnType(), "UpdateRef." + methodName + " return type mismatch");
	}

	private static void verifyBytecode(Class<?> targetClass, byte[] bytecode, ClassLoader loader) throws Exception {
		ClassNode node = new ClassNode();
		new ClassReader(bytecode).accept(node, 0);

		Type currentClass = Type.getObjectType(node.name);
		Type superClass = node.superName != null ? Type.getObjectType(node.superName) : null;
		List<Type> interfaces = new ArrayList<>();
		if (node.interfaces != null) {
			for (String iface : node.interfaces) {
				interfaces.add(Type.getObjectType(iface));
			}
		}
		boolean isInterface = (node.access & Opcodes.ACC_INTERFACE) != 0;

		SimpleVerifier verifier = new SimpleVerifier(Opcodes.ASM9, currentClass, superClass, interfaces, isInterface) {};
		verifier.setClassLoader(loader);
		Analyzer<BasicValue> analyzer = new Analyzer<>(verifier);

		for (MethodNode method : node.methods) {
			if (method.instructions == null || method.instructions.size() == 0) continue;
			assertDoesNotThrow(() -> analyzer.analyze(node.name, method),
				() -> "Bytecode verification failed for " + targetClass.getName() + "#" + method.name + method.desc);
		}
	}
}
