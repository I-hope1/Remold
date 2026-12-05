# 战报 · 战役 battle-20261205082416-eb8e

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-05T08:55:26.590Z · 阶段 reported · 基线 feat/risk41@cff206f7b213 · 证据 13 条（已作废 1）

## 1. 目标
RISK-41：建立「合成内部类由真实平台定义并加载」的测试前提，使 MixinInnerClassHotSwap 的 live != null 生产路径真实可达（这是解锁条件，不是 M2/M5/M6/M7 与 C2/C3/C8 的自动完成证明——每一项仍需自己的独立 Oracle）。第一批：追踪 MixinInnerClassHotSwap:562-564、blockHost:739、redefineSyntheticSafely 与真实平台对 synthetic inner class 的创建/定义/加载/注册路径，确认 live 的真实来源（谁创建、哪个 ClassLoader 定义、平台何时视为已加载、生产代码从哪里查找），选出能真实触发该路径的最小真实平台环境；不得把裸 JVM、Fake transformer、测试侧 defineClass 或 Instrumentation 桩称为平台验证；交付调用链、环境选择与测试设计，不改产品代码。第二批：用真实平台加载合成内部类，同时观察目标类真实 Class 对象、定义它的 ClassLoader、实际加载来源、平台创建/注册证据、生产 MixinInnerClassHotSwap 的查找结果、live != null 分支确实执行的证据，并证明生产路径观察到的就是平台实际加载的同一个类（非同名/非另一加载器副本/非测试替身）；平台提供不了就 INCONCLUSIVE，不得人为补齐前提。后续批次再回到 MX-INV-3 补 M2/M5/M6/C2/C3/C8 与 M7 的独立证据；M3 仅在真实分支可达且变异产生可观察差异时重判；C7 快照 Oracle 与 --strict 变绿成因、agent jar 不可复现是独立缺口，不得因风险 41 完成而自动关闭。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R41A | R41A 调用链与平台选择：live 的真实来源、创建/定义/加载方、最小真实平台环境选型（不改产品代码） | high | merged | 1 | 5/5 | 0 | 0/0 | ✓ |
| R41B | R41B 闸门真实可达：真平台加载合成类 + 生产路径观察到同一 Class 对象 + live != null 分支执行证据 | high | merged | 4 | 2/2 | 0 | 0/0 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| R41A | docs/adversarial/31-risk41-platform-trace.md | +247 / -0 |  |
| R41B | docs/adversarial/31-risk41-platform-trace.md | +247 / -0 |  |
| R41B | docs/adversarial/32-risk41-platform-reachable.md | +114 / -0 |  |
| R41B | tests/adversarial/risk41/README.md | +41 / -0 | ⚠ 测试/构建/CI |
| R41B | tests/adversarial/risk41/run.sh | +75 / -0 | ⚠ 测试/构建/CI |
| R41B | tests/adversarial/risk41/src/mxat/r41/PlatformProbe.java | +580 / -0 | ⚠ 测试/构建/CI |
| R41B | tests/adversarial/risk41/src/mxat/r41/app/AnonTarget.java | +16 / -0 | ⚠ 测试/构建/CI |
| R41B | tests/adversarial/risk41/src/mxat/r41/mixin/AnonTargetMixin.java | +31 / -0 | ⚠ 测试/构建/CI |
| R41B | tests/adversarial/risk41/src/mxat/r41/r41.mixins.json | +8 / -0 | ⚠ 测试/构建/CI |

> ⚠ 有 6 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| Q1 | live 的真实来源可追溯：创建方、定义加载器、平台视为已加载的时机、生产代码查找位置均有源码位置级证据 | 202612050832, 202612050855 |
| Q2 | 选出的最小真实平台环境能真实触发该生产路径，且不是裸 JVM/Fake transformer/测试侧 defineClass/Instrumentation 桩 | 202612050832, 202612050855 |
| Q3 | 生产路径观察到的就是平台实际加载的同一个 Class 对象（同一 identity/加载器/来源），非同名或副本或替身 | 202612050855 |
| Q4 | live != null 分支确实执行的证据（读数/日志/计数），且平台提供不了时如实 INCONCLUSIVE | 202612050855 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| - | 无有效击杀变异 | - | - |

