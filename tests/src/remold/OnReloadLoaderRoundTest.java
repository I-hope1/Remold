package remold;

import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import remold.annotation.OnReload;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

class OnReloadLoaderRoundTest {
    public static class SharedParent {
        public static int hits;
        @OnReload public static void reload() { hits++; }
    }
    public static class ChildA extends SharedParent {}
    public static class ChildB extends SharedParent {}

    @AfterEach void restore() { RemoldAgent.setMainThreadDispatcher(null); }

    private static byte[] bytes(Class<?> c) throws Exception {
        try (InputStream stream = c.getResourceAsStream("/" + c.getName().replace('.', '/') + ".class")) {
            if (stream == null) throw new IllegalStateException("missing " + c);
            return stream.readAllBytes();
        }
    }
    private static ClassLoader isolated(Class<?>... classes) {
        return isolated(OnReloadLoaderRoundTest.class.getClassLoader(), classes);
    }

    private static ClassLoader isolated(ClassLoader parent, Class<?>... classes) {
        Set<String> names = java.util.Arrays.stream(classes).map(Class::getName).collect(java.util.stream.Collectors.toSet());
        return new ClassLoader(parent) {
            @Override protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!names.contains(name)) return super.loadClass(name, resolve);
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) {
                        try {
                            Class<?> template = Class.forName(name, false, getParent());
                            byte[] b = bytes(template);
                            c = defineClass(name, b, 0, b.length);
                        } catch (Exception e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    if (resolve) resolveClass(c);
                    return c;
                }
            }
        };
    }
    private static void round(ClassDefinition... defs) {
        List<Runnable> queue = new ArrayList<>();
        RemoldAgent.setMainThreadDispatcher(queue::add);
        RemoldAgent.processAnnotations(java.util.Arrays.asList(defs));
        assertEquals(defs.length, queue.size());
        queue.forEach(Runnable::run);
    }
    @Test void distinctChildrenWithDifferentLoaderParentsBothReceiveStaticCallback() throws Exception {
        ClassLoader a = isolated(SharedParent.class, ChildA.class);
        ClassLoader b = isolated(SharedParent.class, ChildB.class);
        Class<?> ca = Class.forName(ChildA.class.getName(), true, a);
        Class<?> cb = Class.forName(ChildB.class.getName(), true, b);
        assertNotSame(ca.getSuperclass(), cb.getSuperclass());
        assertEquals(ca.getSuperclass().getName(), cb.getSuperclass().getName());
        round(new ClassDefinition(ca, bytes(ChildA.class)), new ClassDefinition(cb, bytes(ChildB.class)));
        assertEquals(1, ca.getSuperclass().getField("hits").getInt(null));
        assertEquals(1, cb.getSuperclass().getField("hits").getInt(null));
    }
    @Test void sameLoaderInheritedStaticStillDedupsAcrossDistinctChildren() throws Exception {
        ClassLoader loader = isolated(SharedParent.class, ChildA.class, ChildB.class);
        Class<?> ca = Class.forName(ChildA.class.getName(), true, loader);
        Class<?> cb = Class.forName(ChildB.class.getName(), true, loader);
        round(new ClassDefinition(cb, bytes(ChildB.class)), new ClassDefinition(ca, bytes(ChildA.class)));
        assertEquals(1, ca.getSuperclass().getField("hits").getInt(null));
    }

    @Test void childrenInDifferentLoadersWithSharedParentStillDedup() throws Exception {
        ClassLoader parent = isolated(SharedParent.class);
        ClassLoader a = isolated(parent, ChildA.class);
        ClassLoader b = isolated(parent, ChildB.class);
        Class<?> ca = Class.forName(ChildA.class.getName(), true, a);
        Class<?> cb = Class.forName(ChildB.class.getName(), true, b);
        assertEquals(ca.getSuperclass(), cb.getSuperclass());
        round(new ClassDefinition(ca, bytes(ChildA.class)), new ClassDefinition(cb, bytes(ChildB.class)));
        assertEquals(1, ca.getSuperclass().getField("hits").getInt(null));
    }
}
