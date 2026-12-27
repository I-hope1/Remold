package remold;

import java.io.IOException;
import java.lang.instrument.ClassFileTransformer;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.stream.Collectors;

import remold.util.Names;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldNode;
import org.objectweb.asm.tree.MethodNode;

import remold.ClassDiffUtil.ClassDiff;
import remold.RemoldAgent.GateCachedDiff;
import remold.RemoldAgent.RemovedMemberScan;
import remold.ref.RemovedMemberReaders;

import static remold.RemoldAgent.dotted;
import static remold.RemoldAgent.exitInternalRedefine;
import static remold.RemoldAgent.fetchOriginalBytecode;
import static remold.RemoldAgent.getRuntimeBytecode;
import static remold.RemoldAgent.info;
import static remold.RemoldAgent.inst;
import static remold.RemoldAgent.internalName;
import static remold.RemoldAgent.loadedClassesMap;
import static remold.RemoldAgent.warn;

/**
 * "被删成员在批次外还有没有读者"的扫描与判定（判据见
 * {@code docs/initfix/07-p05-probe-results.md} §13.6）。
 *
 * <h2>字节源：已加载的类只能读内存</h2>
 * <p>已加载且不在本批的类，其字节码只从 {@link RemoldAgent#bytecodeCache} 取——那是 JVM 里当前生效的那份。
 * <b>严禁</b>回退去读磁盘构建目录：批次撕裂时（bulk 重定义失败后退回逐类、个别类失败被吞），
 * 磁盘上的 {@code Reader.class} 可能已经是重编后的新版本，而 JVM 里跑的仍是旧字节码；
 * 读磁盘会把真正的读者当成"已不再读"而漏掉。磁盘目录只用来补充<b>尚未加载</b>的工程类。</p>
 *
 * <p>取不到某个已加载工程类的内存字节时，本轮扫描判为<b>不完整</b>，整体退回存活实例判据
 * ——把"没扫全"当成"没有读者"是本条最危险的读法。</p>
 *
 * <h2>范围</h2>
 * <p>只覆盖工程自身的构建输出（由本批类的路径反推根目录）。JDK 与第三方 jar 不在范围内：
 * 那里的读者属于已知边界，不是本模块能解决的（见 {@code docs/status.md} 风险 12）。</p>
 *
 * <p><b>为什么独立成类</b>：本模块只做"读字节、解析常量池、归并判决"，判决结果交给
 * {@link RemovedMemberScan} 表达；它不执行任何布局动作，也不改批次。与"取动作、回滚事务"的接线
 * 分离后，扫描本身的成本与保守边界可以单独推演。</p>
 */
final class RemovedMemberScanner {

	private RemovedMemberScanner() { }

	/** 读者扫描只看工程自身的类；这些前缀是 JDK / 标准库，不可能引用工程字段。 */
	private static final String[] NON_PROJECT_PREFIXES = {
		"java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml.", "kotlin."
	};

	/** 读者扫描的类数上限，防止异常路径下把整个磁盘拖进来。 */
	private static final int MAX_READER_SCAN_CLASSES = 20_000;

	/** 一次枚举最多记多少条失败明细：读数要能定位，但不允许一条坏树把日志刷爆。 */
	private static final int MAX_WALK_FAILURES = 8;

	/**
	 * 扫描"批次外读者"：本批被删的实例字段，在批次落地之后还有谁解析得到它
	 * （判据见 {@code docs/initfix/07-p05-probe-results.md} §13.6）。
	 *
	 * @return 类名 → 该类被删字段的批次外读者；空 map 表示本轮不做判定（没有删除，或扫描不完整）
	 */
	static Map<String, RemovedMemberScan> scan(Map<String, byte[]> newBatchBytes,
	                                           Map<String, Path> classToPath) {
		return scan(newBatchBytes, classToPath, null);
	}

	/**
	 * 未完成扫描时交给布局门的占位结果：{@code scanned=false}，但保留"本轮删过方法/静态字段"这些事实。
	 *
	 * <p>方法删除与静态字段删除没有存活实例判据可以退，调用方不能把"没扫成"读成"没读者"。</p>
	 */
	private static Map<String, RemovedMemberScan> unscannedResults(
	 Map<String, List<RemovedMemberReaders.RemovedMember>> removedByClass) {
		Map<String, RemovedMemberScan> out = new LinkedHashMap<>();
		for (Map.Entry<String, List<RemovedMemberReaders.RemovedMember>> e : removedByClass.entrySet()) {
			List<RemovedMemberReaders.RemovedMember> list = e.getValue();
			out.put(e.getKey(), RemovedMemberScan.unscanned(
				list.stream().anyMatch(m -> !m.isField()),
				list.stream().anyMatch(m -> m.isField() && m.isStatic()),
				list.stream().filter(RemovedMemberReaders.RemovedMember::hasConstantValue)
				    .map(RemovedMemberReaders.RemovedMember::name).collect(Collectors.toUnmodifiableList())));
		}
		return out;
	}

