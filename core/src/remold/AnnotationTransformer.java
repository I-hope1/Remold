package remold;

import remold.annotation.*;
import remold.ref.InitFix;
import org.objectweb.asm.*;
import org.objectweb.asm.commons.AdviceAdapter;
import org.objectweb.asm.tree.*;

import java.io.*;
import java.lang.annotation.Annotation;
import java.lang.instrument.ClassFileTransformer;
import java.lang.instrument.IllegalClassFormatException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import remold.RemoldAgent.LayoutDecision;
import remold.RemoldAgent.LayoutAction;
import remold.RemoldAgent.Liveness;
import remold.RemoldAgent.RemovedMemberScan;

import static remold.RemoldAgent.DEBUG;
import static remold.RemoldAgent.ENABLE_HOTSWAP_EVENT;
import static remold.RemoldAgent.FORCE_STATIC_LAMBDA;
import static remold.RemoldAgent.INIT_FIX;
import static remold.RemoldAgent.error;
import static org.objectweb.asm.Opcodes.*;
import remold.ref.PendingLoadPatch;
import remold.vcs.AlignmentMetaStore;

/**
 * 核心类文件转换器（ClassFileTransformer）。
 *
 * <p><b>设计文档与状态索引</b>：
 * 设计文档参见 {@code docs/topology/}（索引见 {@code docs/ANONYMOUS_CLASS_TOPOLOGY_PLAN.md}）与 {@code docs/initfix/}；
 * 实现状态参见 {@code docs/status.md} 与 {@code AGENTS.md}。</p>
 *
 * <p>挂载在 {@link java.lang.instrument.Instrumentation} 上的字节码转换器，
 * 负责在类初次加载及热更新（Redefine / Retransform）期间编织字节码：</p>
 *
 * <h2>核心职责</h2>
 * <ol>
 *   <li><b>初次加载拦截与匿名类对齐保护</b>：
 *       当新类被类加载器初次加载时（{@code classBeingRedefined == null}），检查
 *       {@link #pendingAlignedClasses}（由 {@link AnonClassAligner} 预登记）。
 *       若命中则优先返回对齐重命名后的字节码，防止类加载器从磁盘读取未对齐的原始编号产物。</li>
 *   <li><b>离线继承树维护（{@link HierarchyTree}）</b>：
 *       流式解析已加载类的父类、接口与修饰符信息存入轻量继承图，为 {@link remold.ref.ClassHierarchyOracle}
 *       提供全局离线元数据查询能力，避免触发死锁或非预期的类加载。</li>
 *   <li><b>运行时活跃字节码缓存</b>：
 *       将经过管线处理后的最终字节码同步至 {@link RemoldAgent#bytecodeCache}，
 *       为后续热更提供可信的基线字节码（避免反复读取磁盘原始编译产物导致编号漂移）。</li>
 *   <li><b>注解驱动的代码注入</b>：
 *       <ul>
 *         <li>{@link Tracker}：在构造器（{@code <init>}）出口处注入 {@link InstanceTracker#register(Object)}；</li>
 *         <li>{@link Profile}：在被标记方法入口/出口处注入性能探测探针代码。</li>
 *       </ul>
 *   </li>
 *   <li><b>Lambda 静态化增强（{@code FORCE_STATIC_LAMBDA}）</b>：
 *       通过 {@link #forceStaticLambdas} 将非捕获/捕获 Lambda 合成方法转化为静态方法以维持签名稳定，
 *       并注入 {@code $remold$lambdasForced} 标记字段（该字段由 {@link ClassDiffUtil} 对称过滤）。</li>
 *   <li><b>InitFix 字段初始化补丁准备</b>：
 *       在类被重定义前（{@code classBeingRedefined != null}），由 {@link RemoldAgent#processChanges}
 *       触发差分并调用 {@link remold.ref.InitFix#transform}，分析新增字段、反向切片初值表达式并装配伴生补丁类。</li>
 * </ol>
 *
 * @see AnonClassAligner
 * @see remold.ref.InitFix
 * @see InstanceTracker
 * @see RemoldAgent
 */
public class AnnotationTransformer implements ClassFileTransformer {

	//region Fields and Annotation Utilities
	static final String profileDesc = "L" + internalName(Profile.class) + ";";
	private static final byte[] PROFILE_DESC_BYTES = profileDesc.getBytes(StandardCharsets.US_ASCII);
	private static final byte[] LAMBDA_METAFACTORY_BYTES =
		"java/lang/invoke/LambdaMetafactory".getBytes(StandardCharsets.US_ASCII);
	private static final byte[] FORCED_MARKER_BYTES =
		"$remold$lambdasForced".getBytes(StandardCharsets.US_ASCII);

	static boolean containsAscii(byte[] haystack, byte[] needle) {
		if (haystack == null || needle == null || needle.length == 0 || haystack.length < needle.length) {
			return false;
		}
		byte first = needle[0];
		int limit = haystack.length - needle.length;
		for (int i = 0; i <= limit; i++) {
			if (haystack[i] != first) continue;
			int j = 1;
			while (j < needle.length && haystack[i + j] == needle[j]) {
				j++;
			}
			if (j == needle.length) return true;
		}
		return false;
	}

