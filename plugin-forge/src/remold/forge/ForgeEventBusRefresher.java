package remold.forge;

import java.lang.annotation.Annotation;
import java.lang.instrument.ClassDefinition;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.BiConsumer;

import remold.HotswapBatchListener;
import remold.RemoldAgent;

/**
 * Minecraft Forge 与 NeoForge 事件总线 (EventBus) 监听器动态刷新器。
 *
 * <p>基于各活动 {@code IEventBus} 的真实 {@code listeners} 注册表判断实际归属（区分静态 {@code Class}、
 * 实例对象、单 {@code Method} 以及由 {@code addListener} 注册的监听器）：</p>
 * <ul>
 *   <li>仅针对在该总线上<b>实际已注册</b>的目标执行刷新，绝不向无关总线或未注册类盲目 {@code register}；</li>
 *   <li>当目标类的最后一个 {@code @SubscribeEvent} 监听方法被移除时，仅执行 {@code unregister} 而不调用
 *       {@code register}（上游总线对零监听方法的类会抛 {@code IllegalArgumentException}），并以弱引用记住
 *       总线归属，便于后续热更重新加回注解时仅在原总线恢复注册；</li>
 *   <li>实例条目采用 fail-closed 白名单判定：仅刷新明确由 {@code register(instance)} 产生的已知监听器包装类
 *       （NeoForge {@code SubscribeEventListener} / Forge {@code ASMEventHandler}），跳过 {@code addListener}
 *       产生的 {@code ConsumerEventHandler}、lambda、{@code NamedEventListener} 及未知监听器，避免误注销。</li>
 * </ul>
 */
public final class ForgeEventBusRefresher implements HotswapBatchListener {

	private final Instrumentation inst;

	/**
	 * 因移除全部静态 {@code @SubscribeEvent} 方法而被本类主动注销的静态订阅类：bus -> weak set of Class。
	 * 两层均采用弱引用（不变量 2），不持有任何总线、Class 或 ClassLoader 强引用。
	 */
	private final Map<Object, Map<Class<?>, Boolean>> removedStaticByBus =
		Collections.synchronizedMap(new WeakHashMap<>());

	/**
	 * 因移除全部实例 {@code @SubscribeEvent} 方法而被本类主动注销的实例订阅者：bus -> weak set of instance。
	 */
	private final Map<Object, Map<Object, Boolean>> removedInstancesByBus =
		Collections.synchronizedMap(new WeakHashMap<>());

	public ForgeEventBusRefresher(Instrumentation inst) {
		this.inst = inst;
	}

	@Override
	public void afterInternalBatch(List<ClassDefinition> redefinedClasses) {
		if (redefinedClasses == null || redefinedClasses.isEmpty()) {
			return;
		}

		List<Class<?>> classes = new ArrayList<>(redefinedClasses.size());
		for (ClassDefinition cd : redefinedClasses) {
			if (cd != null && cd.getDefinitionClass() != null) {
				classes.add(cd.getDefinitionClass());
			}
		}

		refreshClasses(classes);
	}

	@Override
	public void onExternalClassRedefined(Class<?> clazz, byte[] wovenBytes) {
		if (clazz != null) {
			refreshClasses(Collections.singletonList(clazz));
		}
	}

	private void refreshClasses(List<Class<?>> classes) {
		if (classes == null || classes.isEmpty()) {
			return;
		}
		List<Object> buses = findActiveEventBuses();
		if (buses.isEmpty()) {
			return;
		}
		refreshClassesOnBuses(classes, buses);
	}

	/** 对指定活动总线集合刷新重定义类的真实已注册订阅（包内可见供多总线隔离测试使用）。 */
	void refreshClassesOnBuses(List<Class<?>> classes, Collection<Object> buses) {
		if (classes == null || classes.isEmpty() || buses == null || buses.isEmpty()) {
			return;
		}

		for (Class<?> targetClass : classes) {
			if (targetClass == null) continue;
			for (Object bus : buses) {
				if (bus == null) continue;
				refreshTargetOnBus(bus, targetClass);
			}
		}
	}