	/**
	 * 带共享 diff 缓存的读者扫描入口：先复用结构级 {@link ClassDiffUtil#diffStructural}
	 * 产出的 {@code oldClass}/{@code newClass}，并将未命中的 diff 写入 {@code diffCache}，
	 * 供后续布局门与 {@code alignDiff} 直接复用，避免同一轮多次解析字节码。
	 */
	static Map<String, RemovedMemberScan> scan(Map<String, byte[]> newBatchBytes,
	                                           Map<String, Path> classToPath,
	                                           Map<String, GateCachedDiff> diffCache) {
		long start = System.nanoTime();

		// ---- 1. 本批被删的**实例**字段（静态字段不参与，理由见 layout decision 的注释）----
		Map<String, List<RemovedMemberReaders.RemovedMember>> removedByClass = new LinkedHashMap<>();
		Map<String, byte[]> oldBatchBytes = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> e : newBatchBytes.entrySet()) {
			String className = e.getKey();
			byte[] newBytes = e.getValue();
			if (newBytes == null) continue;
			byte[] oldBytes = getRuntimeBytecode(className);
			if (oldBytes == null) {
				Class<?> c = loadedClassesMap.get(className);
				if (c != null) {
					try {
						oldBytes = fetchOriginalBytecode(c);
					} catch (Throwable ignored) {
						// 取不到旧基线：这个类无法判定，下面会因为 removedByClass 为空而整体跳过
					}
				}
			}
			if (oldBytes == null) continue;
			oldBatchBytes.put(internalName(className), oldBytes);
			if (Arrays.equals(oldBytes, newBytes)) continue;

			ClassDiff diff = null;
			if (diffCache != null) {
				GateCachedDiff cached = diffCache.get(className);
				if (cached != null && cached.oldBytes() == oldBytes && cached.newBytes() == newBytes) {
					diff = cached.diff();
				}
			}
			if (diff == null) {
				boolean fullDiff = RemoldAgent.DIFF_LOG || RemoldAgent.DEBUG;
				diff = fullDiff
					? ClassDiffUtil.diff(oldBytes, newBytes)
					: ClassDiffUtil.diffStructural(oldBytes, newBytes);
				if (diffCache != null) {
					diffCache.put(className, new GateCachedDiff(oldBytes, newBytes, diff, fullDiff, fullDiff));
				}
			}
			List<RemovedMemberReaders.RemovedMember> removed = removedMembers(diff.oldClass, diff.newClass);
			if (!removed.isEmpty()) removedByClass.put(className, removed);
		}
		if (removedByClass.isEmpty()) return Map.of();

		// 先按"未扫描"铺好结果。任何一轮扫描提前结束时都必须带着 removedMethods 标志返回：
		// 方法删除没有存活实例判据可以退，调用方若把"没扫成"读成"没读者"，删方法就会被静默放行。
		Map<String, RemovedMemberScan> out = unscannedResults(removedByClass);