	private static boolean hasClassAnnotation(byte[] bytes, Class<? extends Annotation> annotationClass) {
		return hasClassAnnotation(bytes, "L" + annotationClass.getName().replace('.', '/') + ";");
	}
	private static boolean hasClassAnnotation(byte[] bytes, String annotationDesc) {
		if (!containsAscii(bytes, annotationDesc.getBytes(StandardCharsets.US_ASCII))) {
			return false;
		}
		final boolean[] found = {false};
		new ClassReader(bytes).accept(new ClassVisitor(ASM9) {
			@Override
			public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
				if (descriptor.equals(annotationDesc)) {
					found[0] = true;
				}
				return null;
			}
		}, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG);
		return found[0];
	}
	//endregion

	/**
	 * 对齐后待注入的类字节码缓存（<b>loader 身份 + 类内部名/点分名</b> → 对齐后的字节码）。
	 * 用于在未加载类首次被 JVM ClassLoader 加载时（classBeingRedefined == null），
	 * 拦截并返回对齐后的字节码，防止类加载器从磁盘读取未对齐的原始编号产物。
	 *
	 * <p><b>为什么键必须带 loader</b>：纯类名键会让 A 宿主对齐出来的字节被 B 首次加载的同名类消费——
	 * 那是 A 的字段布局与编号，装到 B 上就是错配（{@code docs/status.md} §5 风险 15）。scope 号由
	 * {@link AlignmentMetaStore#loaderScopeId} 统一分配，与 {@link PendingLoadPatch}、{@code InitFix}、
	 * {@code LoadFrontier} 同一口径，不另造第三套 loader 身份。</p>
	 *
	 * <p><b>"加载器未知"的登记</b>：批次提交时宿主类可能还没加载，谁会成为定义加载器要等 JVM 决定。
	 * 这类条目按 {@link PendingLoadPatch#ANY_SCOPE} 登记，出生时<b>先查精确 scope、再退回哨兵</b>。
	 * {@link PendingAlignedClasses#keySet()} / {@link PendingAlignedClasses#containsKey} /
	 * {@link PendingAlignedClasses#get} 保持"名字维度并集"的读法，供编号避让与诊断使用。</p>
	 */
	static final PendingAlignedClasses PENDING_ALIGNED = new PendingAlignedClasses();

	/**
	 * {@link #PENDING_ALIGNED} 的 {@code Map} 视图。
	 *
	 * <p><b>声明类型是二进制兼容契约</b>：这个字段历史上是 {@code Map<String, byte[]>}，已发布的
	 * 插件 jar（{@code plugin-fabric} / {@code plugin-mc-toast} 等）按旧字段描述符
	 * {@code Ljava/util/Map;} 链接它，声明类型一变就是链接期 {@code NoSuchFieldError}。
	 * 因此这里保持 {@code Map} 的声明类型、装入新的实现实例：描述符不变、行为升级。
	 * 精确 scope 的读写走包内可见的 {@link #PENDING_ALIGNED}（同一实例，不存在两份状态）。</p>
	 */
	public static final Map<String, byte[]> pendingAlignedClasses = PENDING_ALIGNED;

	/**
	 * {@link #pendingAlignedClasses} 的存储。键 = {@code scope + '\0' + 名字}，与
	 * {@code PendingLoadPatch.key} 同形态；scope 只取 {@link AlignmentMetaStore#loaderScopeId}
	 * 分配的值或 {@link PendingLoadPatch#ANY_SCOPE}，不持有 {@code ClassLoader} 强引用。
	 */
	public static final class PendingAlignedClasses extends AbstractMap<String, byte[]> {
		private final Map<String, byte[]> entries = new ConcurrentHashMap<>();

		private static String key(long scope, String name) {
			return scope + "\u0000" + name;
		}

		private static String nameOf(String key) {
			int split = key.indexOf('\u0000');
			return split < 0 ? key : key.substring(split + 1);
		}

		/** 登记一条"加载器未知"的待注入字节（批次提交时宿主尚未加载的形态）。 */
		@Override
		public byte[] put(String name, byte[] bytes) {
			return put(PendingLoadPatch.ANY_SCOPE, name, bytes);
		}

		/** 按 scope 登记；{@code scope} 必须来自 {@link AlignmentMetaStore#loaderScopeId}。 */
		public byte[] put(long scope, String name, byte[] bytes) {
			if (name == null || bytes == null) return null;
			return entries.put(key(scope, name), bytes);
		}

		/**
		 * 取走该 scope 下这个类的待注入字节（取到即删）。
		 *
		 * <p>斜杠名优先、点分名兜底，命中后两种键一起清掉——与引入 scope 之前的键规范化、
		 * 读取路径与清理时机完全一致。</p>
		 */
		public byte[] take(long scope, String slashName, String dotName) {
			byte[] hit = remove(scope, slashName);
			if (hit == null) return remove(scope, dotName);
			remove(scope, dotName);
			return hit;
		}

		/** 精确 scope 移除。 */
		public byte[] remove(long scope, String name) {
			return name == null ? null : entries.remove(key(scope, name));
		}

		/** 名字维度移除（所有 scope）：清理/回滚与旧"纯类名 remove"语义一致。 */
		@Override
		public byte[] remove(Object name) {
			if (!(name instanceof String wanted)) return null;
			byte[] hit = null;
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				if (!wanted.equals(nameOf(entry.getKey()))) continue;
				if (hit == null) hit = entry.getValue();
				entries.remove(entry.getKey());
			}
			return hit;
		}

		/** 名字维度读取（所有 scope 的并集；诊断/回滚用）。 */
		@Override
		public byte[] get(Object name) {
			if (!(name instanceof String wanted)) return null;
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				if (wanted.equals(nameOf(entry.getKey()))) return entry.getValue();
			}
			return null;
		}

		@Override
		public boolean containsKey(Object name) {
			return get(name) != null;
		}

		@Override
		public void clear() {
			entries.clear();
		}

		@Override
		public int size() {
			return entries.size();
		}

		/** 名字维度并集快照（编号避让需要"还有谁没被加载"的完整名单）。 */
		@Override
		public Set<String> keySet() {
			Set<String> names = new LinkedHashSet<>();
			for (String key : entries.keySet()) names.add(nameOf(key));
			return names;
		}

		/** 名字维度并集视图（{@link AbstractMap} 的读法；精确 scope 请用 {@link #take}/{@link #remove(long, String)}）。 */
		@Override
		public Set<Entry<String, byte[]>> entrySet() {
			Map<String, byte[]> names = new LinkedHashMap<>();
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				names.putIfAbsent(nameOf(entry.getKey()), entry.getValue());
			}
			return Set.copyOf(names.entrySet());
		}
	}

	/**
	 * An external redefine carries no new declaration when its bytes match either the
	 * pre-weave source baseline or the current runtime baseline. Such events (IDE hotswap
	 * re-sending unchanged bytes, external retransforms) must not fire {@code @OnReload}.
	 */
	static boolean isNoOpExternalRedefine(String dotClassName, byte[] rawBytes) {
		if (dotClassName == null || rawBytes == null) return false;
		byte[] source = RemoldAgent.getSourceBytecode(dotClassName);
		if (source != null && Arrays.equals(source, rawBytes)) return true;
		byte[] runtime = RemoldAgent.getRuntimeBytecode(dotClassName);
		return runtime != null && Arrays.equals(runtime, rawBytes);
	}

	//region ClassFileTransformer Core
	@Override
	public byte[] transform(ClassLoader loader, String className, Class<?> classBeingRedefined,
	                        ProtectionDomain protectionDomain, byte[] classfileBuffer) throws IllegalClassFormatException {
		if (className == null) return null;

		if (loader == null) return null;
		if (className.startsWith("org/objectweb/asm/")) return null;
		// 排除 Agent 自身类以避免递归重入；remold/probe/ 下为测试夹具专用，放行进入转换管线
		if (className.startsWith("remold/") && !className.startsWith("remold/probe/")) return null;

		RemoldAgent.InternalRedefineContext internalCtx = RemoldAgent.INTERNAL_CONTEXT.get();
		if (internalCtx != null && internalCtx.isRetransform) {
			// 内部探测性 retransform（例如 fetchBytecodeMemory），直接返回 null 保持原样
			return null;
		}

		String dotClassName = className.replace('/', '.');
		boolean isInternal = (internalCtx != null && internalCtx.isTarget(dotClassName));
		boolean modified = false;

		if (RemoldAgent.INTERNAL_AFFECTED_PASSTHROUGH
		    && internalCtx != null && classBeingRedefined != null && !isInternal
		    && !internalCtx.suppressesPostRedefine()) {
			internalCtx.passthroughHookHits++;
			// JBR 增强重定义会把"受影响的子类"一并拉进事务，并为每个子类回调 ClassFileLoadHook
			// 取它当前的字节。那些类不是本次热更目标：任何再织入/布局门都会被 JVM 当成它们的
			// 新版本，把已织入的字节二次织入 → link/verify 失败（裸 InternalError）。
			// 原样放行：null 表示"不修改"，JVM 使用它自己提供的当前字节。
			return null;
		}
		if (internalCtx != null && isInternal && classBeingRedefined != null) {
			internalCtx.targetHookHits++;
		}

		if (RemoldAgent.isBlacklisted(dotClassName)) return null;

		// 加载期拦截：若属于已对齐但尚未加载的类，优先使用对齐后的字节码。
		// 出生点补丁排在它之后：对齐结果是"已经算好的字节"，不能被原始 Raw 覆盖。
		// 消费顺序：先在**本次真实 loader 的 scope** 里找，找不到再退回"加载器未知"哨兵
		// （与 PendingLoadPatch.decide 同一口径）。别的 loader 名下的对齐字节一步都不能借。
		byte[] pending = null;
		if (classBeingRedefined == null) {
			long scope = AlignmentMetaStore.INSTANCE.loaderScopeId(loader);
			pending = PENDING_ALIGNED.take(scope, className, dotClassName);
			if (pending == null) {
				pending = PENDING_ALIGNED.take(PendingLoadPatch.ANY_SCOPE, className, dotClassName);
			}
			if (pending != null) {
				classfileBuffer = pending;
				modified = true;
				// 对齐结果就是生效字节：把同名的待决出生补丁消费掉，避免它在下一次加载时再插一脚。
				PendingLoadPatch.discard(loader, className);
			} else if (RemoldAgent.LOAD_HOOKS) {
				PendingLoadPatch.Decision decision = PendingLoadPatch.take(loader, className,
				 classfileBuffer, RemoldAgentBootstrap.isProjectLocation(protectionDomain),
				 RemoldAgent::applySourceTransforms);
				if (decision.applied()) {
					classfileBuffer = decision.bytes();
					modified = true;
				}
			}
		}

		// 注册到继承树：必须在生效字节确定之后，否则继承树拿到的是被替换前的形态，
		// 与下游 CacheWarmingTransformer/bytecodeCache 记录的字节不一致（规格 docs/vcs/07 §5 护栏 3）。
		try {
			HierarchyTree.register(classfileBuffer); // TODO: 如果父类是系统类，可能会出错
		} catch (Throwable ignored) {
		}

		byte[] bytes = classfileBuffer;  // 不clone，用引用做"是否修改"判断

		if (classBeingRedefined != null && !isInternal) {
			// ================== 外部重定义通道 (IDE JDWP / 外部 Agent) ==================
			// 0. 无变化判定：IDE/外部 Agent 的 retransform 或重复提交会带着与基线一致的字节进来，
			//    这不是"本轮真的被重定义"，不得再触发 @OnReload 等后置回调。
			boolean noOpExternal = isNoOpExternalRedefine(dotClassName, classfileBuffer);
			boolean captureOnly = internalCtx != null && internalCtx.suppressesPostRedefine();

			// 1. 重新织入 Mixin 注入点。
			// 基线捕获路径（retransformLoaded / 外部 retransform）拿到的 classfileBuffer 已经是
			// JVM 里实际生效的字节（对 Mixin 目标而言已织入）；再走一遍桥会在已织入字节上二次织入，
			// 追加 hash-mangled 的 @Unique 重复字段，之后 LayoutGate 会把它们看成"被删除"。
			// 因此 captureOnly 时直接把 JVM 输入当作基线，不再织入。
			byte[] woven = captureOnly ? bytes
				: RemoldAgent.applyTransformerBridges(loader, dotClassName, classBeingRedefined, bytes);
			if (woven != null && woven != bytes) {
				bytes = woven;
				modified = true;
			}

			// 2. 基线获取与 LayoutGate 校验
			byte[] oldBytecode = RemoldAgent.getRuntimeBytecode(dotClassName);
			if (oldBytecode == null) {
				oldBytecode = RemoldAgent.getSourceBytecode(dotClassName);
			}
			if (oldBytecode == null) {
				oldBytecode = RemoldAgent.fetchOriginalBytecode(classBeingRedefined);
			}

			if (oldBytecode != null) {
				ClassDiffUtil.ClassDiff diff = ClassDiffUtil.diff(oldBytecode, bytes);
				if (diff.hierarchyChanged) {
					RemoldAgent.error("[EXTERNAL-HOTSWAP] Hierarchy change detected for " + dotClassName + "; rejecting redefine.");
					throw new IllegalClassFormatException("Hierarchy change not supported: " + dotClassName);
				}
				// 注解成员默认值：已加载类会保留旧默认值，批量路径整类拒绝；外部通道必须有同一道门，
				// 否则 IDE 热更会把"看起来生效、实际仍旧值"的类放过去。
				String annotationDefaultChange = RemoldAgent.annotationDefaultGate(dotClassName, oldBytecode, bytes);
				if (annotationDefaultChange != null) {
					RemoldAgent.error("[EXTERNAL-HOTSWAP] Annotation default change rejected for "
						+ dotClassName + ": " + annotationDefaultChange);
					throw new IllegalClassFormatException("Annotation default change not supported: "
						+ dotClassName + " (" + annotationDefaultChange + ")");
				}

				// 布局门与批量/动态路径同源：方法删除、字段删除都按"批次外读者"判，
				// 不能退回存活实例判据（那回答的是"现在有没有实例"，与"之后有没有陈旧读者"正交）。
				// LAYOUT_GATE=off 时外部通道与动态入口一致：不做布局判决（注解默认值/REFUSE 门仍生效）。
				if (!LayoutGate.MODE_OFF.equals(RemoldAgent.LAYOUT_GATE)) {
					RemovedMemberScan scan = externalReaderScan(classBeingRedefined, dotClassName, oldBytecode, bytes, diff);
					Map<String, String> unextractable = Map.of();
					if (LayoutGate.checkChangedFields(diff.changedFields).verdict() == LayoutGate.Verdict.CHANGED_FIELD_TYPE
					    && !LayoutGate.hasStaticFieldChange(diff.changedFields)) {
						Set<String> checkFields = new LinkedHashSet<>(LayoutGate.typeChangedFields(diff.changedFields));
						if (diff.reinitFields != null) checkFields.addAll(diff.reinitFields);
						if (!checkFields.isEmpty()) {
							unextractable = InitFix.unextractableReinitFields(classBeingRedefined, diff.newClass, checkFields);
						}
					}
					Supplier<Liveness> livenessSupplier = () ->
						RemoldAgent.hasLiveInstances(classBeingRedefined) ? Liveness.LIVE : Liveness.NONE;
					LayoutDecision layoutDecision = RemoldAgent.decideLayout(dotClassName, diff.changedFields,
						RemoldAgent.LAYOUT_GATE, livenessSupplier, Set.of(dotClassName), scan, null,
						diff.reinitFields, unextractable);
					if (layoutDecision.action() == LayoutAction.REJECT) {
						String detail = layoutDecision.reason() != null ? layoutDecision.reason()
							: (layoutDecision.layout() != null ? layoutDecision.layout().detail() : "?");
						RemoldAgent.error("[EXTERNAL-HOTSWAP] Layout change rejected by LayoutGate: " + detail);
						throw new IllegalClassFormatException("Field layout change rejected for " + dotClassName + ": " + detail);
					}
					if (layoutDecision.action() == LayoutAction.WAIVE_REINIT) {
						RemoldAgent.info(LayoutReinitLog.allowance(dotClassName,
							layoutDecision.layout() != null ? layoutDecision.layout().detail() : "?"));
					}
				}

				// 3. InitFix 补丁构建
				if (INIT_FIX && (!diff.addedInstanceFields.isEmpty() || !diff.addedStaticFields.isEmpty() || !diff.reinitFields.isEmpty() || !diff.typeChangedFields.isEmpty() || remold.ref.InitializerReplay.mightReplay(diff) || remold.ref.ApplyInitializerReplay.mightReplay(diff))) {
					InitFix.transform(classBeingRedefined, bytes, diff);
					// 与批量路径的 [INITFIX-REFUSE] 同源：源码写了初值但切片提取不到（分支 / 环境依赖）
					// 时，继续重定义会让存量实例静默读零值，必须整类拒绝。
					Map<String, String> refused = InitFix.unexpressibleNewFieldInits(classBeingRedefined, diff);
					if (!refused.isEmpty()) {
						InitFix.discardPending(classBeingRedefined);
						RemoldAgent.error("[EXTERNAL-HOTSWAP] [INITFIX-REFUSE] " + dotClassName
							+ ": cannot extract new field initializer(s) " + refused + "; refusing redefine.");
						throw new IllegalClassFormatException("Unexpressible new field initializer(s) for "
							+ dotClassName + ": " + refused);
					}
				}
			}

			if (FORCE_STATIC_LAMBDA) {
				byte[] forced = forceStaticLambdas(bytes, className, loader);
				if (forced != bytes) {
					bytes = forced;
					modified = true;
				}
			}

			try {
				if (ENABLE_HOTSWAP_EVENT) {
					if (hasClassAnnotation(bytes, Tracker.class)) {
						bytes = injectTracker(bytes, className, loader);
						modified = true;
					}
					byte[] profiled = injectProfiler(bytes, className, loader);
					if (profiled != bytes) {
						bytes = profiled;
						modified = true;
					}
				}
			} catch (Throwable t) {
				error("Transformer crashed for class: " + dotClassName, t);
			}

			// 4. 后置任务注册（存活实例的枚举推迟到补丁应用时，见 InitFix.PendingPatch）
			if (!noOpExternal && !captureOnly) {
				RemoldAgent.scheduleDeferredPostRedefine(classBeingRedefined);
			}

			// 5. 更新基线缓存
			byte[] finalBytes = modified ? bytes : classfileBuffer;
			RemoldAgent.recordSourceBytecode(dotClassName, classfileBuffer);
			RemoldAgent.recordRuntimeBytecode(dotClassName, finalBytes);

			// 记下外部已应用（含织入）的字节指纹，让后续内部批次按"磁盘未变"跳过，避免同一改动二次回调
			if (!noOpExternal && !captureOnly) {
				RemoldAgent.recordExternalDiskBaseline(dotClassName, finalBytes);
			}

			if (DEBUG && modified) writeTo(className, bytes);
			return modified ? bytes : null;
		}

		// ================== 内部重定义 或 首次加载 通道 ==================
		if (FORCE_STATIC_LAMBDA) {
			byte[] forced = forceStaticLambdas(bytes, className, loader);
			if (forced != bytes) {
				bytes = forced;
				modified = true;
			}
		}

		try {
			if (ENABLE_HOTSWAP_EVENT) {
				if (hasClassAnnotation(bytes, Tracker.class)) {
					bytes = injectTracker(bytes, className, loader);
					modified = true;
				}

				// injectProfiler 内部已判断是否有@Profile，只在有时才返回修改后字节码
				byte[] profiled = injectProfiler(bytes, className, loader);
				if (profiled != bytes) {  // 引用不等 → 确实被修改了
					bytes = profiled;
					modified = true;
				}
			}
		} catch (Throwable t) {
			error("Transformer crashed for class: " + dotClassName, t);
		}

		if (DEBUG && modified) writeTo(className, bytes);

		byte[] resultBytes = modified ? bytes : classfileBuffer;
		if (classBeingRedefined == null) {
			// 按加载器权威性写入基线：拒绝 AppClassLoader/预测加载器裸副本覆盖宿主权威副本
			RemoldAgent.updateInitialBaseline(dotClassName, resultBytes, classfileBuffer, loader, pending != null);
		}
		return modified ? bytes : null;
	}
	//endregion

	//region Bytecode Injection - Instance Tracker
	/** @see InstanceTracker */
	private static byte[] injectTracker(byte[] bytes, String slashClassName, ClassLoader classLoader) {
		ClassReader cr = new ClassReader(bytes);
		ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_MAXS);

		ClassVisitor cv = new ClassVisitor(ASM9, cw) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor,
			                                 String signature, String[] exceptions) {
				MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);
				// 只拦截构造函数 <init>
				if ("<init>".equals(name)) {
					return new AdviceAdapter(ASM9, mv, access, name, descriptor) {
						@Override
						protected void onMethodExit(int opcode) {
							// 在构造函数返回之前 (RETURN 之前) 插入代码
							if (opcode != ATHROW) {
								mv.visitVarInsn(ALOAD, 0); // this
								// InstanceTracker.register(Object)
								mv.visitMethodInsn(INVOKESTATIC,
								 internalName(InstanceTracker.class),
								 "register", "(Ljava/lang/Object;)V", false);
							}
						}
					};
				}
				return mv;
			}
		};

		cr.accept(cv, ClassReader.EXPAND_FRAMES);
		return cw.toByteArray();
	}
	//endregion

	//region Bytecode Injection - Profiler
	/**
	 * <p>注入代码到类中，添加方法调用
	 * <p>跳过构造函数，静态代码块，桥接方法，以及无注解的方法
	 * @param slashClassName 类名，如 remold/MyClass
	 * @return 如果没有拦截点，则返回原始 bytes，否则返回修改后的字节码
	 * @see remold.profiler.ProfilerData
	 */
	private static byte[] injectProfiler(byte[] bytes, String slashClassName, ClassLoader targetLoader) {
		if (!containsAscii(bytes, PROFILE_DESC_BYTES)) {
			return bytes;
		}
		ClassReader cr = new ClassReader(bytes);
		ClassWriter cw = new MyClassWriter(cr, targetLoader);

		var cv = new ClassVisitor(ASM9, cw) {
			boolean anyProfiled = false;

			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor,
			                                 String signature, String[] exceptions) {
				MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);

				if (name.startsWith("<") || (access & ACC_SYNTHETIC) != 0 || (access & ACC_BRIDGE) != 0) {
					return mv;
				}

				return new AdviceAdapter(ASM9, mv, access, name, descriptor) {
					boolean isProfiled = false;
					int     startTimeVar;
					int     durationVar; // 用于存储计算好的耗时

					@Override
					public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
						if (descriptor.equals(profileDesc)) {
							isProfiled = true;
						}
						return super.visitAnnotation(descriptor, visible);
					}

					@Override
					protected void onMethodEnter() {
						if (!isProfiled) return;
						anyProfiled = true;

						// 所有的局部变量分配 (newLocal) 必须在方法入口处统一执行一次！
						startTimeVar = newLocal(Type.LONG_TYPE);
						durationVar = newLocal(Type.LONG_TYPE);

						// 记录 startTime = System.nanoTime();
						visitMethodInsn(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
						visitVarInsn(LSTORE, startTimeVar);
					}

					@Override
					protected void onMethodExit(int opcode) {
						// 如果是抛出异常退出，则不记录耗时（或者你也可以选择记录）
						if (!isProfiled || opcode == ATHROW) return;

						// 记录 duration = System.nanoTime() - startTime;
						visitMethodInsn(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
						visitVarInsn(LLOAD, startTimeVar);
						visitInsn(LSUB);

						// 直接 STORE 到刚才在 Enter 分配好的变量里，不再 newLocal
						visitVarInsn(LSTORE, durationVar);

						// 提取类名简写 (例如从 mindustry/gen/Building 变成 Building)
						String simpleClassName = slashClassName.substring(slashClassName.lastIndexOf('/') + 1);
						// 推入参数 1：String methodName
						visitLdcInsn(simpleClassName + "." + name);
						// 推入参数 2：long duration
						visitVarInsn(LLOAD, durationVar);
						// 调用 ProfilerData.record(String, long)
						visitMethodInsn(INVOKESTATIC, "remold/profiler/ProfilerData", "record", "(Ljava/lang/String;J)V", false);
					}
				};
			}
		};

		try {
			cr.accept(cv, ClassReader.EXPAND_FRAMES);
			// 只有发生了实际注入，才返回新字节码，否则返回原始字节码节省内存
			return cv.anyProfiled ? cw.toByteArray() : bytes;
		} catch (Throwable e) {
			RemoldAgent.error("Profiler injection failed for " + slashClassName, e);
			return bytes;
		}
	}

	private static byte[] injectBuildingProfiler(byte[] bytes) {
		ClassReader cr = new ClassReader(bytes);
		// 使用 COMPUTE_FRAMES 来自动重新计算 StackMapTable
		ClassWriter cw = new ClassWriter(cr, ClassWriter.COMPUTE_FRAMES);

		ClassVisitor cv = new ClassVisitor(ASM9, cw) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor,
			                                 String signature, String[] exceptions) {
				MethodVisitor mv = super.visitMethod(access, name, descriptor, signature, exceptions);

				if ("updateTile".equals(name) && "()V".equals(descriptor)) {
					return new AdviceAdapter(ASM9, mv, access, name, descriptor) {
						int startTimeVar;

						@Override
						protected void onMethodEnter() {
							// System.nanoTime()
							visitMethodInsn(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
							startTimeVar = newLocal(Type.LONG_TYPE);
							// 存入startTime
							visitVarInsn(LSTORE, startTimeVar);
						}

						@Override
						protected void onMethodExit(int opcode) {
							if (opcode != ATHROW) {
								// 获取当前时间并计算耗时
								visitMethodInsn(INVOKESTATIC, "java/lang/System", "nanoTime", "()J", false);
								visitVarInsn(LLOAD, startTimeVar);
								visitInsn(LSUB);
								int durationVar = newLocal(Type.LONG_TYPE);
								visitVarInsn(LSTORE, durationVar);

								// recordBuilding(Object obj, long duration)
								visitVarInsn(ALOAD, 0); // this
								visitVarInsn(LLOAD, durationVar); // duration
								visitMethodInsn(INVOKESTATIC, "remold/profiler/ProfilerData",
								 "recordBuilding", "(Ljava/lang/Object;J)V", false);
							}
						}
					};
				}
				return mv;
			}
		};
		cr.accept(cv, ClassReader.EXPAND_FRAMES);
		return cw.toByteArray();
	}
	//endregion

	//region Lambda Transformations

	public record ForceLambdaRef(MethodNode container, InvokeDynamicInsnNode indy, Handle impl, String implKey,
	                             boolean isContainerInstance) { }

	@SuppressWarnings("unchecked")
	private static List<AnnotationNode>[] prependNull(List<AnnotationNode>[] src) {
		if (src == null) return null;
		List<AnnotationNode>[] dst = new List[src.length + 1];
		System.arraycopy(src, 0, dst, 1, src.length);
		return dst;
	}

	private static void shiftLocalVariableAnnotations(List<LocalVariableAnnotationNode> anns) {
		if (anns == null) return;
		for (LocalVariableAnnotationNode lvan : anns) {
			if (lvan == null || lvan.index == null) continue;
			for (int i = 0; i < lvan.index.size(); i++) {
				Integer slot = lvan.index.get(i);
				if (slot != null) lvan.index.set(i, slot + 1);
			}
		}
	}

	static void shiftLocals(MethodNode mn) {
		for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
			if (insn instanceof VarInsnNode v) v.var++;
			else if (insn instanceof IincInsnNode i) i.var++;
		}
		if (mn.localVariables != null) {
			for (LocalVariableNode lvn : mn.localVariables) lvn.index++;
		}
		shiftLocalVariableAnnotations(mn.visibleLocalVariableAnnotations);
		shiftLocalVariableAnnotations(mn.invisibleLocalVariableAnnotations);
		if (mn.parameters != null) {
			mn.parameters.add(0, new ParameterNode("this$0", ACC_SYNTHETIC | ACC_FINAL));
		}
		mn.visibleParameterAnnotations   = prependNull(mn.visibleParameterAnnotations);
		mn.invisibleParameterAnnotations = prependNull(mn.invisibleParameterAnnotations);
		if (mn.visibleAnnotableParameterCount > 0)   mn.visibleAnnotableParameterCount++;
		if (mn.invisibleAnnotableParameterCount > 0) mn.invisibleAnnotableParameterCount++;
		mn.maxLocals++;
	}

	/**
	 * <p>将当前类中所有实例 lambda 方法强制转为静态方法。<br>
	 * 同时也对定义在实例方法中的静态 lambda（即未捕获 `this` 的 lambda）进行转换，强制其捕获 `this`。
	 *
	 * <p><b>幂等性（重要）</b>：本方法对同一份输入可以安全地重复调用——已经是
	 * “静态 + this 显式首参数”形态的 lambda 会被立即识别并原样返回，不会二次前置 {@code this}。
	 * 这是因为它在两条路径上都会被调用：{@link #transform} 拦截类加载/重定义时，
	 * 以及热更调度层在送入 {@code LambdaAligner.align} 之前。两条路径必须得到<b>完全一致</b>
	 * 的基线，否则“对齐时看到的字节码”和“JVM 里实际生效的字节码”会脱节，
	 * 反而制造出新的 {@link NoSuchMethodError}。</p>
	 *
	 * @param bytes         输入字节码
	 * @param slashClassName 当前类的内部名（形如 {@code com/example/Foo}）
	 * @param targetLoader  用于计算 StackMapTable 的目标 ClassLoader（可为 {@code null}）
	 * @return 变换后的字节码；无需变换或输入不可变换时，原样返回 {@code bytes}
	 */
	public static byte[] forceStaticLambdas(byte[] bytes, String slashClassName, ClassLoader targetLoader) {
		if (bytes == null || !containsAscii(bytes, LAMBDA_METAFACTORY_BYTES)) {
			return bytes;
		}
		// 快速幂等判断：已打 $remold$lambdasForced 标记字段时无需走 EXPAND_FRAMES 全量解压栈帧。
		if (containsAscii(bytes, FORCED_MARKER_BYTES) && hasForcedMarkerFast(bytes)) {
			return bytes;
		}
		ClassNode cn = new ClassNode(ASM9);
		try {
			new ClassReader(bytes).accept(cn, ClassReader.EXPAND_FRAMES);
		} catch (Exception e) {
			return bytes;
		}

		// 0. 幂等标记：本方法必须能被安全地重复调用。
		//
		// 为什么不能靠"描述符形状"推断是否已处理过：强转本身就是在首参数前插一个
		// `L<owner>;`，而 lambda 完全可能**本来就有**一个类型为 owner 的显式首参数
		// （例如 `void observe(Foo other) { run(() -> this.y + other.x); }` 编译出
		// `lambda$observe$0(LFoo;)V`）。这两种形态在字节码里一模一样，任何基于形状的
		// 判断都会把"本来就长这样"误判成"已经转换过"，或者反过来把真参数当成幻影 this
		// 剥掉，从而产出指向不存在方法的 indy（BootstrapMethodError）。
		//
		// 也试过用"传入的 byte[] 实例身份"做标记：实测 redefineClasses 会让 transformer
		// 收到字节码的**副本**（同一实例假设不成立），故不可用。
		//
		// 因此改用显式标记字段：它跟着字节码走，不依赖任何推断，且对所有调用路径统一生效。
		if (hasForcedMarker(cn)) return bytes;

		// 1. 序列化 lambda 会按 impl 签名字符串比对，改签名会破坏反序列化
		for (MethodNode mn : cn.methods) {
			if ("$deserializeLambda$".equals(mn.name)) return bytes;
		}

		final Set<String>          instanceSyntheticMethods = new HashSet<>();
		final Set<String>          staticSyntheticMethods   = new HashSet<>();
		final Set<String>          directlyCalled           = new HashSet<>();   // 被直接 invoke 的方法
		final List<ForceLambdaRef> references               = new ArrayList<>();

		for (MethodNode mn : cn.methods) {
			if ((mn.access & ACC_SYNTHETIC) == 0) continue;
			// 一律使用"方法名 + 该类里真实的原始描述符"作为键。
			//
			// 曾有版本在这里把首参数（若等于 owner 类型）剥掉，想用它消除"幻影 this"带来的
			// 形态差异。那是错的：剥掉之后键就不再唯一对应一个方法，一个**本来就带**
			// `L<owner>;` 显式首参数的真 lambda 会被误剥。例如
			//   void observe(Foo other) { run(() -> this.y + other.x); }   ->  lambda$observe$0(LFoo;)V
			// 决策时键变成 `lambda$observe$0:()V`，而下面改写句柄用的是 impl 的原始描述符，
			// 结果句柄被改成 `(LFoo;LFoo;)V` 而方法定义仍是 `(LFoo;)V` —— 链接期直接
			// BootstrapMethodError，恰是本方案要消除的错误。幂等性现在由标记字段负责，
			// 键不需要再承担这个职责。
			String key = mn.name + ":" + mn.desc;
			if ((mn.access & ACC_STATIC) == 0) instanceSyntheticMethods.add(key);
			else staticSyntheticMethods.add(key);
		}

		for (MethodNode mn : cn.methods) {
			// 排除构造函数，避免在 super() 之前访问 uninitializedThis 导致 VerifyError
			boolean isInstance = (mn.access & ACC_STATIC) == 0 && !mn.name.equals("<init>");
			for (AbstractInsnNode insn = mn.instructions.getFirst(); insn != null; insn = insn.getNext()) {
				if (insn instanceof MethodInsnNode m && m.owner.equals(slashClassName)) {
					directlyCalled.add(m.name + ":" + m.desc);
					continue;
				}
				if (!(insn instanceof InvokeDynamicInsnNode indy)) continue;
				if (!isLambdaMetafactory(indy.bsm)) continue;
				if (indy.bsmArgs == null || indy.bsmArgs.length < 2) continue;
				if (!(indy.bsmArgs[1] instanceof Handle impl)) continue;
				if (!slashClassName.equals(impl.getOwner())) continue;

				references.add(new ForceLambdaRef(mn, indy, impl,
				 impl.getName() + ":" + impl.getDesc(), isInstance));
			}
		}

		// 按 key 分组后统一决策
		Map<String, List<ForceLambdaRef>> byKey = new LinkedHashMap<>();
		for (ForceLambdaRef r : references) byKey.computeIfAbsent(r.implKey, k -> new ArrayList<>()).add(r);

		final Set<String> needConversionToStatic = new HashSet<>();
		final Set<String> needForceCaptureThis   = new HashSet<>();

		for (var e : byKey.entrySet()) {
			String key = e.getKey();
			List<ForceLambdaRef> refs = e.getValue();
			if (directlyCalled.contains(key)) continue;
			if (refs.get(0).impl.getName().startsWith("<")) continue;

			if (instanceSyntheticMethods.contains(key)
			    && refs.stream().allMatch(r -> {
			        int t = r.impl.getTag();
			        return t == H_INVOKESPECIAL || t == H_INVOKEVIRTUAL || t == H_INVOKEINTERFACE;
			    })) {
				needConversionToStatic.add(key);
			} else if (staticSyntheticMethods.contains(key)
			           && refs.stream().allMatch(r -> r.impl.getTag() == H_INVOKESTATIC && r.isContainerInstance)
			           // 【不变量：每个 lambda 恰好一个 receiver】
			           //
			           // 只给**零捕获**的静态 lambda 补 this。已经捕获了参数的静态 lambda 说明
			           // javac 已经把它写成"显式 receiver"形态（典型来源：源码里写了 `self.field`），
			           // 再前置一个 this 会得到 `(T,T)`——同一个 lambda 在"隐式 this"轮次里被
			           // 转成 `(T)`、在"显式 self"轮次里被转成 `(T,T)`，两轮描述符对不上：
			           // 旧槽位认不出新方法，被幽灵化，老 CallSite 静默失效（sg_b 实测）。
			           //
			           // 这条也顺手保证了"加不加 this"不取决于源码写法：无论 `this.x` 还是
			           // `self.x`，最终都是 `(T)`。
			           && refs.stream().allMatch(r -> Type.getArgumentTypes(r.indy.desc).length == 0)) {
				// 核心防护：必须所有引用点都在"可安全取 this"的实例方法里
				needForceCaptureThis.add(key);
			}
		}

		if (needConversionToStatic.isEmpty() && needForceCaptureThis.isEmpty()) {
			return bytes;
		}

		// 修改目标 lambda 方法定义。
		//
		// 注意查找方式：不再拿 key 去拼期望描述符（那正是上面注释里那类 bug 的来源），
		// 而是拿"该类里真实声明的名字 + 原始描述符"直接定位。这样：
		//   • 它一定命中真实存在的方法，不可能拼出一个不存在的方法；
		//   • 是否已经前置过 this，用"当前描述符是否等于原始描述符"判断 —— 这是无歧义的，
		//     因为原始描述符就是从这颗 ClassNode 上读出来的。标记字段是第一重幂等保证，
		//     这里是第二重。
		for (MethodNode mn : cn.methods) {
			String key = mn.name + ":" + mn.desc;
			if (needConversionToStatic.contains(key)) {
				mn.access |= ACC_STATIC;
				mn.desc = "(" + "L" + slashClassName + ";" + mn.desc.substring(1);
			} else if (needForceCaptureThis.contains(key)) {
				// 修改目标签名，使其接受 this 作为首个显式参数
				mn.desc = "(" + "L" + slashClassName + ";" + mn.desc.substring(1);
				// 静态方法新增参数，必须将其方法体内的局部变量统一后移 1 槽
				shiftLocals(mn);
			}
		}

		// 幂等护栏（第二重，第一重是入口处的标记字段）：方法定义刚刚才改过 desc，
		// 所以这里不可能再重复前置 this —— 上面的判断用的是"当前描述符 == 原始描述符"。
		// 保留 needConversionToStatic.isEmpty() && needForceCaptureThis.isEmpty() 的提前返回，
		// 让"无需转换"的类不产生任何字段/标记副作用。

		// 修改 invokedynamic 站点和入栈代码
		for (ForceLambdaRef ref : references) {
			String newDesc = "(L" + slashClassName + ";" + ref.impl.getDesc().substring(1);
			Handle handle = new Handle(
			 H_INVOKESTATIC,
			 ref.impl.getOwner(),
			 ref.impl.getName(),
			 newDesc,
			 ref.impl.isInterface()
			);
			if (needConversionToStatic.contains(ref.implKey)) {
				ref.indy.bsmArgs[1] = handle;
			} else if (needForceCaptureThis.contains(ref.implKey)) {
				if (!ref.isContainerInstance) continue; // 双重防御
				ref.indy.bsmArgs[1] = handle;

				Type[] captureTypes = Type.getArgumentTypes(ref.indy.desc);
				int    captureCount = captureTypes.length;

				InsnList wrapper = new InsnList();
				if (captureCount > 0) {
					// 直接采用容器方法原始的 maxLocals 作为临时槽起点，安全不冲突
					int baseLocal = ref.container.maxLocals;

					int[] temps     = new int[captureCount];
					int   nextLocal = baseLocal;
					for (int i = 0; i < captureCount; i++) {
						temps[i] = nextLocal;
						nextLocal += captureTypes[i].getSize();
					}

					// 倒序弹出栈顶现有参数
					for (int i = captureCount - 1; i >= 0; i--) {
						Type ct = captureTypes[i];
						wrapper.add(new VarInsnNode(ct.getOpcode(ISTORE), temps[i]));
					}

					// 先将 `this` 压入操作数栈底部
					wrapper.add(new VarInsnNode(ALOAD, 0));

					// 再将原捕获变量依次重新压回栈中
					for (int i = 0; i < captureCount; i++) {
						Type ct = captureTypes[i];
						wrapper.add(new VarInsnNode(ct.getOpcode(ILOAD), temps[i]));
					}
				} else {
					// 没有其他捕获变量时，直接压入 `this`
					wrapper.add(new VarInsnNode(ALOAD, 0));
				}

				ref.container.instructions.insertBefore(ref.indy, wrapper);
				// 更新 invokedynamic 描述符，增加 LClass; 类型的捕获声明
				ref.indy.desc = "(" + "L" + slashClassName + ";" + ref.indy.desc.substring(1);
			}
		}

		// 打上幂等标记：务必在真正改写之后、写盘之前添加，
		// 这样"本轮什么都没改"的类不会平白多出一个字段。
		addForcedMarker(cn);

		MyClassWriter cw = new MyClassWriter(targetLoader, ClassWriter.COMPUTE_FRAMES);
		try {
			cn.accept(cw);
			return cw.toByteArray();
		} catch (Exception e) {
			RemoldAgent.error("forceStaticLambdas failed for " + slashClassName, e);
			return bytes;
		}
	}
	//endregion

	//region Utils

	/**
	 * 幂等标记字段名。带 {@code $remold$} 前缀是为了避开与业务字段重名的可能。
	 * <p>声明为 {@code private static final synthetic} 且<b>不</b>赋值：{@code InitFix}
	 * 对"在 {@code <clinit>} 里找不到安全初始化表达式"的新增字段一律弃权（见
	 * {@code InitFix.buildPatch}），因此不会产生初始化代码；它也不参与任何语义。
	 * 之操作不用自定义 class attribute：那需要额外的读写与兼容处理，而字段在所有
	 * ASM 路径上天然可见，判断只需一次遍历。</p>
	 */
	private static final String FORCED_MARKER = "$remold$lambdasForced";

	/** 仅扫字段表验证 {@code $remold$lambdasForced}，避开 EXPAND_FRAMES 的方法体解码开销。 */
	private static boolean hasForcedMarkerFast(byte[] bytes) {
		final boolean[] found = {false};
		try {
			new ClassReader(bytes).accept(new ClassVisitor(ASM9) {
				@Override
				public FieldVisitor visitField(int access, String name, String descriptor,
				                               String signature, Object value) {
					if (FORCED_MARKER.equals(name)) {
						found[0] = true;
					}
					return null;
				}
			}, ClassReader.SKIP_CODE | ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		} catch (Exception ignored) {
			return false;
		}
		return found[0];
	}

	/** 判断该类是否已被 {@link #forceStaticLambdas} 处理过。 */
	private static boolean hasForcedMarker(ClassNode cn) {
		for (FieldNode f : cn.fields) {
			if (FORCED_MARKER.equals(f.name)) return true;
		}
		return false;
	}

	/** 给类打上幂等标记（已存在则不重复添加）。 */
	private static void addForcedMarker(ClassNode cn) {
		if (hasForcedMarker(cn)) return;
		// JVMS 4.5：接口字段必须是 public static final，private 会 ClassFormatError (0x101A)
    int access = (cn.access & ACC_INTERFACE) != 0
        ? ACC_PUBLIC  | ACC_STATIC | ACC_FINAL | ACC_SYNTHETIC   // 0x1019
        : ACC_PRIVATE | ACC_STATIC | ACC_FINAL | ACC_SYNTHETIC;  // 0x101A
		cn.fields.add(new FieldNode(
			access, FORCED_MARKER, "Z", null, null));
	}

	private static boolean isLambdaMetafactory(Handle h) {
		return "java/lang/invoke/LambdaMetafactory".equals(h.getOwner())
		       && ("metafactory".equals(h.getName()) || "altMetafactory".equals(h.getName()));
	}

	@SuppressWarnings("ResultOfMethodCallIgnored")
	private static void writeTo(String className, byte[] classfileBuffer) {
		File file = new File("./classes/" + className + ".class");
		file.getParentFile().mkdirs();
		try (FileOutputStream fos = new FileOutputStream(file)) {
			fos.write(classfileBuffer);
		} catch (IOException e) {
			error("Failed to write bytes", e);
		}
	}

	public static String dot2slash(String dotClassName) {
		return dotClassName.replace('.', '/');
	}
	public static String internalName(Class<?> clazz) {
		return clazz.getName().replace('.', '/');
	}
	public static String getDescriptor(Class<?> cls) {
		return Type.getDescriptor(cls);
	}
	//endregion

	//region Hierarchy Tree
	/**
	 * 类层级缓存树
	 * 用于在不触发 ClassLoader.loadClass 的前提下，判断类的继承与实现关系
	 */
	public static class HierarchyTree {
		private static final ConcurrentHashMap<String, HierarchyNode> tree = new ConcurrentHashMap<>();

		private static final class HierarchyNode {
			final String superName;
			final String[] interfaces;
			final int access;

			HierarchyNode(String superName, String[] interfaces, int access) {
				this.superName = superName;
				this.interfaces = interfaces;
				this.access = access;
			}
		}

		public static void register(byte[] classfileBuffer) {
			try {
				ClassReader reader = new ClassReader(classfileBuffer);
				tree.put(reader.getClassName(), new HierarchyNode(
					reader.getSuperName(), reader.getInterfaces(), reader.getAccess()));
			} catch (Exception ignored) {
			}
		}

		public static void register(ClassNode cn) {
			if (cn == null || cn.name == null) return;
			String[] itfs = cn.interfaces == null ? new String[0] : cn.interfaces.toArray(new String[0]);
			tree.put(cn.name, new HierarchyNode(cn.superName, itfs, cn.access));
		}

		public static remold.ref.ClassHierarchyOracle.HierarchyCheck checkAssignableFrom(String superType, String subType, ClassLoader loader) {
			if (superType == null) return remold.ref.ClassHierarchyOracle.HierarchyCheck.UNKNOWN;
			if (superType.equals(subType) || "java/lang/Object".equals(superType)) {
				return remold.ref.ClassHierarchyOracle.HierarchyCheck.YES;
			}
			if (subType == null) return remold.ref.ClassHierarchyOracle.HierarchyCheck.UNKNOWN;

			Queue<String> queue   = new LinkedList<>();
			Set<String>   visited = new HashSet<>();
			queue.add(subType);
			visited.add(subType);
			boolean incomplete = false;

			while (!queue.isEmpty()) {
				String        current = queue.poll();
				HierarchyNode node    = getNode(current, loader);

				if (node == null) {
					incomplete = true;
					continue;
				}

				if (node.superName != null) {
					if (node.superName.equals(superType)) return remold.ref.ClassHierarchyOracle.HierarchyCheck.YES;
					if (visited.add(node.superName)) {
						queue.add(node.superName);
					}
				}

				if (node.interfaces != null) {
					for (String itf : node.interfaces) {
						if (itf.equals(superType)) return remold.ref.ClassHierarchyOracle.HierarchyCheck.YES;
						if (visited.add(itf)) {
							queue.add(itf);
						}
					}
				}
			}
			return incomplete ? remold.ref.ClassHierarchyOracle.HierarchyCheck.UNKNOWN : remold.ref.ClassHierarchyOracle.HierarchyCheck.NO;
		}

		/**
		 * 核心逻辑：判断 subType 是否是 superType 的子类或实现类
		 * 采用 BFS (广度优先搜索) 遍历继承树
		 */
		public static boolean isAssignableFrom(String superType, String subType, ClassLoader loader) {
			return checkAssignableFrom(superType, subType, loader) == remold.ref.ClassHierarchyOracle.HierarchyCheck.YES;
		}

		/**
		 * 已登记的 {@code superType} 的全部子类型（内部名，含间接子类与实现类，不含自身）。
		 *
		 * <p><b>完备性边界</b>：只覆盖已登记进本继承图的类型。但"有存活实例的子类"必然已被加载，
		 * 而本图的登记发生在每次 {@code transform}（{@link #register(byte[])}）与卸载/替换路径上，
		 * 因此对"存量重置作用域"这类需要枚举"可能存在的子类实例"的判据，本集合就是完备的：
		 * <b>没有登记 ⇒ 没有实例</b>。不要用它回答"某个类是否存在"之类与实例无关的问题。</p>
		 */
		public static Set<String> knownSubtypes(String superType, ClassLoader loader) {
			Set<String> out = new LinkedHashSet<>();
			if (superType == null) return out;
			for (String candidate : tree.keySet()) {
				if (candidate.equals(superType)) continue;
				if (isAssignableFrom(superType, candidate, loader)) out.add(candidate);
			}
			return out;
		}

		/**
		 * 获取类节点，如果缓存中没有，尝试从目标 ClassLoader 以资源流的方式读取，
		 * 坚决不使用 Class.forName！
		 */
		private static HierarchyNode getNode(String slashName, ClassLoader loader) {
			HierarchyNode node = tree.get(slashName);
			if (node != null) return node;

			// 尝试从缓存获取 (兼容原有的 bytecodeCache)
			String dotName     = slashName.replace('/', '.');
			byte[] cachedBytes = RemoldAgent.getRuntimeBytecode(dotName);
			if (cachedBytes != null) {
				register(cachedBytes);
				return tree.get(slashName);
			}

			// 兜底：作为资源读取，不触发类加载
			if (loader == null) loader = ClassLoader.getSystemClassLoader();
			try (InputStream is = loader.getResourceAsStream(slashName + ".class")) {
				if (is != null) {
					byte[] bytes = is.readAllBytes();
					register(bytes);
					return tree.get(slashName);
				}
			} catch (Exception ignored) { }

			return null;
		}

		public static boolean isInterface(String slashName, ClassLoader loader) {
			HierarchyNode node = getNode(slashName, loader);
			return node != null && (node.access & ACC_INTERFACE) != 0;
		}
	}
	//endregion

	//region Custom ClassWriter
	/**
	 * <p>COMPUTE_FRAMES 会调用 getCommonSuperClass 推断类型层级。<br>
	 * 默认实现用 Class.forName 加载类，在 transformer 内部触发新的类加载，<br>
	 * 可能导致 LinkageError: duplicate class definition（正在被定义的类被二次加载）。<br>
	 * 该类完全绕开类加载，直接从 bytecodeCache 读字节码提取 superName，<br>
	 * 在 cache 中找不到时才 fallback 到 java/lang/Object。
	 **/
	public static class MyClassWriter extends ClassWriter {
		private final ClassLoader targetLoader;
		public MyClassWriter(ClassReader cr, ClassLoader targetLoader) {
			super(cr, ClassWriter.COMPUTE_FRAMES);
			this.targetLoader = targetLoader;
		}
		public MyClassWriter(ClassLoader targetLoader, int flags) {
			super(flags);
			this.targetLoader = targetLoader;
		}
		@Override
		protected String getCommonSuperClass(String type1, String type2) {
			if (type1 == null || type2 == null) {
				return "java/lang/Object";
			}
			if (type1.equals(type2)) {
				return type1;
			}

			if ("java/lang/Object".equals(type1) || "java/lang/Object".equals(type2)) {
				return "java/lang/Object";
			}

			// 若一方为接口且另一方实现/继承该接口，对齐 ASM 默认 ClassWriter 语义返回该接口；
			// 仅在二者无接口赋值关系时保守退回 Object（普通类对普通类热路径不触发 BFS）。
			boolean itf1 = HierarchyTree.isInterface(type1, targetLoader);
			boolean itf2 = HierarchyTree.isInterface(type2, targetLoader);
			if (itf1 || itf2) {
				if (itf1 && HierarchyTree.isAssignableFrom(type1, type2, targetLoader)) {
					return type1;
				}
				if (itf2 && HierarchyTree.isAssignableFrom(type2, type1, targetLoader)) {
					return type2;
				}
				return "java/lang/Object";
			}

			// LCA（最近公共祖先）：先收集 type1 的全部祖先（含自身）到一个集合，
			// 再沿 type2 的 superName 链自底向上走，遇到的第一个在集合中的类型即为 LCA。
			//
			// 复杂度 O(depth1 + depth2)，只做两次线性遍历。
			// 相比"反复调用 isAssignableFrom 向上试探"的做法（每次都是对整棵层级的一次
			// BFS，最坏 O(depth × hierarchy)），这里是严格更优的，也是 ASM COMPUTE_FRAMES
			// 文档推荐的口径。集合用 HashSet：链上每个类型只需 O(1) 判断是否在祖先集合里。
			Set<String> ancestors = new HashSet<>();

			String current = type1;
			while (current != null) {
				if (!ancestors.add(current)) {
					break;   // 防止异常字节码导致父类环死循环
				}

				if ("java/lang/Object".equals(current)) {
					break;   // Object 是根，再往上没有 superName
				}

				HierarchyTree.HierarchyNode node = HierarchyTree.getNode(current, targetLoader);
				if (node == null) {
					// 上游更深祖先不可解析时停止向上收集，保留已收集到的部分祖先链（含当前不可解析的
					// 直接父类名），继续沿 type2 匹配低层公共祖先，避免过早退回 Object 引发 VerifyError。
					break;
				}

				current = node.superName;
			}

			Set<String> visited2 = new HashSet<>();
			current = type2;
			while (current != null) {
				if (ancestors.contains(current)) {
					return current;   // 自底向上第一个命中即最近公共祖先
				}

				if (!visited2.add(current) || "java/lang/Object".equals(current)) {
					return "java/lang/Object";
				}

				HierarchyTree.HierarchyNode node = HierarchyTree.getNode(current, targetLoader);
				if (node == null) {
					return "java/lang/Object";
				}

				current = node.superName;
			}

			return "java/lang/Object";
		}
	}
	/**
	 * 外部重定义通道的读者扫描：与批量/动态路径共用 {@link RemovedMemberScanner} 与
	 * "未扫描即拒绝"的语义。取不到磁盘落点时，仍把 Diff 已确认的删除事实带进判决。
	 */
	private static RemovedMemberScan externalReaderScan(Class<?> type, String dotClassName, byte[] oldBytes,
	                                                   byte[] newBytes, ClassDiffUtil.ClassDiff diff) {
		boolean removedMethods = !diff.removedMethods.isEmpty();
		boolean removedStaticFields = LayoutGate.hasRemovedStaticField(diff.changedFields);
		RemovedMemberScan scan;
		Path classFile = DynamicRedefineExecutor.classFilePath(type);
		if (classFile == null) {
			scan = RemovedMemberScan.unscanned(removedMethods, removedStaticFields, List.of());
		} else {
			// 扫描器自己取运行时基线（缓存命中，或对已登记类做一次捕获式 retransform）。
			// 这里不把外部通道的 oldBytes 写进缓存：它可能来自源码基线而非 JVM 实际运行的字节，
			// 写错会让后续轮次把"旧字节"认成新字节。
			Map<String, byte[]> batch = new LinkedHashMap<>();
			batch.put(dotClassName, newBytes);
			Map<String, Path> paths = new LinkedHashMap<>();
			paths.put(dotClassName, classFile);
			scan = RemovedMemberScanner.scan(batch, paths).getOrDefault(dotClassName, RemovedMemberScan.NOT_SCANNED);
		}
		if ((removedMethods && !scan.removedMethods())
		    || (removedStaticFields && !scan.removedStaticFields())) {
			scan = new RemovedMemberScan(scan.scanned(), scan.readers(), scan.dispatchShifted(),
			 scan.removedMethods() || removedMethods,
			 scan.removedStaticFields() || removedStaticFields, scan.constantFields());
		}
		return scan;
	}

	//endregion
}