package remold.forge;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Opcodes;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 回归测试：Forge / NeoForge Mixin 目标类在多副本并存时必须通过 {@code ClassCopySelector}
 * 选出宿主加载器权威副本，而不是按 {@code getAllLoadedClasses()} 遍历顺序被裸副本覆盖。
 */
class ForgeMixinHotSwapCopySelectionTest {

    static class DummyTarget {
    }

    private static final class ChildHostLoader extends ClassLoader {
        ChildHostLoader(ClassLoader parent) {
            super(parent);
        }

        Class<?> defineCopy(String dotName, byte[] bytes) {
            return defineClass(dotName, bytes, 0, bytes.length);
        }
    }

    private static byte[] minimalClassBytes(String dotName) {
        ClassWriter cw = new ClassWriter(0);
        cw.visit(Opcodes.V11, Opcodes.ACC_PUBLIC, dotName.replace('.', '/'), null, "java/lang/Object", null);
        cw.visitEnd();
        return cw.toByteArray();
    }

    @Test
    void prefersHostChildLoaderCopyRegardlessOfIterationOrder() {
        Class<?> appCopy = DummyTarget.class;
        String targetName = appCopy.getName();

        ChildHostLoader hostLoader = new ChildHostLoader(appCopy.getClassLoader());
        Class<?> hostCopy = hostLoader.defineCopy(targetName, minimalClassBytes(targetName));

        // 宿主副本在前、System/AppClassLoader 裸副本在后：旧实现会错误覆盖成 appCopy
        Map<String, Class<?>> hostFirst = ForgeMixinHotSwap.selectLoadedTargets(
            new Class<?>[]{hostCopy, appCopy}, List.of(targetName));
        assertSame(hostCopy, hostFirst.get(targetName),
            "host loader copy must win even when System/AppClassLoader copy appears later");

        // 反向顺序同样必须选宿主副本
        Map<String, Class<?>> appFirst = ForgeMixinHotSwap.selectLoadedTargets(
            new Class<?>[]{appCopy, hostCopy}, List.of(targetName));
        assertSame(hostCopy, appFirst.get(targetName),
            "host loader copy must win when System/AppClassLoader copy appears first");
    }

    @Test
    void prefersDeeperChildLoaderAndIgnoresNullOrUnrelatedEntries() {
        String targetName = "remold.forge.SyntheticTargetForCopyTest";
        byte[] bytes = minimalClassBytes(targetName);

        ChildHostLoader parentLoader = new ChildHostLoader(ForgeMixinHotSwapCopySelectionTest.class.getClassLoader());
        ChildHostLoader childLoader = new ChildHostLoader(parentLoader);
        Class<?> parentCopy = parentLoader.defineCopy(targetName, bytes);
        Class<?> childCopy = childLoader.defineCopy(targetName, bytes);

        Map<String, Class<?>> selected = ForgeMixinHotSwap.selectLoadedTargets(
            new Class<?>[]{null, childCopy, String.class, parentCopy}, List.of(targetName));

        assertEquals(1, selected.size());
        assertSame(childCopy, selected.get(targetName));
        assertTrue(ForgeMixinHotSwap.selectLoadedTargets(null, List.of(targetName)).isEmpty());
    }
}
