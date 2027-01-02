package remold;

import jdk.internal.loader.BuiltinClassLoader;
import remold.offset.LayoutPredictor;
import remold.util.Utils;

import java.io.*;
import java.lang.invoke.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static remold.RemoldAgent.DEBUG;
import static remold.RemoldAgent.error;
import static remold.RemoldAgent.info;
import static remold.RemoldAgent.loadedClassesMap;
import static remold.RemoldAgent.log;

/**
 * 类加载路径动态挂载与 ClassLoader 解析管理器。
 *
 * <p>负责在运行时动态扩展类加载器路径，支持将监控目录与外部 JAR 包无缝挂载到系统应用加载器
 * （如 {@code BuiltinClassLoader} 或 {@link java.net.URLClassLoader}）的 {@code URLClassPath} 中。</p>
 *
 * <h2>主要职责</h2>
 * <ul>
 *   <li><b>动态 UCP 挂载</b>：通过内部句柄直接操作 {@code URLClassPath} 的内部路径集合与未打开 URL 队列，
 *       使新加入的目录/JAR 能够被宿主加载器直接检索。</li>
 *   <li><b>ClassLoader 智能推断与映射</b>：维护包名与监控根目录到 ClassLoader 的弱引用索引，
 *       为新读取的 {@code .class} 文件定位其归属的加载器。</li>
 *   <li><b>独立隔离加载器</b>：支持为未匹配到宿主加载器的路径创建轻量隔离 {@link java.net.URLClassLoader}。</li>
 * </ul>
 *
 * @see RemoldAgent
 * @see PackageUnsealer
 */
public class MountManager {
	//region Caches
	/** 一个目录 对应一个 ClassLoader */
	static final Map<Path, WeakReference<ClassLoader>>   rootToLoader   = new ConcurrentHashMap<>();
	/**
	 * 维护一个 ClassLoader 索引，用于快速查找某个包应该属于哪个 Loader
	 * <code>PackageName (e.g., "com.example.service") --> WeakReference<ClassLoader></code>
	 */
	static final         Map<String, WeakReference<ClassLoader>> packageLoaders = new ConcurrentHashMap<>();
	//endregion

	//region Method Handles for Class Loading
	public static MethodHandle
	 ucpGetter,
	 ucpGetterForApp,
	 pathGetter,
	 loadersGetter,
	 unopenedUrlsGetter,
	 getLoaderHandle;

	static {
		try {
			Class<?> URLClassPath;
			try {
				// java 9+
				URLClassPath = Class.forName("jdk.internal.loader.URLClassPath");
			} catch (ClassNotFoundException ignored) {
				// java 8
				URLClassPath = Class.forName("sun.misc.URLClassPath");
			}

			ucpGetter = Reflect.IMPL_LOOKUP.findGetter(URLClassLoader.class, "ucp", URLClassPath);
			ucpGetterForApp = Reflect.IMPL_LOOKUP.findGetter(BuiltinClassLoader.class, "ucp", URLClassPath);
			pathGetter = Reflect.IMPL_LOOKUP.findGetter(URLClassPath, "path", ArrayList.class);
			loadersGetter = Reflect.IMPL_LOOKUP.findGetter(URLClassPath, "loaders", ArrayList.class);
			unopenedUrlsGetter = Reflect.IMPL_LOOKUP.findGetter(URLClassPath, "unopenedUrls", ArrayDeque.class);
			Class<?> Loader = Class.forName(URLClassPath.getName() + "$Loader");
			MethodHandle gh = null;
			try {
				gh = Reflect.IMPL_LOOKUP.findVirtual(URLClassPath, "getLoader", MethodType.methodType(Loader, URL.class));
			} catch (Throwable ignored) { }
			if (gh == null) {
				try {
					Method m = URLClassPath.getDeclaredMethod("getLoader", URL.class);
					gh = Reflect.IMPL_LOOKUP.unreflect(m);
				} catch (Throwable ignored) { }
			}
			getLoaderHandle = gh;
		} catch (Throwable e) {
			error("[Mount] Failed to initialize method handles.", e);
		}
	}
	//endregion

