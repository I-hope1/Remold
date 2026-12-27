package remold.forge;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link ForgeEventBusRefresher} bus/target ownership, unregister-only on last
 * listener removal, multi-bus isolation, separate handling of static/instance/Method/Consumer
 * registrations, and weak-key re-registration recovery.
 */
@DisplayName("Forge/NeoForge EventBus Refresher Lifecycle")
public class ForgeEventBusRefresherTest {

	/**
	 * Faithful mirror of NeoForge EventBus 8.0.5's {@code listeners} map and strict
	 * {@code register(Object)} contract (throws {@link IllegalArgumentException} when a class,
	 * instance, or method has zero matching {@code @SubscribeEvent} methods).
	 */
	static final class StrictTestBus {
		final ConcurrentHashMap<Object, List<Object>> listeners = new ConcurrentHashMap<>();
		final List<String> ops = new ArrayList<>();

		static final class SubscribeEventListener {
			final Object target;
			final Method method;

			SubscribeEventListener(Object target, Method method) {
				this.target = target;
				this.method = method;
			}
		}

		static final class ConsumerEventHandler {
			final Consumer<Object> consumer;

			ConsumerEventHandler(Consumer<Object> consumer) {
				this.consumer = consumer;
			}
		}

		public void register(Object target) {
			ops.add("register:" + describe(target));
			if (listeners.containsKey(target)) return;
			List<Object> added = new ArrayList<>();
			if (target instanceof Method) {
				Method m = (Method) target;
				if (!Modifier.isStatic(m.getModifiers()) || !m.isAnnotationPresent(SubscribeEvent.class)) {
					throw new IllegalArgumentException("Method is not static @SubscribeEvent: " + m);
				}
				added.add(new SubscribeEventListener(m, m));
			} else if (target instanceof Class<?>) {
				Class<?> cls = (Class<?>) target;
				for (Method m : cls.getDeclaredMethods()) {
					if (Modifier.isStatic(m.getModifiers()) && m.isAnnotationPresent(SubscribeEvent.class)) {
						added.add(new SubscribeEventListener(cls, m));
					}
				}
				if (added.isEmpty()) {
					throw new IllegalArgumentException(cls + " has no static @SubscribeEvent methods");
				}
			} else {
				Class<?> cls = target.getClass();
				for (Method m : cls.getDeclaredMethods()) {
					if (!Modifier.isStatic(m.getModifiers()) && m.isAnnotationPresent(SubscribeEvent.class)) {
						added.add(new SubscribeEventListener(target, m));
					}
				}
				if (added.isEmpty()) {
					throw new IllegalArgumentException(cls + " has no instance @SubscribeEvent methods");
				}
			}
			listeners.put(target, added);
		}

		public void addListener(Consumer<Object> consumer) {
			ops.add("addListener:" + consumer.getClass().getSimpleName());
			listeners.put(consumer, Collections.singletonList(new ConsumerEventHandler(consumer)));
		}

		public void unregister(Object target) {
			ops.add("unregister:" + describe(target));
			listeners.remove(target);
		}

		private static String describe(Object target) {
			if (target instanceof Class<?>) return ((Class<?>) target).getSimpleName();
			if (target instanceof Method) return ((Method) target).getDeclaringClass().getSimpleName()
				+ "#" + ((Method) target).getName();
			return "inst:" + target.getClass().getSimpleName();
		}
	}

	static final class ActiveStaticSub {
		@SubscribeEvent
		public static void onEvent(Object e) { }
	}

	/** Simulates a class after its last @SubscribeEvent was removed while @EventBusSubscriber remains. */
	@EventBusSubscriber
	static final class ZeroListenerStaticSub {
		public static void onEvent(Object e) { }
	}

	static final class UnregisteredStaticSub {
		@SubscribeEvent
		public static void onEvent(Object e) { }
	}

	static final class ActiveInstanceSub {
		@SubscribeEvent
		public void onEvent(Object e) { }
	}

	static final class ZeroListenerInstanceSub {
		public void onEvent(Object e) { }
	}

	static final class ConsumerClassSub implements Consumer<Object> {
		final AtomicInteger calls = new AtomicInteger();

		@Override
		public void accept(Object e) {
			calls.incrementAndGet();
		}
	}

	static final class MethodSubHolder {
		@SubscribeEvent
		public static void activeHandler(Object e) { }

		public static void removedAnnotationHandler(Object e) { }
	}

