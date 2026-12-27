package remold;

import java.lang.ref.Reference;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.*;

/**
 * 存活实例追踪器（字节码插桩回退方案）。
 *
 * <p>本类使用基于 {@link WeakHashMap} 的线程安全弱引用集合维护被追踪的对象实例。
 * 配合 {@link remold.annotation.Tracker} 注解由 {@link AnnotationTransformer} 在构造函数末尾插桩，
 * 自动调用 {@link #register(Object)} 进行注册。</p>
 *
 * <p><b>分工与优先级</b>：
 * <ul>
 *   <li><b>高优先主路径</b>：当 Native 动态库已加载时（{@code LibTool.initialized() == true}），
 *       系统优先使用 JVMTI Native 堆遍历（{@link remold.util.LibTool#getInstances(Class)}，
 *       参见 {@code docs/initfix/05-jvmti-heap.md}），具备无需字节码插桩、天然多态覆盖子类、零预埋开销的优势。</li>
 *   <li><b>回退/注解路径</b>：当 Native 底座未加载或运行在不支持 JVMTI 的环境时，
 *       或者针对标有 {@code @Tracker} 的特定类，降级使用本类检索存活实例。</li>
 * </ul>
 *
 * @see remold.util.LibTool#getInstances(Class)
 * @see remold.annotation.Tracker
 * @see remold.annotation.OnReload
 */
public class InstanceTracker {
	// 按对象身份（== / identityHashCode）维护弱引用集合：
	// WeakHashMap 依赖 equals/hashCode，会导致值相等的不同实例被去重漏追、字段变更后哈希桶失效，
	// 甚至在父类 <init> 末尾插桩调用时因子类字段未初始化而触发 equals/hashCode NPE。
	private static final Set<WeakIdentityRef> watchedInstances = new HashSet<>();
	private static final ReferenceQueue<Object> refQueue = new ReferenceQueue<>();

	private static final class WeakIdentityRef extends WeakReference<Object> {
		final int identityHash;

		WeakIdentityRef(Object referent, ReferenceQueue<Object> queue) {
			super(referent, queue);
			this.identityHash = System.identityHashCode(referent);
		}

		@Override
		public int hashCode() {
			return identityHash;
		}

		@Override
		public boolean equals(Object other) {
			if (this == other) return true;
			if (!(other instanceof WeakIdentityRef)) return false;
			Object mine = get();
			return mine != null && mine == ((WeakIdentityRef) other).get();
		}
	}

	private static void drainQueueLocked() {
		Reference<?> ref;
		while ((ref = refQueue.poll()) != null) {
			watchedInstances.remove(ref);
		}
	}

	// 被注入的代码会调用这个
	public static void register(Object obj) {
		/* // 已经有更好的方法
		if (LibTool.initialized()) return; */
		if (obj == null) return;
		synchronized (watchedInstances) {
			drainQueueLocked();
			watchedInstances.add(new WeakIdentityRef(obj, refQueue));
		}
	}

	// 获取某个类的所有存活实例
	public static <T> List<T> getInstances(Class<T> clazz) {
		List<T> list = new ArrayList<>();
		if (clazz == null) return list;
		synchronized (watchedInstances) {
			drainQueueLocked();
			Iterator<WeakIdentityRef> it = watchedInstances.iterator();
			while (it.hasNext()) {
				Object obj = it.next().get();
				if (obj == null) {
					it.remove();
				} else if (clazz.isInstance(obj)) {
					list.add(clazz.cast(obj));
				}
			}
		}
		return list;
	}
}