	/**
	 * 核心方法：定向挂载工作目录
	 * @param targetLoader  目标类加载器（通常是某个 ModClassLoader）
	 * @param classFilePath 发生变化的 .class 文件绝对路径
	 */
	@SuppressWarnings({"rawtypes", "unchecked"})
	public static void mountForClass(ClassLoader targetLoader, Path classFilePath) {
		if (getLoaderHandle == null) return;
		if (targetLoader == null || classFilePath == null) return;

		// 溯源：找到该 class 文件所属的根目录。
		// 正常情况是 watchDir；jar 解压路径（tmpDir）不在 watchDir 内，
		// findMatchingRoot 会返回 null，此时 fallback 到 classFilePath 向上找到
		// remold-hotswap 临时根目录（即 extractJarToTemp 创建的 tmpDir）作为挂载点。
		Path rootDir = findMatchingRoot(classFilePath);
		if (rootDir == null) {
			rootDir = findTmpMountRoot(classFilePath);
		}
		if (rootDir == null) return;

		// 解除当前类所属包的密封限制，防止挂载后加载报错 sealing violation
		try {
			Path rel    = rootDir.toAbsolutePath().normalize().relativize(classFilePath.toAbsolutePath().normalize());
			Path parent = rel.getParent();
			if (parent != null) {
				String pkgName = parent.toString().replace('/', '.').replace('\\', '.');
				PackageUnsealer.unsealPackage(targetLoader, pkgName);
			}
		} catch (Throwable ignored) {
		}

		try {
			// 获取该加载器的 UCP
			Object ucp;
			if (targetLoader instanceof URLClassLoader) {
				ucp = ucpGetter.invoke(targetLoader);
			} else if (targetLoader instanceof BuiltinClassLoader) {
				ucp = ucpGetterForApp.invoke(targetLoader);
			} else {
				return;
			}
			if (ucp == null) return;

			URL rootUrl = rootDir.toUri().toURL();

			ArrayList<URL> path;
			// 执行原子挂载
			synchronized (ucp) {
				path = (ArrayList<URL>) pathGetter.invoke(ucp);
				// 检查是否已存在，避免重复挂载
				if (path.contains(rootUrl)) return;
			}
			Object fileLoader = getLoaderHandle.invoke(ucp, rootUrl);
			synchronized (ucp) {
				// 二次检查：防止释放 ucp 锁期间另一线程已完成同路径挂载
				if (path.contains(rootUrl)) return;
				var unopenedUrls = (ArrayDeque<URL>) unopenedUrlsGetter.invoke(ucp);
				var loaders      = (ArrayList) loadersGetter.invoke(ucp);

				// 关键：确保挂载目录的优先级高于原始 Jar 包
				path.add(0, rootUrl);

				// 必须锁住 unopenedUrls，参考 URLClassPath 源码安全性要求
				synchronized (unopenedUrls) {
					unopenedUrls.addFirst(rootUrl);
				}

				synchronized (loaders) {
					loaders.add(0, fileLoader);
				}

				PackageUnsealer.unsealAllPackages(targetLoader);

				info("[MOUNT] Successfully injected priority path: " + rootUrl
				     + " into " + targetLoader);
			}
		} catch (Throwable t) {
			error("[Mount] Failed to mount path: " + classFilePath, t);
		}
	}

	/**
	 * 当 classFilePath 来自 jar 解压的临时目录（不在任何 watchDir 下）时，
	 * 向上遍历路径，找到 remold-hotswap 下的直属子目录（即 extractJarToTemp 创建的 tmpDir）作为挂载根。
	 * 例如：/tmp/remold-hotswap/foo-abc123/com/example/Foo.class → /tmp/remold-hotswap/foo-abc123
	 */
	private static Path findTmpMountRoot(Path classFilePath) {
		Path abs = classFilePath.toAbsolutePath().normalize();
		Path p   = abs.getParent();
		while (p != null) {
			Path parent = p.getParent();
			if (parent != null && parent.getFileName() != null
			    && parent.getFileName().toString().equals("remold-hotswap")) {
				return p; // p 就是 remold-hotswap/<stem>-<hash>
			}
			p = parent;
		}
		return null;
	}

	//region ClassLoader Resolution
	/** 在已注册的监控目录中查找最具体的匹配根路径。 */
	static Path findMatchingRoot(Path classFile) {
		Path absoluteClass = classFile.toAbsolutePath().normalize();
		Path best = null;
		Path bestNormalized = null;
		for (Path root : RemoldAgent.activeWatchDirs) {
			Path normalized = root.toAbsolutePath().normalize();
			if (absoluteClass.startsWith(normalized)
			    && (bestNormalized == null || normalized.getNameCount() > bestNormalized.getNameCount())) {
				best = root;
				bestNormalized = normalized;
			}
		}
		return best;
	}