	private void refreshTargetOnBus(Object bus, Class<?> targetClass) {
		Map<?, ?> listeners = getListenersMap(bus);
		if (listeners == null) {
			// 无法核验真实订阅归属时保守跳过，避免误注销或跨总线误注册
			return;
		}

		boolean hasStaticSubscriber = false;
		List<Method> registeredMethods = new ArrayList<>();
		List<Object> registeredInstances = new ArrayList<>();

		for (Map.Entry<?, ?> entry : new ArrayList<>(listeners.entrySet())) {
			Object key = entry.getKey();
			if (key == null) continue;
			if (key == targetClass) {
				hasStaticSubscriber = true;
			} else if (key instanceof Method) {
				Method m = (Method) key;
				if (m.getDeclaringClass() == targetClass) {
					registeredMethods.add(m);
				}
			} else if (!(key instanceof Class<?>) && targetClass.isInstance(key)) {
				if (isRegisteredInstanceEntry(entry.getValue())) {
					registeredInstances.add(key);
				}
			}
		}

		Method unregisterMethod = findMethod(bus.getClass(), "unregister", Object.class);
		Method registerMethod = findMethod(bus.getClass(), "register", Object.class);
		if (unregisterMethod == null || registerMethod == null) {
			return;
		}

		// 1. 静态 Class 订阅刷新 / 最后监听器移除时仅注销
		if (hasStaticSubscriber) {
			refreshStaticClass(bus, targetClass, unregisterMethod, registerMethod);
		} else if (wasRemovedStatic(bus, targetClass) && hasSubscribeEventMethod(targetClass, true)) {
			reRegisterPreviouslyRemovedStatic(bus, targetClass, registerMethod);
		}

		// 2. 单 Method 订阅（NeoForge Bus register(Method)）
		for (Method oldMethod : registeredMethods) {
			refreshRegisteredMethod(bus, targetClass, oldMethod, unregisterMethod, registerMethod);
		}

		// 3. 实例订阅刷新 / 最后实例监听器移除时仅注销
		if (!registeredInstances.isEmpty()) {
			for (Object instance : registeredInstances) {
				boolean hasInstanceMethods = hasSubscribeEventMethod(instance.getClass(), false);
				refreshInstance(bus, instance.getClass(), instance, hasInstanceMethods, unregisterMethod, registerMethod);
			}
		}

		// 4. 此前因零实例监听方法被主动注销的存活实例：若重新加回实例 @SubscribeEvent 则恢复注册
		List<Object> priorInstances = snapshotRemovedInstances(bus, targetClass);
		if (!priorInstances.isEmpty()) {
			for (Object instance : priorInstances) {
				if (!hasSubscribeEventMethod(instance.getClass(), false)) {
					continue;
				}
				if (listeners.containsKey(instance)) {
					clearRemovedInstance(bus, instance);
					continue;
				}
				reRegisterPreviouslyRemovedInstance(bus, instance.getClass(), instance, registerMethod);
			}
		}
	}

	private void refreshStaticClass(
		Object bus, Class<?> targetClass, Method unregisterMethod, Method registerMethod
	) {
		try {
			unregisterMethod.invoke(bus, targetClass);
			if (hasSubscribeEventMethod(targetClass, true)) {
				registerMethod.invoke(bus, targetClass);
				clearRemovedStatic(bus, targetClass);
				RemoldAgent.info("[Forge/NeoForge] EventBus static listeners refreshed for class: "
					+ targetClass.getName());
			} else {
				recordRemovedStatic(bus, targetClass);
				RemoldAgent.info("[Forge/NeoForge] Unregistered EventBus static listener class with no remaining"
					+ " @SubscribeEvent methods: " + targetClass.getName());
			}
		} catch (Throwable t) {
			RemoldAgent.warn("[Forge/NeoForge] Failed to refresh static EventBus listeners for "
				+ targetClass.getName() + ": " + describeFailure(t));
		}
	}

