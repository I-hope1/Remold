package remold;

import org.junit.jupiter.api.Test;
import remold.ref.InitFix;
import java.io.InputStream;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

class TwoPhaseNestedAbortTest {
    static final CountDownLatch ENTER = new CountDownLatch(1);
    static final CountDownLatch RELEASE = new CountDownLatch(1);

    static void awaitInitialization() {
        ENTER.countDown();
        try {
            if (!RELEASE.await(15, TimeUnit.SECONDS)) throw new AssertionError("fixture timeout");
        } catch (InterruptedException e) { throw new AssertionError(e); }
    }

    private static byte[] bytes(Class<?> type) throws Exception {
        try (InputStream in = type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
            return Objects.requireNonNull(in).readAllBytes();
        }
    }

    @Test
    void nestedGroupAbortWithholdsStageCInConnectedGroup() throws Exception {
        String a = "remold.NestedAbortHost";
        String b = a + "$1";
        String c = b + "$1";
        String unrelated = "remold.NestedAbortOther";
        Map<String, Class<?>> classes = new LinkedHashMap<>();
        Map<String, byte[]> bytecodes = new LinkedHashMap<>();
        List<ClassDefinition> definitions = new ArrayList<>();
        Instrumentation oldInst = RemoldAgent.getInstrumentation();
        AtomicReference<Throwable> initError = new AtomicReference<>();
        AtomicReference<Thread> initThread = new AtomicReference<>();
        List<Set<String>> stageA = new ArrayList<>();
        Set<String> stageC = new LinkedHashSet<>();
        try {
            for (String name : List.of(a,b,c,unrelated)) {
                Class<?> clazz = Class.forName(name,false,getClass().getClassLoader());
                classes.put(name,clazz);
                byte[] bc = bytes(clazz);
                bytecodes.put(name,bc);
                RemoldAgent.loadedClassesMap.put(name,clazz);
                definitions.add(new ClassDefinition(clazz,bc));
            }
            var groups = AnonClassAligner.groupBatchAnons(bytecodes);
            assertEquals(Set.of(b),groups.get(a).keySet(), "javac outer anon belongs to A");
            assertEquals(Set.of(c),groups.get(b).keySet(), "javac nested anon belongs to B");
            List<RemoldAgent.AlignmentTransaction> txs = new ArrayList<>();
            for (String host : List.of(a,b)) {
                var anon = groups.get(host);
                var res = RemoldAgent.alignAnonClasses(host.replace('.','/'),bytecodes.get(host),anon,anon,
                    name -> bytecodes.get(name.replace('/','.')), name -> bytecodes.get(name.replace('/','.')),
                    x -> false,Set.of());
                var tx = new RemoldAgent.AlignmentTransaction(host);
                tx.pinOldBytes.putAll(anon);
                res.alignedAnonClasses.forEach((name,bc)->{
                    String dot=name.replace('/','.');
                    tx.targetClasses.add(dot);
                    tx.pendingAdds.put(name,bc);
                    tx.cacheUpdates.put(dot,bc);
                });
                txs.add(tx);
            }
            assertEquals(Set.of(b),txs.get(0).targetClasses);
            assertEquals(Set.of(c),txs.get(1).targetClasses);
            System.out.println("production grouping: " + txs.get(0).hostName + " -> " + txs.get(0).targetClasses
                + "; " + txs.get(1).hostName + " -> " + txs.get(1).targetClasses);
            assertFalse(InitFix.isInitializationInFlight(classes.get(a)));
            Instrumentation scripted=(Instrumentation) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{Instrumentation.class}, (p,m,args)->{
                switch(m.getName()) {
                    case "redefineClasses":
                        ClassDefinition[] defs=(ClassDefinition[]) args[0];
                        Set<String> names=new LinkedHashSet<>();
                        for (var d:defs) names.add(d.getDefinitionClass().getName());
                        stageA.add(names);
                        if (initThread.get()==null) {
                            Thread t=new Thread(()->{
                                try { Class.forName(a,true,getClass().getClassLoader()); }
                                catch(Throwable ex) { initError.set(ex); }
                            },"fixture-clinit");
                            t.setDaemon(true);
                            initThread.set(t);
                            t.start();
                            if (!ENTER.await(5,TimeUnit.SECONDS)) throw new AssertionError("initializer did not start");
                            if (!InitFix.isInitializationInFlight(classes.get(a))) throw new AssertionError("missing in-flight precondition");
                        }
                        return null;
                    case "isModifiableClass": case "isRedefineClassesSupported": case "isRetransformClassesSupported": return true;
                    case "getAllLoadedClasses": case "getInitiatedClasses": return new Class<?>[0];
                    case "getObjectSize": return 0L;
                    default:
                        return m.getReturnType()==boolean.class ? false : null;
                }
            });
            RemoldAgent.swapInstrumentationForTest(scripted);
            TwoPhaseCoordinator.STAGE_C_OPERATION = defs -> {
                for(var d:defs) stageC.add(d.getDefinitionClass().getName());
                return true; // never actually redefine the JVM; observe coordinator decisions only
            };
            var outcome=TwoPhaseCoordinator.applyTwoPhase(definitions,bytecodes,bytecodes.keySet(),txs,
                new RemoldAgent.RoundSkips(),Set.of());
            assertEquals(List.of(bytecodes.keySet()),stageA,"all classes reach simulated Stage A");
            assertTrue(InitFix.isInitializationInFlight(classes.get(a)));
            assertTrue(stageC.contains(unrelated),"unrelated group should complete");
            assertTrue(outcome.successful().contains(unrelated));
            System.out.println("stageC="+stageC+"; successful="+outcome.successful()+"; rolledBack="+outcome.rolledBack());
            assertEquals(Set.of(unrelated),stageC,"outer abort must withhold the whole connected nested group");
        } finally {
            RELEASE.countDown();
            Thread t=initThread.get();
            if(t!=null) t.join(5000);
            TwoPhaseCoordinator.STAGE_C_OPERATION=null;
            RemoldAgent.swapInstrumentationForTest(oldInst);
            for(String name:classes.keySet()) {
                RemoldAgent.loadedClassesMap.remove(name);
                RemoldAgent.bytecodeCache.remove(name);
                AnnotationTransformer.pendingAlignedClasses.remove(name);
                AnnotationTransformer.pendingAlignedClasses.remove(name.replace('.','/'));
            }
            assertNull(initError.get(),"fixture initializer must complete normally");
        }
    }
}

// Ordinary javac anonymous-class nesting; no artificial overlap in the input group map.
class NestedAbortHost {
    static { TwoPhaseNestedAbortTest.awaitInitialization(); }
    static Runnable make() {
        return new Runnable() {
            public void run() {
                Runnable child = new Runnable() { public void run() {} };
                child.run();
            }
        };
    }
}
class NestedAbortOther { public int value() { return 42; } }