	@Test
	@DisplayName("removing last static @SubscribeEvent unregisters only and never registers on unrelated bus")
	void lastStaticListenerRemovalUnregistersOnlyAndIsolatesBuses() {
		StrictTestBus busA = new StrictTestBus();
		StrictTestBus busB = new StrictTestBus();
		// Simulate V1 already registered ZeroListenerStaticSub on busA before V2 removed @SubscribeEvent
		busA.listeners.put(ZeroListenerStaticSub.class,
			Collections.singletonList(new StrictTestBus.SubscribeEventListener(ZeroListenerStaticSub.class, null)));
		busA.register(ActiveStaticSub.class);
		busA.ops.clear();
		busB.ops.clear();

		ForgeEventBusRefresher refresher = new ForgeEventBusRefresher(null);

		// Unrelated class refresh must leave busA's ZeroListenerStaticSub intact
		refresher.refreshClassesOnBuses(List.of(UnregisteredStaticSub.class), List.of(busA, busB));
		assertTrue(busA.listeners.containsKey(ZeroListenerStaticSub.class),
			"Unrelated refresh must not remove other listeners");
		assertFalse(busA.listeners.containsKey(UnregisteredStaticSub.class),
			"Unregistered class must NEVER be gratuitously registered on busA");
		assertFalse(busB.listeners.containsKey(UnregisteredStaticSub.class),
			"Unregistered class must NEVER be gratuitously registered on busB");
		assertTrue(busA.ops.isEmpty());
		assertTrue(busB.ops.isEmpty());

		// Target class refresh: must unregister ZeroListenerStaticSub from busA ONLY, and NOT call register()
		refresher.refreshClassesOnBuses(List.of(ZeroListenerStaticSub.class), List.of(busA, busB));
		assertFalse(busA.listeners.containsKey(ZeroListenerStaticSub.class),
			"Last-listener removal must unregister ZeroListenerStaticSub from busA");
		assertEquals(List.of("unregister:ZeroListenerStaticSub"), busA.ops,
			"Must unregister ONLY without calling register() on a 0-listener class");
		assertTrue(busB.ops.isEmpty(), "Must not touch unrelated busB");
		assertTrue(busA.listeners.containsKey(ActiveStaticSub.class),
			"Other listeners on busA must remain registered");
	}

	@Test
	@DisplayName("active static subscriber refreshes ONLY on the bus where it is actually registered")
	void activeStaticSubscriberRefreshesOnlyOnOwningBus() {
		StrictTestBus busA = new StrictTestBus();
		StrictTestBus busB = new StrictTestBus();
		busA.register(ActiveStaticSub.class);
		busA.ops.clear();

		ForgeEventBusRefresher refresher = new ForgeEventBusRefresher(null);
		refresher.refreshClassesOnBuses(List.of(ActiveStaticSub.class), List.of(busA, busB));

		assertEquals(List.of("unregister:ActiveStaticSub", "register:ActiveStaticSub"), busA.ops);
		assertTrue(busB.ops.isEmpty(), "Must NOT register ActiveStaticSub onto busB");
		assertFalse(busB.listeners.containsKey(ActiveStaticSub.class));
	}

	@Test
	@DisplayName("instance registrations, direct Method registrations, and addListener Consumers are handled separately")
	void instanceMethodAndConsumerRegistrationsHandledSeparately() throws Exception {
		StrictTestBus bus = new StrictTestBus();

		ActiveInstanceSub activeInst = new ActiveInstanceSub();
		ZeroListenerInstanceSub zeroInst = new ZeroListenerInstanceSub();
		ConsumerClassSub consumerSub = new ConsumerClassSub();
		Method activeMethod = MethodSubHolder.class.getDeclaredMethod("activeHandler", Object.class);
		Method removedMethod = MethodSubHolder.class.getDeclaredMethod("removedAnnotationHandler", Object.class);

		bus.register(activeInst);
		bus.listeners.put(zeroInst,
			Collections.singletonList(new StrictTestBus.SubscribeEventListener(zeroInst, null)));
		bus.addListener(consumerSub);
		bus.register(activeMethod);
		bus.listeners.put(removedMethod,
			Collections.singletonList(new StrictTestBus.SubscribeEventListener(removedMethod, removedMethod)));
		bus.ops.clear();

		ForgeEventBusRefresher refresher = new ForgeEventBusRefresher(null);
		refresher.refreshClassesOnBuses(
			List.of(ActiveInstanceSub.class, ZeroListenerInstanceSub.class, ConsumerClassSub.class, MethodSubHolder.class),
			List.of(bus)
		);

		// Active instance: unregistered & re-registered as instance (NOT Class<?>)
		assertTrue(bus.listeners.containsKey(activeInst));
		assertFalse(bus.listeners.containsKey(ActiveInstanceSub.class));
		assertTrue(bus.ops.contains("unregister:inst:ActiveInstanceSub"));
		assertTrue(bus.ops.contains("register:inst:ActiveInstanceSub"));

		// Zero-listener instance: unregistered ONLY
		assertFalse(bus.listeners.containsKey(zeroInst));
		assertTrue(bus.ops.contains("unregister:inst:ZeroListenerInstanceSub"));
		assertFalse(bus.ops.contains("register:inst:ZeroListenerInstanceSub"));

		// addListener Consumer: MUST NOT be touched or unregistered!
		assertTrue(bus.listeners.containsKey(consumerSub),
			"ConsumerEventHandler added via addListener must NOT be unregistered");
		assertFalse(bus.ops.contains("unregister:inst:ConsumerClassSub"));

		// Direct Method registrations: active refreshed, removed-annotation unregistered ONLY
		assertTrue(bus.listeners.containsKey(activeMethod));
		assertFalse(bus.listeners.containsKey(removedMethod));
		assertTrue(bus.ops.contains("unregister:MethodSubHolder#activeHandler"));
		assertTrue(bus.ops.contains("register:MethodSubHolder#activeHandler"));
		assertTrue(bus.ops.contains("unregister:MethodSubHolder#removedAnnotationHandler"));
		assertFalse(bus.ops.contains("register:MethodSubHolder#removedAnnotationHandler"));
	}