	private void reRegisterPreviouslyRemovedStatic(Object bus, Class<?> targetClass, Method registerMethod) {
		try {
			registerMethod.invoke(bus, targetClass);
			clearRemovedStatic(bus, targetClass);
			RemoldAgent.info("[Forge/NeoForge] Re-registered previously removed EventBus static listener class: "
				+ targetClass.getName());
		} catch (Throwable t) {
			RemoldAgent.warn("[Forge/NeoForge] Failed to re-register EventBus static listener class "
				+ targetClass.getName() + ": " + describeFailure(t));
		}
	}

	private void refreshRegisteredMethod(
		Object bus, Class<?> targetClass, Method oldMethod, Method unregisterMethod, Method registerMethod
	) {
		try {
			unregisterMethod.invoke(bus, oldMethod);
			Method fresh = findDeclaredMethod(targetClass, oldMethod.getName(), oldMethod.getParameterTypes());
			if (fresh != null && Modifier.isStatic(fresh.getModifiers()) && hasSubscribeEventAnnotation(fresh)) {
				registerMethod.invoke(bus, fresh);
				RemoldAgent.info("[Forge/NeoForge] EventBus method listener refreshed: "
					+ targetClass.getName() + "#" + fresh.getName());
			} else {
				RemoldAgent.info("[Forge/NeoForge] Unregistered removed EventBus method listener: "
					+ targetClass.getName() + "#" + oldMethod.getName());
			}
		} catch (Throwable t) {
			RemoldAgent.warn("[Forge/NeoForge] Failed to refresh EventBus method listener "
				+ targetClass.getName() + "#" + oldMethod.getName() + ": " + describeFailure(t));
		}
	}

	private void refreshInstance(
		Object bus, Class<?> targetClass, Object instance, boolean hasInstanceMethods,
		Method unregisterMethod, Method registerMethod
	) {
		try {
			unregisterMethod.invoke(bus, instance);
			if (hasInstanceMethods) {
				registerMethod.invoke(bus, instance);
				clearRemovedInstance(bus, instance);
				RemoldAgent.info("[Forge/NeoForge] EventBus instance listeners refreshed for class: "
					+ targetClass.getName());
			} else {
				recordRemovedInstance(bus, instance);
				RemoldAgent.info("[Forge/NeoForge] Unregistered EventBus instance listener with no remaining"
					+ " non-static @SubscribeEvent methods: " + targetClass.getName());
			}
		} catch (Throwable t) {
			RemoldAgent.warn("[Forge/NeoForge] Failed to refresh EventBus instance listeners for "
				+ targetClass.getName() + ": " + describeFailure(t));
		}
	}

	private void reRegisterPreviouslyRemovedInstance(
		Object bus, Class<?> targetClass, Object instance, Method registerMethod
	) {
		try {
			registerMethod.invoke(bus, instance);
			clearRemovedInstance(bus, instance);
			RemoldAgent.info("[Forge/NeoForge] Re-registered previously removed EventBus instance listener for class: "
				+ targetClass.getName());
		} catch (Throwable t) {
			RemoldAgent.warn("[Forge/NeoForge] Failed to re-register EventBus instance listener for "
				+ targetClass.getName() + ": " + describeFailure(t));
		}
	}

	/**
	 * 探测类是否声明了至少一个静态或实例 {@code @SubscribeEvent} 监听方法。
	 *
	 * <p>特意不把类级 {@code @EventBusSubscriber} 视作可注册依据：当最后一个 {@code @SubscribeEvent}
	 * 方法被删除但类注解仍在时，上游 {@code EventBus.register(Class)} 仍会抛异常。</p>
	 */
	static boolean hasSubscribeEventMethod(Class<?> clazz, boolean wantStatic) {
		if (clazz == null) return false;
		if (wantStatic) {
			try {
				for (Method m : clazz.getDeclaredMethods()) {
					if (Modifier.isStatic(m.getModifiers()) && hasSubscribeEventAnnotation(m)) {
						return true;
					}
				}
			} catch (Throwable ignored) {
			}
			return false;
		}
		for (Class<?> cur = clazz; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
			try {
				for (Method m : cur.getDeclaredMethods()) {
					if (!Modifier.isStatic(m.getModifiers()) && hasSubscribeEventAnnotation(m)) {
						return true;
					}
				}
			} catch (Throwable ignored) {
			}
		}
		return false;
	}