	/** 启发式算法：为新类寻找"宿主" ClassLoader */
	static ClassLoader findTargetClassLoader(String className) {
		// 优先尝试递归查找外部类 (Outer Class)
		// 输入: a.b.Outer$Inner$Deep
		// 尝试1: 找 a.b.Outer$Inner
		// 尝试2: 找 a.b.Outer
		String candidate = className;

		while (candidate.contains("$")) {
			// 剥离最后一层
			candidate = candidate.substring(0, candidate.lastIndexOf('$'));
			Class<?> found = loadedClassesMap.get(candidate);
			if (found != null) {
				if (DEBUG) log("[FOUND-PARENT] Found parent class " + candidate + " for " + className);
				return found.getClassLoader();
			}
		}

		// 如果外部类都没加载 (极端情况)，尝试同包查找
		// 比如 modtools.android.SomeOtherUtil 可能是加载过的
		if (className.contains(".")) {
			String packageName = className.substring(0, className.lastIndexOf('.'));

			// 优先查已缓存的精确包名映射（O(1) 极速查询）
			WeakReference<ClassLoader> ref = packageLoaders.get(packageName);
			if (ref != null && ref.get() != null) {
				return ref.get();
			}

			// 向上追溯父包（处理新增子包的情形，如 a.b.c.NewClass，父包 a.b 已存在加载器）
			String parentPkg = packageName;
			while (parentPkg.contains(".")) {
				parentPkg = parentPkg.substring(0, parentPkg.lastIndexOf('.'));
				ref = packageLoaders.get(parentPkg);
				if (ref != null && ref.get() != null) {
					return ref.get();
				}
			}

			// 遍历全量已加载类，查找同包或子包的前缀匹配；按 ClassCopySelector 仲裁，
			// 跳过 bootstrap (null) 与抛弃式加载器，避免裸 AppClassLoader 副本抢占宿主加载器。
			String prefix = packageName + ".";
			ClassLoader best = null;
			for (Class<?> c : loadedClassesMap.values()) {
				if (c.getName().startsWith(prefix)) {
					ClassLoader cl = c.getClassLoader();
					if (isBetterLoader(cl, best)) {
						best = cl;
					}
				}
			}
			if (best != null) {
				return best;
			}
		}

		return null;
	}
	static ClassLoader findTargetClassLoader(String className, Path classFilePath) {
		// 1. 尝试从已有的包名映射查找
		ClassLoader loader = findTargetClassLoader(className); // 原有的逻辑
		if (loader != null) {
			// 发现踪迹，立即绑定根路径
			if (classFilePath != null) bindRoot(classFilePath, loader);
			return loader;
		}

		// classFilePath 为 null（来自直接传入的 activeWatchJar 且无虚拟路径），无法做路径推断
		if (classFilePath == null) return null;

		// 2. 如果包名没见过，检查该文件所属的根目录是否已经绑定过
		Path root = findMatchingRoot(classFilePath);
		if (root == null) {
			// classFilePath 可能是 jar 解压的 tmpDir 路径，尝试用 tmpDir 本身做勘探
			root = findTmpMountRoot(classFilePath);
		}
		if (root != null) {
			WeakReference<ClassLoader> ref = rootToLoader.get(root);
			if (ref != null && ref.get() != null) {
				return ref.get();
			}

			// 3. 如果根目录也没绑定过，执行"深度物理勘探"
			loader = surveyWatchDir(root);
			if (loader != null) {
				bindRootPath(root, loader);
				return loader;
			}
		}

		return null;
	}

	/**
	 * 深度物理勘探：扫描该目录下是否有其他类已经被加载
	 * 只要找到已加载的"邻居"，就能按 ClassCopySelector 仲裁出最高优先级的宿主加载器
	 */
	private static ClassLoader surveyWatchDir(Path root) {
		try (Stream<Path> stream = Files.walk(root)) {
			// 限制扫描深度和数量，避免 IO 爆炸；跳过 bootstrap (null) 与抛弃式加载器，
			// 避免 Stream.findFirst() 遇到 bootstrap 邻居时抛出 NullPointerException，
			// 并防止裸 AppClassLoader 邻居抢占宿主加载器。
			final ClassLoader[] best = { null };
			stream
			 .filter(p -> p.toString().endsWith(".class"))
			 .limit(50)
			 .forEach(p -> {
				 String cName = Utils.getClassName(p);
				 // 看看这个邻居类是否在内存中
				 Class<?> loaded = cName != null ? loadedClassesMap.get(cName) : null;
				 if (loaded != null) {
					 ClassLoader cl = loaded.getClassLoader();
					 if (isBetterLoader(cl, best[0])) {
						 best[0] = cl;
					 }
				 }
			 });

			return best[0];
		} catch (IOException e) {
			return null;
		}
	}

