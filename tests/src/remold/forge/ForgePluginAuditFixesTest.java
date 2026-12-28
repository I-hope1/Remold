package remold.forge;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ForgePluginAuditFixesTest {

    static class ASMEventHandler {
    }

    static class FakeEventBus {
        final Map<Object, List<Object>> listeners = new ConcurrentHashMap<>();
        final List<String> ops = new ArrayList<>();

        public void register(Object target) {
            ops.add("register:" + target.getClass().getSimpleName());
            listeners.put(target, Collections.singletonList(new ASMEventHandler()));
        }

        public void unregister(Object target) {
            ops.add("unregister:" + target.getClass().getSimpleName());
            listeners.remove(target);
        }
    }

    static class BaseListener {
        @SubscribeEvent
        public void onBaseEvent() {
        }
    }

    static class SubListener extends BaseListener {
    }

    static class PlainBase {
    }

    static class SubWithOwnListener extends PlainBase {
        @SubscribeEvent
        public void onOwnEvent() {
        }
    }

    @Test
    void redefiningSuperclassRefreshesRegisteredSubclassInstance() {
        FakeEventBus bus = new FakeEventBus();
        SubListener sub = new SubListener();
        bus.register(sub);
        bus.ops.clear();

        ForgeEventBusRefresher refresher = new ForgeEventBusRefresher(null);
        refresher.refreshClassesOnBuses(List.of(BaseListener.class), List.of(bus));

        assertEquals(List.of("unregister:SubListener", "register:SubListener"), bus.ops);
        assertTrue(bus.listeners.containsKey(sub));
    }

    @Test
    void redefiningPlainSuperclassKeepsSubclassWithOwnSubscribeEventRegistered() {
        FakeEventBus bus = new FakeEventBus();
        SubWithOwnListener sub = new SubWithOwnListener();
        bus.register(sub);
        bus.ops.clear();

        ForgeEventBusRefresher refresher = new ForgeEventBusRefresher(null);
        refresher.refreshClassesOnBuses(List.of(PlainBase.class), List.of(bus));

        assertEquals(List.of("unregister:SubWithOwnListener", "register:SubWithOwnListener"), bus.ops);
        assertTrue(bus.listeners.containsKey(sub));
    }
}