	private static boolean hasSubscribeEventAnnotation(Method method) {
		for (Annotation ann : method.getAnnotations()) {
			if (ann.annotationType().getName().endsWith(".SubscribeEvent")) {
				return true;
			}
		}
		return false;
	}

	private static Method findDeclaredMethod(Class<?> clazz, String name, Class<?>[] paramTypes) {
		try {
			return clazz.getDeclaredMethod(name, paramTypes);
		} catch (NoSuchMethodException | SecurityException ignored) {
			return null;
		}
	}

	/**
	 * 仅当注册表条目全部由 {@code bus.register(instance)} 产生的已知 {@code @SubscribeEvent}
	 * 监听器包装类构成时返回 {@code true}（NeoForge Bus: {@code SubscribeEventListener}；
	 * Forge EventBus: {@code ASMEventHandler}）。
	 *
	 * <p>采用 fail-closed 白名单而非黑名单：凡不是明确属于 {@code @SubscribeEvent} 实例注册的条目
	 * （包括 Forge 6.2.8 {@code addListener} 产生的 lambda / {@code NamedEventListener}、NeoForge
	 * {@code ConsumerEventHandler}、混合条目及任何自定义 {@code IEventListener}）一律跳过，绝不误注销。</p>
	 */
	private static boolean isRegisteredInstanceEntry(Object listenerListValue) {
		if (!(listenerListValue instanceof Collection<?>)) return false;
		Collection<?> list = (Collection<?>) listenerListValue;
		if (list.isEmpty()) return false;
		boolean hasKnownWrapper = false;
		for (Object item : list) {
			if (item == null || !isKnownSubscribeEventWrapper(item.getClass())) {
				return false;
			}
			hasKnownWrapper = true;
		}
		return hasKnownWrapper;
	}

	private static boolean isKnownSubscribeEventWrapper(Class<?> wrapperClass) {
		for (Class<?> cur = wrapperClass; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
			String name = cur.getName();
			if (name.endsWith(".ASMEventHandler")
				|| name.endsWith("$ASMEventHandler")
				|| name.endsWith(".SubscribeEventListener")
				|| name.endsWith("$SubscribeEventListener")) {
				return true;
			}
		}
		return false;
	}

	private static Map<?, ?> getListenersMap(Object bus) {
		for (Class<?> cur = bus.getClass(); cur != null && cur != Object.class; cur = cur.getSuperclass()) {
			try {
				Field f = cur.getDeclaredField("listeners");
				f.setAccessible(true);
				Object val = f.get(bus);
				if (val instanceof Map<?, ?>) {
					return (Map<?, ?>) val;
				}
			} catch (NoSuchFieldException ignored) {
			} catch (Throwable t) {
				return null;
			}
		}
		return null;
	}

	private void recordRemovedStatic(Object bus, Class<?> targetClass) {
		synchronized (removedStaticByBus) {
			Map<Class<?>, Boolean> set = removedStaticByBus.get(bus);
			if (set == null) {
				set = new WeakHashMap<>();
				removedStaticByBus.put(bus, set);
			}
			set.put(targetClass, Boolean.TRUE);
		}
	}

	private boolean wasRemovedStatic(Object bus, Class<?> targetClass) {
		synchronized (removedStaticByBus) {
			Map<Class<?>, Boolean> set = removedStaticByBus.get(bus);
			return set != null && set.containsKey(targetClass);
		}
	}

	private void clearRemovedStatic(Object bus, Class<?> targetClass) {
		synchronized (removedStaticByBus) {
			Map<Class<?>, Boolean> set = removedStaticByBus.get(bus);
			if (set != null) {
				set.remove(targetClass);
			}
		}
	}