	static void bindRoot(Path classFilePath, ClassLoader loader) {
		if (classFilePath == null || loader == null || LayoutPredictor.isEphemeralLoader(loader)) return;
		Path root = findMatchingRoot(classFilePath);
		if (root == null) {
			root = findTmpMountRoot(classFilePath);
		}
		if (root != null) {
			bindRootPath(root, loader);
		}
	}

	private static void bindRootPath(Path root, ClassLoader loader) {
		if (root == null || loader == null || LayoutPredictor.isEphemeralLoader(loader)) return;
		rootToLoader.compute(root, (k, existing) -> {
			ClassLoader prev = existing != null ? existing.get() : null;
			return (prev == null || isBetterLoader(loader, prev)) ? new WeakReference<>(loader) : existing;
		});
	}

	/**
	 * 复用 {@link ClassCopySelector} 口径比较两个非空 ClassLoader：
	 * 抛弃式预测加载器永不入选；rank 高者优先；同 rank 时子加载器优先。
	 */
	static boolean isBetterLoader(ClassLoader candidate, ClassLoader existing) {
		if (candidate == null || LayoutPredictor.isEphemeralLoader(candidate)) return false;
		if (existing == null || LayoutPredictor.isEphemeralLoader(existing)) return true;
		if (candidate == existing) return false;
		int candidateRank = ClassCopySelector.loaderRank(candidate);
		int existingRank = ClassCopySelector.loaderRank(existing);
		return candidateRank > existingRank
			|| (candidateRank == existingRank && isChildClassLoader(candidate, existing));
	}

	/** 判断 child 是否真的是 parent 的子加载器 */
	static boolean isChildClassLoader(ClassLoader child, ClassLoader parent) {
		if (child == null) return false;
		if (parent == null) return true; // Bootstrap 是所有人的祖先
		if (child == parent) return false;

		ClassLoader current = child;
		while (current != null) {
			if (current == parent) return true;
			current = current.getParent();
		}
		return false;
	}
	/**
	 * 扫描内存中已加载的类，建立 "包名 -> ClassLoader" 的映射。
	 * 这对于解决 NoClassDefFoundError 至关重要。
	 */
	static void refreshPackageLoaders(Class<?>[] classes) {
		IdentityHashMap<ClassLoader, Boolean> ephemeralCache = null;
		IdentityHashMap<ClassLoader, Integer> rankCache = null;
		for (Class<?> clazz : classes) {
			if (clazz.isArray() || clazz.isPrimitive()) continue;
			ClassLoader cl = clazz.getClassLoader();
			if (cl == null) continue;
			String pkg = clazz.getPackageName();
			WeakReference<ClassLoader> existingRef = packageLoaders.get(pkg);
			ClassLoader existing = existingRef == null ? null : existingRef.get();
			// 同实例直接跳过，避免稳态下对已登记类反复计算 loaderRank 和遍历 parent 链
			if (existing == cl) continue;

			if (ephemeralCache == null) ephemeralCache = new IdentityHashMap<>();
			Boolean ephemeral = ephemeralCache.get(cl);
			if (ephemeral == null) {
				// 抛弃式预测加载器定义的副本不是"活"的那份，它的包映射会把后续类加载指到死加载器上
				ephemeral = LayoutPredictor.isEphemeralLoader(cl);
				ephemeralCache.put(cl, ephemeral);
			}
			if (ephemeral) continue;

			if (existing == null) {
				packageLoaders.put(pkg, new WeakReference<>(cl));
				continue;
			}
			if (rankCache == null) rankCache = new IdentityHashMap<>();
			int clRank = cachedLoaderRank(rankCache, cl);
			int exRank = cachedLoaderRank(rankCache, existing);
			// 同名多副本仲裁：宿主加载器（Knot/ModLauncher）优先，绝不让 AppClassLoader 裸副本
			// 覆盖包映射，否则后续 NoClassDefFoundError 的兜底加载会继续制造裸副本。
			if (clRank > exRank || (clRank == exRank && isChildClassLoader(cl, existing))) {
				packageLoaders.put(pkg, new WeakReference<>(cl));
			}
		}
	}

	private static int cachedLoaderRank(IdentityHashMap<ClassLoader, Integer> cache, ClassLoader cl) {
		Integer cached = cache.get(cl);
		if (cached != null) return cached;
		int rank = ClassCopySelector.loaderRank(cl);
		cache.put(cl, rank);
		return rank;
	}

	//endregion
}