	/**
	 * Faithful mirror of Forge EventBus 6.2.8's {@code listeners} map:
	 * {@code register(...)} stores {@code ASMEventHandler} entries, while {@code addListener(Consumer)}
	 * stores an {@code IEventListener} lambda (or {@code NamedEventListener} when debug naming is enabled)
	 * rather than NeoForge's {@code ConsumerEventHandler}.
	 */
	static final class Forge6TestBus {
		@FunctionalInterface
		interface IEventListener {
			void invoke(Object event);
		}

		static final class ASMEventHandler implements IEventListener {
			final Object target;
			final Method method;

			ASMEventHandler(Object target, Method method) {
				this.target = target;
				this.method = method;
			}

			@Override
			public void invoke(Object event) {
			}
		}

		static final class NamedEventListener implements IEventListener {
			final IEventListener delegate;

			NamedEventListener(IEventListener delegate) {
				this.delegate = delegate;
			}

			@Override
			public void invoke(Object event) {
				delegate.invoke(event);
			}
		}

		final ConcurrentHashMap<Object, List<IEventListener>> listeners = new ConcurrentHashMap<>();
		final List<String> ops = new ArrayList<>();

		public void register(Object target) {
			ops.add("register:" + describe(target));
			if (listeners.containsKey(target)) return;
			List<IEventListener> added = new ArrayList<>();
			if (target instanceof Class<?>) {
				Class<?> cls = (Class<?>) target;
				for (Method m : cls.getDeclaredMethods()) {
					if (Modifier.isStatic(m.getModifiers()) && m.isAnnotationPresent(SubscribeEvent.class)) {
						added.add(new ASMEventHandler(cls, m));
					}
				}
			} else {
				Class<?> cls = target.getClass();
				for (Method m : cls.getDeclaredMethods()) {
					if (!Modifier.isStatic(m.getModifiers()) && m.isAnnotationPresent(SubscribeEvent.class)) {
						added.add(new ASMEventHandler(target, m));
					}
				}
			}
			if (!added.isEmpty()) {
				listeners.put(target, added);
			}
		}

		public void addListener(Consumer<Object> consumer, boolean wrapWithNamed) {
			ops.add("addListener:" + consumer.getClass().getSimpleName());
			IEventListener lambda = event -> consumer.accept(event);
			IEventListener entry = wrapWithNamed ? new NamedEventListener(lambda) : lambda;
			listeners.put(consumer, Collections.singletonList(entry));
		}

		public void unregister(Object target) {
			ops.add("unregister:" + describe(target));
			listeners.remove(target);
		}

		public void post(Object event) {
			for (List<IEventListener> list : listeners.values()) {
				for (IEventListener l : list) {
					l.invoke(event);
				}
			}
		}

		private static String describe(Object target) {
			if (target instanceof Class<?>) return ((Class<?>) target).getSimpleName();
			return "inst:" + target.getClass().getSimpleName();
		}
	}

	static final class NamedForgeConsumer implements Consumer<Object> {
		final AtomicInteger calls = new AtomicInteger();

		@Override
		public void accept(Object event) {
			calls.incrementAndGet();
		}
	}