	private void recordRemovedInstance(Object bus, Object instance) {
		synchronized (removedInstancesByBus) {
			Map<Object, Boolean> set = removedInstancesByBus.get(bus);
			if (set == null) {
				set = new WeakHashMap<>();
				removedInstancesByBus.put(bus, set);
			}
			set.put(instance, Boolean.TRUE);
		}
	}

	private List<Object> snapshotRemovedInstances(Object bus, Class<?> targetClass) {
		List<Object> result = new ArrayList<>();
		synchronized (removedInstancesByBus) {
			Map<Object, Boolean> set = removedInstancesByBus.get(bus);
			if (set == null || set.isEmpty()) return result;
			for (Object obj : set.keySet()) {
				if (obj != null && targetClass.isInstance(obj)) {
					result.add(obj);
				}
			}
		}
		return result;
	}

	private void clearRemovedInstance(Object bus, Object instance) {
		synchronized (removedInstancesByBus) {
			Map<Object, Boolean> set = removedInstancesByBus.get(bus);
			if (set != null) {
				set.remove(instance);
			}
		}
	}

	/** 获取可用的事件总线对象列表（兼容 Forge 与 NeoForge，含全局总线与 ModContainer 总线）。 */
	private List<Object> findActiveEventBuses() {
		Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		List<Object> buses = new ArrayList<>();

		// 1. NeoForge.EVENT_BUS
		addStaticBusField("net.neoforged.neoforge.common.NeoForge", "EVENT_BUS", seen, buses);

		// 2. MinecraftForge.EVENT_BUS (Forge)
		addStaticBusField("net.minecraftforge.common.MinecraftForge", "EVENT_BUS", seen, buses);

		// 3. Mod-specific buses via ModList (best-effort; skipped when ModList is absent)
		addModListBuses("net.neoforged.fml.ModList", seen, buses);
		addModListBuses("net.minecraftforge.fml.ModList", seen, buses);

		return buses;
	}

	private void addStaticBusField(String className, String fieldName, Set<Object> seen, List<Object> buses) {
		try {
			Class<?> cls = ForgeRuntimeDetector.findClass(className, inst);
			if (cls == null) return;
			Field busField = cls.getField(fieldName);
			Object bus = busField.get(null);
			if (bus != null && seen.add(bus)) {
				buses.add(bus);
			}
		} catch (Throwable ignored) {
		}
	}

	private void addModListBuses(String modListClassName, Set<Object> seen, List<Object> buses) {
		try {
			Class<?> modListClass = ForgeRuntimeDetector.findClass(modListClassName, inst);
			if (modListClass == null) return;
			Method getMethod = modListClass.getMethod("get");
			Object modList = getMethod.invoke(null);
			if (modList == null) return;
			Method forEach = modListClass.getMethod("forEachModContainer", BiConsumer.class);
			BiConsumer<Object, Object> collector = (id, container) -> {
				if (container == null) return;
				try {
					Method getBus = findMethod(container.getClass(), "getEventBus");
					if (getBus == null) return;
					Object bus = getBus.invoke(container);
					if (bus != null && seen.add(bus)) {
						buses.add(bus);
					}
				} catch (Throwable ignored) {
				}
			};
			forEach.invoke(modList, collector);
		} catch (Throwable ignored) {
		}
	}

	private static String describeFailure(Throwable t) {
		Throwable root = t.getCause() != null ? t.getCause() : t;
		return root.getClass().getSimpleName() + ": " + root.getMessage();
	}

	private static Method findMethod(Class<?> type, String name, Class<?>... paramTypes) {
		for (Class<?> cur = type; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
			try {
				Method m = cur.getDeclaredMethod(name, paramTypes);
				m.setAccessible(true);
				return m;
			} catch (NoSuchMethodException ignored) {
			}
		}
		for (Class<?> iface : type.getInterfaces()) {
			try {
				Method m = iface.getMethod(name, paramTypes);
				m.setAccessible(true);
				return m;
			} catch (NoSuchMethodException ignored) {
			}
		}
		return null;
	}
}