## 4. 实证台账（压缩）
- [ev-20261205082922-7703] probe 批次 R41A · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205082928-5794] probe 批次 R41A · exit 0 · PASS · stdout 193bbb2f7005
- [ev-20261205082936-707b] probe 批次 R41A · exit 0 · PASS · stdout 70cac096e674
- [mrg-20261205082958-43db] merge 批次 R41A · OK · ae3ffcf
- [ev-20261205082959-078e] probe 批次 R41A · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205083005-4458] probe 批次 R41A · exit 0 · PASS · stdout 4c1d719a611b
- [ev-20261205083222-513f] probe 批次 - · exit 0 · PASS · stdout c5dd2be90f12
- [mrg-20261205085207-2cbc] merge 批次 R41B · OK · 4e0636d
- [ev-20261205085217-3fb1] probe 批次 R41B · exit 4 · FAIL · stdout fa1e54a05729 · **已作废**（Acceptance criterion mis-specified by the Lead for the second time in two campaigns: the R41B carrier's honest outcome is exit 4 with `INCONCLUSIVE: the platform booted ... but the loader path defined the target un-woven`, while the recorded acceptance expected exit 0. An honest INCONCLUSIVE was machine-read as a failure. Campaign acceptance corrected to assert exit 4 and re-run green (ev-20261205085239-f6d1, same stdout hash, plus union ev-20261205085501-1cf7). Being recorded as a repeat of the N2 lesson so that "carriers that report INCONCLUSIVE/NOT_CONSTRUCTED must be dispatched with an acceptance that asserts their own non-zero exit" becomes a pre-dispatch checklist item rather than something I have to remember.）
- [mrg-20261205085228-9e21] merge 批次 R41B · OK · 9291961
- [ev-20261205085239-f6d1] probe 批次 R41B · exit 0 · PASS · stdout fa1e54a05729
- [ev-20261205085239-342e] probe 批次 R41B · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205085501-1cf7] probe 批次 - · exit 0 · PASS · stdout cad0c2f1712f

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (12)
- **本批最重要的结论是「没跨过去」，而且这次没跨过去是**带着诊断**的。** 平台**真的起来了**（全部真组件）：`platform.loader = net.minecraft.launchwrapper.LaunchClassLoader`、`platform.service = org.spongepowered.asm.service.mojang.MixinServiceLaunchWrapper`（**Mixin 自己选的**，不是塞的）、`platform.transformers = 2 个 Proxy`、`transformer.active = true`、Mixin 自带横幅 `Service Name : LaunchWrapper`；`launchwrapper-1.12.jar` 32 999 B、sha256 `57f402b6…682f`（与 R41A 记录一致），**落在 `/tmp` 未入库**。
- **卡点已定位到「装载路径」，不是「配置/织入」**：`R7.poke = target-body`（期望 `hook-anon`）、`R7.target.methods = poke`（只有 1 个方法，Mixin handler 没进来）、`R8.generated.names = []`（**没有合成内部类**）；但**同一份字节直接喂 transformer 是织得上的**（`diag.transform = in=295 out=469 changed=true`，点分名与内部名两条都成立）⇒ **配置已注册、Mixin 织入可用，是装载路径没把编织结果定义进 JVM**。最可能落点：1.12 的 `LaunchClassLoader.findClass` 在 `getClassBytes` 取不到字节时**回退 `URLClassLoader.findClass`（原样定义、不跑 transformer）**。
- **三条被排除的解释各有读数**：①配置没注册 —— `configs.discovered=[]` → 用公开 API `addConfiguration` 注册同一资源后 `added=[mxat.r41.mixins.json]`、织入立刻成立；②类被非平台 loader 定义 —— `classLoaderIsPlatform=true`；③目标被提前加载 —— **我早期那条「未提前加载」的读数是假的**：`ClassLoader.findLoadedClass` 在 21+ 反射不可达，改用 `getAllLoadedClasses` 过滤后仍为 `null`。**这条自我更正值得记：假读数来自不可达的反射 API，不是来自环境。**
- **R1/R2/R5/R6 全部 INCONCLUSIVE（无主体）**，并且**没有把「没发生」写成通过**：没有 `live{raw=…}` 行可抓，主体（合成类）根本不存在，属 NOT_SCANNED 那一类坑；**反向对照已并列**：旧载体（裸 JVM / 未加载目标）是 `isBlocked=false`、`GATE_REJECTED=0`、`notLoaded` 命中 —— 两组并列即分界，**本批没跨到后面那一侧**。
- **反例 (c) 正是本轮的真实状态**：平台注册有名字、可织入、JVM 里没有。它把「注册 ≠ 已定义」和旧载体 `GATE_REJECTED=0` 的成因照得很清楚 —— **这本身就是本批的收获**：以前我们只能从源码推断旧载体为何不可达，现在有了一个真实平台的同形对照。
- **载体替平台做了三件事，已逐条登记**（都不改字节、不改判定）：①相位推进（服务初始就是 `DEFAULT`，真实 launch 那次推进不会发生）+ 把两个 `Proxy` 标记 active；②服务的容器扫描 `getClassPath() = Launch.classLoader.getSources()` 自动发现返回空，故用公开 API 注册同一份配置；③夹具类只进平台容器、探针只在应用 classpath（否则父子委派会让目标由系统加载器定义，**读数是假的**）。
- **明确一句（这是本批最该被引用的一句）**：**解锁了**「最小真平台 + 该平台上 Mixin 配置与 transformer 确实织入」；**没解锁** `live != null` 分支，因此 `BLOCKED`/`blockHost` 面仍不可达 —— **M2/M5/M6/M7 与 C2/C3/C8 的状态一个都没变**，本批**不宣称**它们完成。
- **R41A 的调用链结论（后续批次可直接依赖）**：`live` 就是 JVM 里那个 `Class`；`MixinInnerClassHotSwap:247` 取它、`:248` 空则记 `notLoaded` 并 `continue` ⇒ **闸门 `:562` 在裸 JVM 里根本不执行**。生产查找手段 = **`Instrumentation.getAllLoadedClasses()` + `ClassCopySelector.pickNamed:87`**（rank `:37-42`、剔除抛式预测 loader `LayoutPredictor:376`），**不是** `Class.forName`、**不是** Mixin 注册表。四层「已加载」口径：注册 ≠ `isLoaded`(`loadCounter>0`) ≠ JVM 定义 ≠ 进入 `getAllLoadedClasses`（**生产只认最后一层**）。三层来源：编造方 = Mixin `InnerClassGenerator`；定义方 = **平台 loader**（`IMixinService` 22 个方法里没有定义入口）；触发方 = 目标代码首次解析。
- **下一批的入口很具体**：在 `LaunchClassLoader.findClass` 那条路径上确认 `getClassBytes` 是否返回 null（进而回退 `URLClassLoader.findClass`），并让 Mixin 的 `InnerClassGenerator` 真的产出合成类。**若确认是这个回退**，修法在**载体侧**（让字节源对 `getClassBytes` 可见 / 让 transformer 链被真正调用），不是在产品代码里。
- **一条流程失误（第二次同类，已修）**：R41B 的验收我又按「期望 exit 0」下，而载体诚实退出码是 4。已把验收改为断言 `exit == 4` 并重跑全绿。**上轮刚记过这条教训（N2），这轮又犯 —— 说明「NOT_CONSTRUCTED/INCONCLUSIVE 类载体的验收要断言自己的非零退出码」这条应该固化成派发前检查项，而不是靠记忆。**
- **未覆盖**：Fabric/NeoForge/任何 MC 版本外推（LaunchWrapper 是 MC≤1.12 平台，外推风险仍在，R41A 建议了仓库现成的 `tests/fabric-mixin-probe/anon/` 作最终确认）；JBR 17（未用 21 冒充）；Windows 路径；`.sources/` 在本机不存在 ⇒ 平台结论全部来自 `mixin-0.8.5.jar` / `launchwrapper-1.12.jar` 的**字节码**，与 0.8.5 版本绑定。
- **独立缺口未动（按要求）**：`--strict` 由 exit 1 变 0 的原因、agent jar 不可字节复现、C7 的快照 Oracle —— 三者都不因本批推进而关闭。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