		// ---- 2. 读者字节码：本批用新字节，批次外已加载的工程类用内存字节，未加载的工程类读磁盘 ----
		Map<String, byte[]> post = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> e : newBatchBytes.entrySet()) {
			post.put(internalName(e.getKey()), e.getValue());
		}

		Set<Path> roots = projectClassRoots(classToPath);
		emitCoverage("roots-derived", newBatchBytes, classToPath, roots, post, null);
		List<Class<?>> missing = new ArrayList<>();
		for (Map.Entry<String, Class<?>> e : loadedClassesMap.entrySet()) {
			String name = e.getKey();
			if (newBatchBytes.containsKey(name)) continue;
			if (RemoldAgent.isNonLoadableClass(name)) continue;
			Class<?> clazz = e.getValue();
			// 数组类没有代码；hidden class（lambda 等）既不进 ClassFileTransformer 也不可重定义，
			// 它们引用的成员由宿主类的常量池覆盖。不滤掉这两类，uncached 会永远大于 0，
			// 判据等于永久失效（JBR 25 下 [Lp.Foo; 与 p.Foo$$Lambda/0x… 都会继承宿主的 CodeSource）。
			if (clazz.isArray() || clazz.isHidden()) continue;
			// Without instrumentation we can neither tell which classes are modifiable nor read their runtime
			// bytes: that is "coverage not provable", reported below as NOT_SCANNED, never as "no readers".
			if (inst == null || !inst.isModifiableClass(clazz)) continue;
			if (!isProjectClass(clazz, roots)) continue;
			byte[] bytes = getRuntimeBytecode(name);
			if (bytes == null) {
				missing.add(clazz);
				continue;
			}
			post.putIfAbsent(internalName(name), bytes);
		}

		// Transformer 注册之前就已加载的漏网之鱼：一次批量 retransform 补齐（不要逐类调）。
		int uncached = 0;
		if (!missing.isEmpty()) {
			warmBytecodeCache(missing);
			for (Class<?> clazz : missing) {
				byte[] bytes = getRuntimeBytecode(clazz.getName());
				if (bytes == null) {
					uncached++;
					continue;
				}
				post.putIfAbsent(internalName(clazz.getName()), bytes);
			}
		}
		if (uncached > 0) {
			warn("[LAYOUT-READERS] " + uncached + " loaded project class(es) have no cached bytecode;"
			     + " reader scan is inconclusive this round, so removals in this batch are refused"
			     + " (method and static-field removal have no liveness fallback)."
			     + " (Reading them from the build output would be wrong: after a torn batch the file"
			     + " may already be the new version while the JVM still runs the old one.)");
			emitCoverage("abort-uncached", newBatchBytes, classToPath, roots, post, out);
			return out;
		}
		ClassFileWalk walk = new ClassFileWalk();
		for (Path root : roots) collectClassFiles(root, post, walk);
		emitCoverage("post-built", newBatchBytes, classToPath, roots, post, null);

		// ---- 2b. 覆盖是否**可证完整** ----
		// 四个理由互相独立，但结论一致：不能把"没看全"当成"没有读者"。
		//   (a) 根集为空：批次外读者一个都枚举不到，宇宙里只剩批次类自己；
		//   (b) 带被删成员的批次类没有磁盘落点：读者的输出根未知，那条根下的读者看不到；
		//   (c) 带被删成员的批次类没能进 post：它连自己的新字节都没参与判定；
		//   (d) 根枚举没走完：那条子树下的读者从未进入宇宙，而"少了一棵子树"与"这棵树本来就没有读者"
		//       在结果集上完全同形，只有"是否走完了 walk"这个布尔能分开它们。
		// 前三条是**集合差**，不看数量——数量相等不代表集合身份（重复 / 遗漏 / 额外 / 同数异集都算不出来）。
		Set<String> postDotted = new LinkedHashSet<>();
		for (String internal : post.keySet()) postDotted.add(Names.external(internal));
		Set<String> missingFromUniverse = new LinkedHashSet<>(removedByClass.keySet());
		missingFromUniverse.removeAll(postDotted);
		Set<String> unmappedWithRemovals = new LinkedHashSet<>(removedByClass.keySet());
		if (classToPath != null) unmappedWithRemovals.removeIf(c -> classToPath.get(c) != null);
		String why = coverageReason(inst == null, roots, unmappedWithRemovals, missingFromUniverse, walk);
		boolean coverageProvable = why == null;
		info("[LAYOUT-READERS] coverage provable=" + coverageProvable + " walkComplete=" + walk.complete()
		     + (walk.complete() ? "" : " walkAborted=" + walk.aborted() + " walkFailures=[" + walk.summary() + "]")
		     + " roots=" + roots.size()
		     + " removedClasses=" + removedByClass.size() + " unmappedWithRemovals=" + unmappedWithRemovals
		     + " missingFromUniverse=" + missingFromUniverse
		     + (coverageProvable ? "" : " reason=" + why));

		// ---- 3. 判定 ----
		Map<String, byte[]> pre = new LinkedHashMap<>(post);
		pre.putAll(oldBatchBytes);
		List<RemovedMemberReaders.RemovedMember> allRemoved = new ArrayList<>();
		for (List<RemovedMemberReaders.RemovedMember> l : removedByClass.values()) allRemoved.addAll(l);

		Map<String, List<RemovedMemberReaders.Ref>> extraReaderRefs = collectBootstrapMethodReaders(oldBatchBytes);
		RemovedMemberReaders.Result result;
		try {
			result = RemovedMemberReaders.find(RemovedMemberReaders.universe(pre),
			                                   RemovedMemberReaders.universe(post), post,
			                                   extraReaderRefs, allRemoved);
		} catch (Throwable t) {
			warn("[LAYOUT-READERS] reader scan failed (" + t + "); falling back to the liveness check.");
			emitCoverage("abort-exception", newBatchBytes, classToPath, roots, post, out);
			return out;
		}
		if (!result.inconclusive().isEmpty()) {
			// 汇总视图保留原样（兼容既有日志），但**不再**把整批一律退回 liveness：
			// 判不了的引用只归属到它触发的那条被删成员，同批无关类的明确"无读者"仍然有效。
			warn("[LAYOUT-READERS] reader scan is inconclusive for " + result.inconclusive().size()
			     + " reference(s), e.g. " + result.inconclusive().get(0)
			     + "; falling back to the liveness check for the affected owner(s) only.");
		}

		applyScanResult(removedByClass, result, out, coverageProvable);

		emitCoverage("completed", newBatchBytes, classToPath, roots, post, out);
		long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
		info("[LAYOUT-READERS] scanned " + post.size() + " class(es) for removed members of "
		     + removedByClass.size() + " class(es) in " + ms + "ms; dangling=" + result.hits().size()
		     + ", abstract-gaps=" + result.abstractMissing().size()
		     + ", dispatch-shifts=" + result.dispatchShifted().size());
		return out;
	}

	/**
	 * Reports what one reader scan actually covered, from the live collections of that call.
	 *
	 * <p>Every number is read from the objects the scan itself uses - the derived root set, the {@code post} map it
	 * just built, and the batch-to-file mapping - so the line reports the state rather than restating the code.
	 * The class-name lists are the point: {@code roots=0} next to a non-empty {@code unmappedClasses} is the shape
	 * that prints {@code dangling=0} without having looked at any reader.</p>
	 *
	 * <p>Neither the returned value nor any branch depends on this: it only reads and logs.</p>
	 */
	private static void emitCoverage(String stage,
	                                 Map<String, byte[]> newBatchBytes,
	                                 Map<String, Path> classToPath,
	                                 Set<Path> roots,
	                                 Map<String, byte[]> post,
	                                 Map<String, RemovedMemberScan> out) {
		// Set differences, not arithmetic on sizes: "how many" can agree while the sets differ, and the whole point
		// of this line is which classes were looked at. mapped = batch ∩ keys-with-a-file, unmapped = batch − mapped,
		// neverScanned = batch − post (classes the reader universe does not contain at all).
		Set<String> mappedSet = new LinkedHashSet<>();
		Set<String> unmappedSet = new LinkedHashSet<>();
		for (String className : newBatchBytes.keySet()) {
			Path p = classToPath == null ? null : classToPath.get(className);
			if (p == null) unmappedSet.add(className);
			else mappedSet.add(className);
		}
		Set<String> postNames = new LinkedHashSet<>();
		for (String internal : post.keySet()) postNames.add(Names.external(internal));
		Set<String> neverScanned = new LinkedHashSet<>(newBatchBytes.keySet());
		neverScanned.removeAll(postNames);
		List<String> rootsText = new ArrayList<>();
		for (Path r : roots) rootsText.add(String.valueOf(r));
		StringBuilder sb = new StringBuilder("[LAYOUT-READERS] coverage stage=").append(stage)
			.append(" roots=").append(roots.size())
			.append(" post=").append(post.size())
			.append(" mapped=").append(mappedSet.size())
			.append(" unmapped=").append(unmappedSet.size())
			.append(" scanned=").append(post.size())
			.append(" batch=").append(newBatchBytes.size())
			.append(" rootsSet=").append(rootsText)
			.append(" mappedClasses=").append(new ArrayList<>(mappedSet))
			.append(" unmappedClasses=").append(new ArrayList<>(unmappedSet))
			.append(" neverScanned=").append(new ArrayList<>(neverScanned));
		if (out != null) sb.append(" targets=").append(new ArrayList<>(out.keySet()));
		info(sb.toString());
	}

	/**
	 * 从本批已加载类的旧字节码中提取 {@code BootstrapMethods} 引导参数里的 {@code Handle} 目标，
	 * 作为运行期隐藏类（如方法引用 {@code this::formatFixed} 产生的 {@code Host$$Lambda}）的隐式读者。
	 *
	 * <p>跳过宿主自身的 {@code lambda$...} 合成方法：那些由 {@link LambdaAligner} 在后续步骤
	 * 负责保留/桥接/幽灵化，不应被当作悬空读者。</p>
	 */
	static Map<String, List<RemovedMemberReaders.Ref>> collectBootstrapMethodReaders(
			Map<String, byte[]> oldBatchBytes) {
		if (oldBatchBytes == null || oldBatchBytes.isEmpty()) return Map.of();
		Map<String, List<RemovedMemberReaders.Ref>> extra = new LinkedHashMap<>();
		for (Map.Entry<String, byte[]> e : oldBatchBytes.entrySet()) {
			String hostInternal = e.getKey();
			if (hostInternal == null || e.getValue() == null) continue;
			if (!loadedClassesMap.containsKey(dotted(hostInternal))) continue;
			List<RemovedMemberReaders.Ref> refs;
			try {
				refs = RemovedMemberReaders.bootstrapMethodHandleRefs(e.getValue());
			} catch (Throwable ignored) {
				continue;
			}
			List<RemovedMemberReaders.Ref> filtered = new ArrayList<>();
			for (RemovedMemberReaders.Ref ref : refs) {
				if (ref.owner().equals(hostInternal) && ref.name().startsWith("lambda$")) continue;
				filtered.add(ref);
			}
			if (!filtered.isEmpty()) {
				extra.put(hostInternal + "$$Lambda", filtered);
			}
		}
		return extra;
	}

	/**
	 * 把一次读者扫描结果落实到每个被删成员所属的类上。
	 *
	 * <p><b>按 owner 隔离 {@code inconclusive}</b>：{@link RemovedMemberReaders.Result} 里的
	 * {@code inconclusive} 是整批扁平视图，原先只要有一条就整批退回 liveness——A 类判不了的引用
	 * 会连带拒绝同批完全无关的 B 类。这里只让<b>归属到自己</b>的那条 {@code inconclusive}
	 * （或全局解析失败）把该类保持为 {@code unscanned}；其余类按明确的命中结果下结论。</p>
	 *
	 * <p>{@code out} 预置为 {@code unscanned}，因此本方法只负责"何时可以下结论"：没有全局失败且
	 * 该 owner 无归属 {@code inconclusive} 时才改成 {@code scanned=true}。</p>
	 */
	static void applyScanResult(Map<String, List<RemovedMemberReaders.RemovedMember>> removedByClass,
	                            RemovedMemberReaders.Result result,
	                            Map<String, RemovedMemberScan> out) {
		// 调用方直接给出结果表时视为"覆盖由调用方保证"（纯函数用法）。
		applyScanResult(removedByClass, result, out, true);
	}

	/**
	 * 把判定写回结果表。{@code coverageProvable == false} 时**只记录命中的读者、不置 {@code scanned}**：
	 * 没看全的一轮里"没有命中读者"说明不了任何事；置 true 会让调用方"扫描未完成就拒绝"的守卫永久失效
	 * （{@code docs/status.md} 风险 42：根集为空时宇宙只剩批次类，{@code isConclusiveFor} 必然成立）。
	 */
	static void applyScanResult(Map<String, List<RemovedMemberReaders.RemovedMember>> removedByClass,
	                            RemovedMemberReaders.Result result,
	                            Map<String, RemovedMemberScan> out,
	                            boolean coverageProvable) {
		Map<String, List<String>> readersByClass = new LinkedHashMap<>();
		Map<String, List<String>> shiftedByClass = new LinkedHashMap<>();
		for (String className : removedByClass.keySet()) {
			readersByClass.put(className, new ArrayList<>());
			shiftedByClass.put(className, new ArrayList<>());
		}
		collectFindings(result.hits(), readersByClass);
		collectFindings(result.abstractMissing(), readersByClass);
		collectFindings(result.incompatibleAccess(), readersByClass);
		// 合法回退只记录、不阻断：删掉子类 Override 方法 / 遮蔽字段后，读者解析到父类实现或
		// 同静态性的父类字段。旧字节码本来就能正确解析（全量重编也一样），运行期零异常。
		collectFindings(result.dispatchShifted(), shiftedByClass);
		collectFindings(result.retargeted(), shiftedByClass);

		for (Map.Entry<String, RemovedMemberScan> e : out.entrySet()) {
			String className = e.getKey();
			// RemovedMember.owner() 是内部名；批次键是点分名，比较前必须同口径。
			if (!result.isConclusiveFor(internalName(className))) continue;
			RemovedMemberScan before = e.getValue();
			e.setValue(new RemovedMemberScan(coverageProvable, readersByClass.get(className),
			                                 shiftedByClass.get(className), before.removedMethods(),
			                                 before.removedStaticFields(), before.constantFields()));
		}
	}

	/** 把命中的 reader 归到"被删成员所属的类"上。 */
	private static void collectFindings(List<RemovedMemberReaders.Hit> hits,
	                                    Map<String, List<String>> byClass) {
		for (RemovedMemberReaders.Hit hit : hits) {
			List<String> readers = byClass.get(dotted(hit.member().owner()));
			if (readers == null) continue;
			String reader = dotted(hit.reader());
			if (!readers.contains(reader)) readers.add(reader);
		}
	}

	/**
	 * 旧版里有、新版里没有的成员（实例字段 + 方法）。
	 *
	 * <p>合成标记字段不计（它们由对齐器负责）；{@code <init>} / {@code <clinit>} 不计——构造器不会被
	 * "删除后仍能工作"，删掉它们类本身就不可用了，那属于另一类问题。{@code $remold$} 前缀是热更管线
	 * 自己注入的，不算业务变更。</p>
	 *
	 * <p>方法与字段的差别在于<b>失败形态</b>：字段悬空抛 {@code NoSuchFieldError}；方法可能悬空
	 * （{@code NoSuchMethodError}），也可能被祖先实现静默接住（分派转移），或让具体类失去接口方法
	 * 的唯一实现（{@code AbstractMethodError}）。三者都由 {@link RemovedMemberReaders} 分类。</p>
	 */
	static List<RemovedMemberReaders.RemovedMember> removedMembers(ClassNode oldClass,
	                                                               ClassNode newClass) {
		if (oldClass == null || newClass == null) return List.of();

		Set<String> fieldSurvivors = new HashSet<>();
		for (FieldNode f : newClass.fields) {
			boolean isStatic = (f.access & Opcodes.ACC_STATIC) != 0;
			fieldSurvivors.add((isStatic ? "static " : "") + f.name + ":" + f.desc);
		}

		List<RemovedMemberReaders.RemovedMember> out = new ArrayList<>();
		for (FieldNode f : oldClass.fields) {
			if ((f.access & Opcodes.ACC_SYNTHETIC) != 0 || f.name.startsWith("$remold$")) continue;
			boolean isStatic = (f.access & Opcodes.ACC_STATIC) != 0;
			if (fieldSurvivors.contains((isStatic ? "static " : "") + f.name + ":" + f.desc)) continue;
			out.add(new RemovedMemberReaders.RemovedMember(oldClass.name, f.name, f.desc, true,
				(f.access & Opcodes.ACC_PRIVATE) != 0,
				isStatic,
				// ASM 把 ConstantValue 属性解析成 FieldNode.value。非 null 就是编译期常量，
				// javac 会把它内联进读者的 ldc/bipush——读者常量池里没有 Fieldref，扫描无从下手。
				f.value != null));
		}

		// 方法"幸存"不能只看 (static, name, desc)：把 concrete/default 改成 abstract 时三者都不变，
		// 但实现已经被删掉了。外部调用者/子类会在运行期抛 AbstractMethodError，必须与"删除"同判。
		Map<String, Integer> methodSurvivorAccess = new HashMap<>();
		for (MethodNode m : newClass.methods) {
			boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
			methodSurvivorAccess.put((isStatic ? "static " : "") + m.name + ":" + m.desc, m.access);
		}
		for (MethodNode m : oldClass.methods) {
			if ("<clinit>".equals(m.name)) continue;
			if (m.name.startsWith("$remold$")) continue;
			boolean isStatic = (m.access & Opcodes.ACC_STATIC) != 0;
			Integer newAccess = methodSurvivorAccess.get((isStatic ? "static " : "") + m.name + ":" + m.desc);
			if (newAccess != null) {
				boolean wasConcrete = (m.access & Opcodes.ACC_ABSTRACT) == 0;
				boolean nowAbstract = (newAccess & Opcodes.ACC_ABSTRACT) != 0;
				// 同签名的 concrete -> abstract 是"删掉实现"，不是"方法幸存"。
				if (!wasConcrete || !nowAbstract) continue;
			}
			out.add(new RemovedMemberReaders.RemovedMember(oldClass.name, m.name, m.desc, false,
			                                               (m.access & Opcodes.ACC_PRIVATE) != 0,
			                                               isStatic));
		}
		return out;
	}

	/**
	 * 由本批类的文件路径反推工程构建输出根目录（{@code .../build/classes/java/main} 之类）。
	 * 做法是把类名里的包段数从路径末尾去掉。
	 */
	private static Set<Path> projectClassRoots(Map<String, Path> classToPath) {
		Set<Path> roots = new LinkedHashSet<>();
		if (classToPath == null) return roots;
		for (Map.Entry<String, Path> e : classToPath.entrySet()) {
			Path p = e.getValue();
			if (p == null) continue;
			int depth = e.getKey().split("\\.").length;
			for (int i = 0; i < depth && p != null; i++) p = p.getParent();
			if (p != null) roots.add(p.toAbsolutePath().normalize());
		}
		return roots;
	}

	/** 该已加载类是否属于工程自身的构建输出（按 code source 位置判断，不触发 IO）。 */
	private static boolean isProjectClass(Class<?> c, Set<Path> roots) {
		if (roots.isEmpty()) return false;
		ClassLoader loader = c.getClassLoader();
		if (loader == null || loader == ClassLoader.getPlatformClassLoader()) return false;
		String name = c.getName();
		for (String prefix : NON_PROJECT_PREFIXES) {
			if (name.startsWith(prefix)) return false;
		}
		try {
			java.security.CodeSource cs = c.getProtectionDomain() == null
			 ? null : c.getProtectionDomain().getCodeSource();
			if (cs == null || cs.getLocation() == null) return false;
			Path location = Path.of(cs.getLocation().toURI()).toAbsolutePath().normalize();
			for (Path root : roots) {
				if (location.startsWith(root)) return true;
			}
		} catch (Throwable ignored) {
			// 拿不到位置就按"不是工程类"处理：范围外的读者是已知边界，不能因此判成"没有读者"。
		}
		return false;
	}

	/**
	 * 一次根枚举的完整性记账。
	 *
	 * <p>三类失败源的可恢复性完全不同，读数必须能区分，否则"没扫到"与"扫了但没有"仍然是同一个病换名字：</p>
	 * <ul>
	 *   <li>{@code walk-aborted}：遍历中途抛出，<b>已枚举的部分是残缺的</b>，而且与"枚举完了但为空"在结果集上
	 *       同形——只有这里这个布尔能分开它们；</li>
	 *   <li>{@code subtree-unreadable}：某个子树无法枚举（权限 / IO），通常持续存在，重试没有意义；</li>
	 *   <li>{@code file-unreadable}：单个类文件读不出来，下一轮可能恢复，所以必须记下是哪个文件。</li>
	 * </ul>
	 * 三者都让 {@link #complete()} 为假（处置一致：覆盖不可证），理由文本各自独立。类文件数量上限
	 * （{@link #MAX_READER_SCAN_CLASSES}）同样意味着"没看完"，按同一口径记账。
	 */
	static final class ClassFileWalk {
		private final List<String> failures = new ArrayList<>();
		private boolean aborted;
		private boolean capped;

		/** 整棵树的每个目录都枚举到了、每个类文件都读到了，才算走完。 */
		boolean complete() {
			return failures.isEmpty();
		}

		/** 遍历是否被中途抛出打断（与"走完了但少了一棵子树"分开记，两者的读法不同）。 */
		boolean aborted() {
			return aborted;
		}

		/** 到达类文件数量上限而提前停止枚举。 */
		boolean capped() {
			return capped;
		}

		void subtreeUnreadable(Path path, String detail) {
			record("subtree-unreadable", path, detail);
		}

		void fileUnreadable(Path path, String detail) {
			record("file-unreadable", path, detail);
		}

		void walkAborted(Path path, Throwable t) {
			aborted = true;
			record("walk-aborted", path, String.valueOf(t));
		}

		void classCapReached(Path path) {
			capped = true;
			record("class-cap", path, "more than " + MAX_READER_SCAN_CLASSES + " class files");
		}

		private void record(String kind, Path path, String detail) {
			if (failures.size() < MAX_WALK_FAILURES) {
				failures.add("kind=" + kind + " path=" + path + " detail=" + detail);
				// 拒绝路径必须可见：只调受 DEBUG 门控的 log(...) 等于把原因藏起来。
				warn("[LAYOUT-READERS] reader walk incomplete: kind=" + kind + " path=" + path
				     + " detail=" + detail);
			} else if (failures.size() == MAX_WALK_FAILURES) {
				failures.add("more failures not listed");
			}
		}

		/** 失败明细（去重前按发现顺序，已按 {@link #MAX_WALK_FAILURES} 截断）。 */
		String summary() {
			return String.join("; ", failures);
		}
	}

	/**
	 * 把构建输出里的 class 补进读者集合（只补尚未收录的：内存字节优先），并把枚举的完整性记进 {@code walk}。
	 *
	 * <p>枚举的每一处失败都要登记：静默跳过一棵读不了的子树，等于把"没看完"当成"没有读者"
	 * （见 {@link ClassFileWalk}）。失败登记之后仍继续访问兄弟节点——一处坏树不应该掩盖别处的读数。</p>
	 */
	static void collectClassFiles(Path root, Map<String, byte[]> into, ClassFileWalk walk) {
		if (!Files.isDirectory(root)) {
			walk.subtreeUnreadable(root, "root is not a directory");
			return;
		}
		FileVisitor<Path> visitor = new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
				if (into.size() > MAX_READER_SCAN_CLASSES) {
					walk.classCapReached(root);
					return FileVisitResult.TERMINATE;
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path p, BasicFileAttributes attrs) {
				if (!p.toString().endsWith(".class")) return FileVisitResult.CONTINUE;
				Path rel = root.relativize(p);
				String internal = rel.toString().replace('\\', '/');
				internal = internal.substring(0, internal.length() - ".class".length());
				// Mixin 等模板类不是可加载类，不能进入读者集合；
				// 否则它自己的字段引用可能被误算成"批次外读者"。
				if (RemoldAgent.isNonLoadableClass(internal.replace('/', '.'))) return FileVisitResult.CONTINUE;
				if (into.containsKey(internal)) return FileVisitResult.CONTINUE;
				try {
					into.put(internal, Files.readAllBytes(p));
				} catch (Throwable t) {
					// 不能当成"这个类不存在"：它可能正是读者。相对路径要留下，下一轮才知道该重试什么。
					walk.fileUnreadable(rel, String.valueOf(t));
				}
				return FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFileFailed(Path p, IOException exc) {
				// 目录与文件分开记：目录读不了通常持续存在（要重启或降级），单文件读不了可能是暂时的。
				if (Files.isDirectory(p)) walk.subtreeUnreadable(p, String.valueOf(exc));
				else if (p.toString().endsWith(".class")) walk.fileUnreadable(p, String.valueOf(exc));
				return FileVisitResult.CONTINUE;
			}
		};
		try {
			Files.walkFileTree(root, visitor);
		} catch (Throwable t) {
			// 遍历被抛出打断：已枚举的部分残缺，且没有任何结果集特征能说明这一点。
			walk.walkAborted(root, t);
		}
	}

	/**
	 * 覆盖不可证的理由；{@code null} 表示可证。
	 *
	 * <p>五处互相独立，顺序即优先级：前三处的读数比"walk 没走完"更具体（根集为空 / 没有磁盘落点 / 类不在宇宙里），
	 * 不能被它掩盖；枚举未完成排在最后，但它同样意味着"没看全"。</p>
	 */
	static String coverageReason(boolean missingInstrumentation, Set<Path> roots,
	                             Set<String> unmappedWithRemovals, Set<String> missingFromUniverse,
	                             ClassFileWalk walk) {
		if (missingInstrumentation) {
			return "instrumentation is not installed, so the loaded classes that may carry readers cannot be enumerated";
		}
		if (roots.isEmpty()) {
			return "no project class root was derived, so out-of-batch readers could not be enumerated";
		}
		if (!unmappedWithRemovals.isEmpty()) {
			return "batch classes with removed members have no file on disk (" + unmappedWithRemovals
				+ "), so the roots their readers live in are unknown";
		}
		if (!missingFromUniverse.isEmpty()) {
			return "batch classes with removed members are missing from the reader universe ("
				+ missingFromUniverse + ")";
		}
		if (!walk.complete()) {
			return "the class file walk over the project roots did not complete (" + walk.summary()
				+ "), so readers under those roots were not all enumerated";
		}
		return null;
	}

	/**
	 * 一次批量 {@code retransformClasses} 把缺字节的类补进缓存。
	 *
	 * <p><b>必须批量</b>：{@code retransformClasses} 每次调用都是一次 safepoint，逐类调会把热更拖成
	 * 几百次停顿。这里只用一个捕获型 transformer，不改字节、不参与布局判定。</p>
	 */
	private static void warmBytecodeCache(List<Class<?>> classes) {
		if (classes.isEmpty()) return;
		Class<?>[] targets = classes.toArray(new Class<?>[0]);
		Map<String, byte[]> captured = new ConcurrentHashMap<>();
		ClassFileTransformer capture = new ClassFileTransformer() {
			@Override
			public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
			                        ProtectionDomain pd, byte[] buffer) {
				if (classBeingRedefined != null && className != null && buffer != null) {
					captured.put(className.replace('/', '.'), buffer);
				}
				return null;
			}
		};
		inst.addTransformer(capture, true);
		try {
			RemoldAgent.enterInternalRetransform(new LinkedHashSet<>(classes.stream().map(Class::getName).collect(Collectors.toUnmodifiableList())));
			try {
				inst.retransformClasses(targets);
			} finally {
				exitInternalRedefine();
			}
		} catch (Throwable t) {
			warn("[LAYOUT-READERS] bulk retransform for cache warm-up failed: " + t);
			return;
		} finally {
			inst.removeTransformer(capture);
		}
		captured.forEach(RemoldAgent::recordRuntimeBytecodeIfAbsent);
	}
}
