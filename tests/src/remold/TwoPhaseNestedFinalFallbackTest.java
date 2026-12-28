package remold;

import org.junit.jupiter.api.Test;
import org.objectweb.asm.*;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class TwoPhaseNestedFinalFallbackTest {
    private static byte[] bytes(Class<?> type) throws Exception {
        try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return Objects.requireNonNull(in).readAllBytes();
        }
    }

    // Actual javac class files; change only an ordinary string constant in valid method bodies.
    private static byte[] newBody(byte[] base) {
        ClassReader reader = new ClassReader(base);
        ClassWriter writer = new ClassWriter(reader, 0);
        reader.accept(new ClassVisitor(Opcodes.ASM9, writer) {
            @Override public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9, super.visitMethod(access,name,desc,sig,exceptions)) {
                    @Override public void visitLdcInsn(Object value) {
                        super.visitLdcInsn("version1".equals(value) ? "version2" : value);
                    }
                };
            }
        }, 0);
        return writer.toByteArray();
    }

    @Test void fallbackMustNotCommitOverlappingSibling() throws Exception { run(false); }
    @Test void fallbackMustNotDependOnTransactionOrder() throws Exception { run(true); }

    private void run(boolean reverse) throws Exception {
        String a = "remold.NestedFinalFallbackHost";
        String b = a + "$1";
        String c = b + "$1";
        String d = "remold.NestedFinalFallbackOther";
        String e = d + "$1";
        Map<String, Class<?>> classes = new LinkedHashMap<>();
        Map<String, byte[]> oldBytes = new LinkedHashMap<>(), newBytes = new LinkedHashMap<>();
        List<ClassDefinition> definitions = new ArrayList<>();
        Instrumentation oldInst = RemoldAgent.getInstrumentation();
        List<Set<String>> attempts = new ArrayList<>();
        try {
            for (String name : List.of(a,b,c,d,e)) {
                Class<?> clazz = Class.forName(name,false,getClass().getClassLoader());
                classes.put(name,clazz);
                byte[] old = bytes(clazz), updated = newBody(old);
                assertFalse(Arrays.equals(old,updated), "fixture V2 must differ: "+name);
                oldBytes.put(name,old); newBytes.put(name,updated);
                RemoldAgent.loadedClassesMap.put(name,clazz);
                definitions.add(new ClassDefinition(clazz,updated));
            }
            var oldGroups = AnonClassAligner.groupBatchAnons(oldBytes);
            var newGroups = AnonClassAligner.groupBatchAnons(newBytes);
            assertEquals(Set.of(b),newGroups.get(a).keySet());
            assertEquals(Set.of(c),newGroups.get(b).keySet());
            assertEquals(Set.of(e),newGroups.get(d).keySet());
            List<RemoldAgent.AlignmentTransaction> txs = new ArrayList<>();
            for (String host : List.of(a,b,d)) {
                var oldAnon=oldGroups.get(host);
                var newAnon=newGroups.get(host);
                var res=RemoldAgent.alignAnonClasses(host.replace('.','/'),newBytes.get(host),oldAnon,newAnon,
                    name -> oldBytes.get(name.replace('/','.')), name -> newBytes.get(name.replace('/','.')),
                    x -> false,Set.of());
                var tx=new RemoldAgent.AlignmentTransaction(host);
                tx.pinOldBytes.putAll(oldAnon);
                res.alignedAnonClasses.forEach((name,bc)->{
                    String dot=name.replace('/','.');
                    tx.targetClasses.add(dot);
                    tx.pendingAdds.put(name,bc);
                    tx.cacheUpdates.put(dot,bc);
                });
                txs.add(tx);
            }
            var outer=txs.get(0); var inner=txs.get(1); var unrelated=txs.get(2);
            assertEquals(Set.of(b),outer.targetClasses);
            assertEquals(Set.of(c),inner.targetClasses);
            assertEquals(Set.of(e),unrelated.targetClasses);
            assertFalse(Arrays.equals(oldBytes.get(c),inner.cacheUpdates.get(c)),"new aligned inner bytes must differ");
            if(reverse) Collections.reverse(txs);
            System.out.println("groups="+txs.stream().map(t->t.hostName+"->"+t.targetClasses).toList());
            Instrumentation scripted=(Instrumentation)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Instrumentation.class},(p,m,args)->{
                    switch(m.getName()) {
                        case "redefineClasses":
                            ClassDefinition[] defs=(ClassDefinition[])args[0];
                            Set<String> names=new LinkedHashSet<>();
                            for(var def:defs) names.add(def.getDefinitionClass().getName());
                            attempts.add(names);
                            if(names.contains(a)) throw new java.lang.instrument.UnmodifiableClassException("fixture host rejected");
                            return null; // simulated success: never mutates JVM classes
                        case "isModifiableClass": case "isRedefineClassesSupported": case "isRetransformClassesSupported": return true;
                        case "getAllLoadedClasses": case "getInitiatedClasses": return new Class<?>[0];
                        case "getObjectSize": return 0L;
                        default: return m.getReturnType()==boolean.class?false:null;
                    }
                });
            RemoldAgent.swapInstrumentationForTest(scripted);
            TwoPhaseCoordinator.STAGE_C_OPERATION=null;
            var outcome=TwoPhaseCoordinator.applyRedefinitions(definitions,newBytes.keySet(),txs,new RemoldAgent.RoundSkips());
            assertEquals(newBytes.keySet(),attempts.get(0));
            assertTrue(attempts.contains(Set.of(a)));
            assertTrue(attempts.contains(Set.of(c)));
            // Successfully submitted definitions cannot be undone by bookkeeping; preserve truthful successful set.
            assertEquals(Set.of(b,c,d,e),outcome.successful());
            assertTrue(unrelated.committed,"independent group must commit");
            assertArrayEquals(unrelated.cacheUpdates.get(e),AnnotationTransformer.pendingAlignedClasses.get(e));
            System.out.println("reverse="+reverse+"; actual scripted successful="+outcome.successful()+"; rolledBack="+outcome.rolledBack()+
                "; outer.committed="+outer.committed+"; inner.committed="+inner.committed+"; unrelated.committed="+unrelated.committed+
                "; inner pending old="+Arrays.equals(oldBytes.get(c),AnnotationTransformer.pendingAlignedClasses.get(c)));
            assertAll(
                ()->assertEquals(Set.of(a,b,c),outcome.rolledBack(),"connected group must be marked inconsistent"),
                ()->assertFalse(outer.committed),
                ()->assertFalse(inner.committed,"must not commit an overlapping alignment transaction"),
                ()->assertArrayEquals(oldBytes.get(c),AnnotationTransformer.pendingAlignedClasses.get(c),"pin old inner pending bytes")
            );
        } finally {
            TwoPhaseCoordinator.STAGE_C_OPERATION=null;
            RemoldAgent.swapInstrumentationForTest(oldInst);
            for(String name:classes.keySet()) {
                RemoldAgent.loadedClassesMap.remove(name);
                RemoldAgent.bytecodeCache.remove(name);
                AnnotationTransformer.pendingAlignedClasses.remove(name);
                AnnotationTransformer.pendingAlignedClasses.remove(name.replace('.','/'));
            }
        }
    }
}

class NestedFinalFallbackHost {
    static Runnable make() {
        System.out.print("version1");
        return new Runnable() {
            public void run() {
                System.out.print("version1");
                Runnable child = new Runnable() { public void run() { System.out.print("version1"); } };
                child.run();
            }
        };
    }
}
class NestedFinalFallbackOther {
    static Runnable make() {
        System.out.print("version1");
        return new Runnable(){ public void run(){ System.out.print("version1"); } };
    }
}