	@Test
	@DisplayName("R06: Forge 6.2.8 addListener named Consumer survives refresh while ASMEventHandler instances refresh")
	void forge6NamedConsumerSurvivesRefreshWhileAsmHandlersRefresh() {
		Forge6TestBus bus = new Forge6TestBus();

		NamedForgeConsumer lambdaConsumer = new NamedForgeConsumer();
		NamedForgeConsumer namedWrapperConsumer = new NamedForgeConsumer();
		ActiveInstanceSub activeInst = new ActiveInstanceSub();
		ZeroListenerInstanceSub zeroInst = new ZeroListenerInstanceSub();

		bus.addListener(lambdaConsumer, false);
		bus.addListener(namedWrapperConsumer, true);
		bus.register(activeInst);
		// Simulate V1 already registered zeroInst via register(instance) before V2 removed @SubscribeEvent
		bus.listeners.put(zeroInst,
			Collections.singletonList(new Forge6TestBus.ASMEventHandler(zeroInst, null)));
		bus.ops.clear();

		// Precondition baseline: event 1 increments both named Consumers
		bus.post("ev1");
		assertEquals(1, lambdaConsumer.calls.get(), "Precondition: lambda-wrapped Consumer must receive ev1");
		assertEquals(1, namedWrapperConsumer.calls.get(), "Precondition: NamedEventListener Consumer must receive ev1");

		ForgeEventBusRefresher refresher = new ForgeEventBusRefresher(null);
		refresher.refreshClassesOnBuses(
			List.of(NamedForgeConsumer.class, ActiveInstanceSub.class, ZeroListenerInstanceSub.class),
			List.of(bus)
		);

		// Post-refresh events 2 and 3 must still fire both named Consumers (1 -> 2 -> 3, never 1 -> 2 -> 2)
		bus.post("ev2");
		assertEquals(2, lambdaConsumer.calls.get(), "Lambda-wrapped Consumer must still receive ev2 after refresh");
		assertEquals(2, namedWrapperConsumer.calls.get(), "NamedEventListener Consumer must still receive ev2 after refresh");
		bus.post("ev3");
		assertEquals(3, lambdaConsumer.calls.get(), "Lambda-wrapped Consumer must still receive ev3 after refresh");
		assertEquals(3, namedWrapperConsumer.calls.get(), "NamedEventListener Consumer must still receive ev3 after refresh");

		assertTrue(bus.listeners.containsKey(lambdaConsumer),
			"Forge 6.2.8 lambda-wrapped addListener Consumer must NOT be unregistered");
		assertTrue(bus.listeners.containsKey(namedWrapperConsumer),
			"Forge 6.2.8 NamedEventListener addListener Consumer must NOT be unregistered");
		assertFalse(bus.ops.contains("unregister:inst:NamedForgeConsumer"),
			"Refresher must NEVER call unregister on a named Consumer added via addListener");

		// Control: ASMEventHandler instances registered via register(instance) MUST still be refreshed / unregistered
		assertTrue(bus.listeners.containsKey(activeInst), "Active ASMEventHandler instance must stay registered");
		assertTrue(bus.ops.contains("unregister:inst:ActiveInstanceSub"));
		assertTrue(bus.ops.contains("register:inst:ActiveInstanceSub"));

		assertFalse(bus.listeners.containsKey(zeroInst),
			"Zero-listener ASMEventHandler instance must be unregistered");
		assertTrue(bus.ops.contains("unregister:inst:ZeroListenerInstanceSub"));
		assertFalse(bus.ops.contains("register:inst:ZeroListenerInstanceSub"));
	}

	@Test
	@DisplayName("R06: fail-closed whitelist skips unknown or mixed IEventListener wrappers")
	void unknownOrMixedListenerEntriesAreSkippedFailClosed() {
		Forge6TestBus bus = new Forge6TestBus();
		ActiveInstanceSub mixedInst = new ActiveInstanceSub();
		List<Forge6TestBus.IEventListener> mixed = new ArrayList<>();
		mixed.add(new Forge6TestBus.ASMEventHandler(mixedInst, null));
		mixed.add(event -> { });
		bus.listeners.put(mixedInst, mixed);

		ForgeEventBusRefresher refresher = new ForgeEventBusRefresher(null);
		refresher.refreshClassesOnBuses(List.of(ActiveInstanceSub.class), List.of(bus));

		assertTrue(bus.listeners.containsKey(mixedInst),
			"Mixed ASMEventHandler + lambda entry must NOT be unregistered (would drop addListener consumer)");
		assertTrue(bus.ops.isEmpty(), "Mixed listener entry must be skipped fail-closed");
	}
}
