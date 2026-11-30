# 战报 · 战役 battle-20261129154453-fa8d

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-11-29T16:29:41.380Z · 阶段 reported-gaps · 基线 feat/adversarial-hardening-3@6c5448725b00 · 证据 53 条（已作废 1）

## 1. 目标
第三波对抗硬化：消灭第二波实测暴露的两类真实缺陷（抛弃式预测 loader 与其 Class 副本的线性滞留、畸形输入在扫描层被静默吞掉），把类级泛型签名与 getDeclaredFields 口径下沉进 check 期探针，并补齐 T12 运行时版本矩阵的对照读数；全部结论落在业务终局 Oracle 与真实退出码上。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| K | 预测副本与 EphemeralClassLoader 滞留：抛弃式 loader 及其副本必须可回收（soak --strict 作回归门） | high | merged | 2 | 5/5 | 0 | 1/1 | ✓ |
| L | 畸形输入静默跳过：文件扫描/解析层的 catch(Throwable ignored) 必须换成可报告的拒绝（warn + 台账） | low | merged | 5 | 3/3 | 0 | 3/3 | ✓ |
| M | 元数据漂移检测下沉：类级泛型 Signature 与 getDeclaredFields 口径进 check 期探针（只报不拦，门禁不削弱） | high | merged | 5 | 5/5 | 0 | 3/3 | ✓ |
| O | T12 运行时矩阵：JBR 17/21/25（+ 可用时 JDK11 Trava）同一序列对照，读数入表 | low | merged | 4 | 5/5 | 1 | 0/1 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| K | core/src/remold/LoadedClassIndex.java | +31 / -1 |  |
| K | tests/src/remold/LayoutPredictorEphemeralRetentionTest.java | +185 / -0 | ⚠ 测试/构建/CI |
| K | tests/src/remold/LoadedClassIndexEphemeralRetentionTest.java | +279 / -0 | ⚠ 测试/构建/CI |
| L | core/src/remold/AgentWatchCoordinator.java | +41 / -17 |  |
| L | core/src/remold/BatchHotswapExecutor.java | +26 / -30 |  |
| L | core/src/remold/util/ClassFileScan.java | +167 / -0 |  |
| L | tests/src/remold/adversarial/MalformedScanReportTest.java | +279 / -0 | ⚠ 测试/构建/CI |
| M | core/src/remold/BatchHotswapExecutor.java | +13 / -2 |  |
| M | core/src/remold/evict/ReflectionCacheManager.java | +84 / -4 |  |
| M | tests/build.gradle | +38 / -0 | ⚠ 测试/构建/CI |
| M | tests/src/remold/ParameterMetadataDriftWarnProbe.java | +598 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/.gitignore | +3 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/README.md | +173 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/build.sh | +64 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/apiv1/probe/matrix/Api.java | +5 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/apiv1/probe/matrix/Impl.java | +8 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/apiv2/probe/matrix/Api.java | +7 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/enumv1/probe/matrix/Color.java | +5 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/enumv2/probe/matrix/Color.java | +5 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v1/probe/matrix/Base.java | +7 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v1/probe/matrix/Host.java | +40 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v1/probe/matrix/OtherBase.java | +7 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v1/probe/matrix/Uses.java | +13 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v10signature/probe/matrix/Host.java | +45 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v11lambda/probe/matrix/Host.java | +40 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v12sigchange/probe/matrix/Host.java | +40 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v2body/probe/matrix/Host.java | +40 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v3addfield/probe/matrix/Host.java | +45 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v4fieldtype/probe/matrix/Host.java | +40 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v5delmethod/probe/matrix/Host.java | +37 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v6delfield/probe/matrix/Host.java | +36 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v7staticfield/probe/matrix/Host.java | +45 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v8staticfinal/probe/matrix/Host.java | +40 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/fixtures/v9super/probe/matrix/Host.java | +40 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/run.sh | +300 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/src/matrix/RawAgent.java | +20 / -0 | ⚠ 测试/构建/CI |
| O | tests/adversarial/runtime-matrix/src/matrix/RawProbe.java | +546 / -0 | ⚠ 测试/构建/CI |

> ⚠ 有 31 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| C1 | 拒绝必须可报告：任何拦截/跳过路径都要经 warn/台账暴露，不得只 catch(Throwable ignored) 静默丢弃 | 202611291551, 202611291553, 202611291555, 202611291607, 202611291612, 202611291613, 202611291622, 202611291622, 202611291629 |
| C2 | 半生效或未生效不得虚报成功：新方法体生效但字段值未补的类必须单独点名且不计入干净成功 | 202611291629 |
| C3 | 以 Class 为键的内部表不得强引用：含 Remold 内部抛弃式 loader 产生的临时副本，必须可被 GC 回收 | 202611291558, 202611291559, 202611291603, 202611291611, 202611291629 |
| C4 | 检测下沉不得削弱既有门禁：新增 check 期探针只报不改判，既有 PASS/REJECT 语义保持 | 202611291557, 202611291557, 202611291604, 202611291604, 202611291605, 202611291606, 202611291606, 202611291629 |
| C5 | 业务终局 Oracle：断言落在字段值/引用同一性/反序列化读回等业务可观测终局，不用日志、计数器或调用成功作代理 | 202611291557, 202611291558, 202611291559, 202611291603, 202611291604, 202611291605, 202611291606, 202611291607, 202611291608, 202611291611, 202611291612, 202611291613, 202611291629 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| L | core/src/remold/util/ClassFileScan.java: ledger.add(subject, code + ": " + detai…<br>core/src/remold/util/ClassFileScan.java: 		emit(line(subject, code, detail)); 		…<br>core/src/remold/util/ClassFileScan.java: 			report(subject, MALFORMED, describe(… | MalformedScanReportTest > unrelatedValidInputCannotCarryTheRejectionWithIt() FAI…<br>org.opentest4j.AssertionFailedError at MalformedScanReportTest.java:152 | C1 |
| M | (旧记录无片段) | [Remold] [WARN] [Forge/NeoForge] Unable to resolve Mixin transformer across Clas…<br>> Task :tests:metadataDriftSinkProbe FAILED | C4, C5 |
| L | core/src/remold/util/ClassFileScan.java: ledger.add(subject, code + ": " + detai…<br>core/src/remold/util/ClassFileScan.java: 		emit(line(subject, code, detail)); 		…<br>core/src/remold/util/ClassFileScan.java: 			report(subject, MALFORMED, describe(… | MalformedScanReportTest > unrelatedValidInputCannotCarryTheRejectionWithIt() FAI…<br>org.opentest4j.AssertionFailedError at MalformedScanReportTest.java:152 | C1 |
| M | (旧记录无片段) | > Task :tests:metadataDriftSinkProbe FAILED<br>Exception in thread "main" org.opentest4j.AssertionFailedError: Exactly one clas… | C4, C5 |
| K | (旧记录无片段) | LoadedClassIndexEphemeralRetentionTest > the production snapshot builder drops t…<br>org.opentest4j.AssertionFailedError at LoadedClassIndexEphemeralRetentionTest.ja… | C3, C5 |
| M | core/src/remold/evict/ReflectionCacheManager.java: 		if (clazz == null \|\| newB…<br>core/src/remold/evict/ReflectionCacheManager.java: 			if (!Objects.equals(oldNod… | > Task :tests:metadataDriftSinkProbe FAILED<br>Exception in thread "main" org.opentest4j.AssertionFailedError: the mismatching … | C4, C5 |
| L | core/src/remold/util/ClassFileScan.java: ledger.add(subject, code + ": " + detai…<br>core/src/remold/util/ClassFileScan.java: 		emit(line(subject, code, detail), war…<br>core/src/remold/util/ClassFileScan.java: 			report(subject, MALFORMED, describe(… | > Task :tests:test FAILED<br>MalformedScanReportTest > unrelatedValidInputCannotCarryTheRejectionWithIt() FAI… | C1 |

## 4. 实证台账（压缩）
- [ev-20261129155042-83d5] probe 批次 L · exit 0 · PASS · stdout 524c699e97d9 · **已作废**（Gradle cache hit: log line 68 shows ":tests:test UP-TO-DATE" and the run finished in 2.4s, so no test actually executed. Not valid PASS evidence; re-recorded with --rerun.）
- [ev-20261129155109-49ef] probe 批次 L · exit 0 · SUPERSEDED · stdout adcee50c62bf · SUPERSEDED（被 ev-20261129162204-1e3d 覆盖）
- [ev-20261129155332-b480] probe 批次 L · exit 0 · SUPERSEDED · stdout 3c394b0e448a · SUPERSEDED（被 ev-20261129162204-1e3d 覆盖）
- [mut-20261129155345-4749] mutation 批次 L · killed · 基线 0 → 变异 1 · 不变量 C1
- [mut-20261129155446-27e7] mutation 批次 M · killed · 基线 0 → 变异 1 · 不变量 C4,C5
- [ev-20261129155533-94fb] probe 批次 L · exit 0 · SUPERSEDED · stdout be6bf9c8d5b3 · SUPERSEDED（被 ev-20261129162204-1e3d 覆盖）
- [mut-20261129155541-60b5] mutation 批次 L · killed · 基线 0 → 变异 1 · 不变量 C1
- [ev-20261129155735-8921] probe 批次 M · exit 0 · SUPERSEDED · stdout a29dc6a9e7e4 · SUPERSEDED（被 ev-20261129160413-d7da 覆盖）
- [ev-20261129155755-3f4b] probe 批次 M · exit 0 · SUPERSEDED · stdout d861e35974f5 · SUPERSEDED（被 ev-20261129160419-e55a 覆盖）
- [mut-20261129155811-532b] mutation 批次 M · killed · 基线 0 → 变异 1 · 不变量 C4,C5
- [ev-20261129155846-bf31] probe 批次 K · exit 0 · SUPERSEDED · stdout 3c394b0e448a · SUPERSEDED（被 ev-20261129155918-eef7 覆盖）
- [ev-20261129155918-eef7] probe 批次 K · exit 0 · PASS · stdout adcee50c62bf
- [mut-20261129155927-43ed] mutation 批次 K · killed · 基线 0 → 变异 1 · 不变量 C3,C5
- [ev-20261129160309-e82c] probe 批次 K · exit 0 · PASS · stdout b0c0768cb61d
- [ev-20261129160413-d7da] probe 批次 M · exit 0 · PASS · stdout 00165fc7db23
- [ev-20261129160419-e55a] probe 批次 M · exit 0 · PASS · stdout 3a1515ae30bf
- [mut-20261129160431-139e] mutation 批次 M · killed · 基线 0 → 变异 1 · 不变量 C4,C5
- [ev-20261129160540-3a88] probe 批次 M · exit 0 · SUPERSEDED · stdout a851a8a5080b · SUPERSEDED（被 ev-20261129160619-1ccd 覆盖）
- [ev-20261129160619-1ccd] probe 批次 M · exit 0 · PASS · stdout f46d6bc7ad36
- [ev-20261129160645-3353] probe 批次 M · exit 0 · PASS · stdout 8044ebb2ce93
- [ev-20261129160731-459c] probe 批次 O · exit 0 · SUPERSEDED · stdout c70656e5b97c · SUPERSEDED（被 ev-20261129161333-9e2e 覆盖）
- [ev-20261129160813-fdc0] probe 批次 O · exit 2 · BASELINE · stdout a3ca51eed4b7 · BASELINE（expect_exit=2，不计终态分母）
- [ev-20261129160853-e3e4] probe 批次 O · exit 0 · PASS · stdout 968ade108c3e
- [ev-20261129161027-cc69] probe 批次 O · exit 2 · SUPERSEDED · stdout a33d233d2172 · SUPERSEDED（被 ev-20261129161227-4851 覆盖）
- [ev-20261129161124-8cbc] probe 批次 K · exit 0 · PASS · stdout 1dcb9d315903
- [ev-20261129161227-4851] probe 批次 O · exit 0 · PASS · stdout 76a162b1d25d
- [ev-20261129161333-9e2e] probe 批次 O · exit 0 · PASS · stdout 039b0be8e44d
- [mut-20261129161339-287e] mutation 批次 O · error · 基线 0 → 变异 - · 不变量 C5
- [mrg-20261129161442-a152] merge 批次 K · OK · 7d227de
- [mrg-20261129161442-2aec] merge 批次 L · OK · 73ddaaf
- [mrg-20261129161442-d0b2] merge 批次 M · OK · 09a57a6
- [mrg-20261129161442-af4d] merge 批次 O · OK · 47cc99d
- [ev-20261129161507-7c68] probe 批次 K · exit 0 · SUPERSEDED · stdout ffd4f7a79319 · SUPERSEDED（被 ev-20261129162318-c654 覆盖）
- [ev-20261129161611-adb6] probe 批次 K · exit 0 · SUPERSEDED · stdout 234e6d733b82 · SUPERSEDED（被 ev-20261129162422-9377 覆盖）
- [ev-20261129161614-57ac] probe 批次 L · exit 0 · SUPERSEDED · stdout b14f41535c02 · SUPERSEDED（被 ev-20261129162425-6f3c 覆盖）
- [ev-20261129161619-36b6] probe 批次 M · exit 0 · SUPERSEDED · stdout adcee50c62bf · SUPERSEDED（被 ev-20261129162430-2747 覆盖）
- [ev-20261129161720-a4ab] probe 批次 O · exit 0 · SUPERSEDED · stdout 92b2a391c8e2 · SUPERSEDED（被 ev-20261129162532-8743 覆盖）
- [ev-20261129161813-f3d5] probe 批次 O · exit 0 · SUPERSEDED · stdout 40419faa7736 · SUPERSEDED（被 ev-20261129162625-e209 覆盖）
- [ev-20261129162021-706d] probe 批次 - · exit 1 · SUPERSEDED · stdout a70d2f16dec9 · SUPERSEDED（被 ev-20261129162900-e05d 覆盖）
- [ev-20261129162204-1e3d] probe 批次 L · exit 0 · PASS · stdout b14f41535c02
- [ev-20261129162214-b98f] probe 批次 L · exit 0 · PASS · stdout 1b7e6c2fa36d
- [mut-20261129162225-f2ec] mutation 批次 L · killed · 基线 0 → 变异 1 · 不变量 C1
- [mrg-20261129162259-df0a] merge 批次 K · OK · 67dbd47
- [mrg-20261129162300-9561] merge 批次 L · OK · 2fad8d1
- [mrg-20261129162300-2406] merge 批次 M · OK · 8b659d1
- [mrg-20261129162300-653c] merge 批次 O · OK · 783afc6
- [ev-20261129162318-c654] probe 批次 K · exit 0 · PASS · stdout 52f2bed85f75
- [ev-20261129162422-9377] probe 批次 K · exit 0 · PASS · stdout 599879842070
- [ev-20261129162425-6f3c] probe 批次 L · exit 0 · PASS · stdout b14f41535c02
- [ev-20261129162430-2747] probe 批次 M · exit 0 · PASS · stdout adcee50c62bf
- [ev-20261129162532-8743] probe 批次 O · exit 0 · PASS · stdout c22aa604c5f0
- [ev-20261129162625-e209] probe 批次 O · exit 0 · PASS · stdout bd8768ab28ba
- [ev-20261129162900-e05d] probe 批次 - · exit 0 · PASS · stdout a43726410571

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (6)
- **已修（K）**：抛弃式预测 loader 与其 Class 副本线性滞留。根因用弱引用+显式 full GC 的保留实验定位：`loadClassSnap` 每轮把 `getAllLoadedClasses()` 全量登记进 `LoadedClassIndex`（强引用 Class）→ 上一轮预测副本在 GC 前被登记 → 钉住 EphemeralClassLoader → 下轮再登记，两代互锁。修法：`LoadedClassIndex.put(...)` 入口拒绝 `LayoutPredictor.isEphemeralLoader(...)` 的副本（『预测副本永不参与仲裁』升级为入口不变式，公开描述符不变）。读数（100/1000 轮）：副本 peak 100→0、loader peak 100→0、unloaded +4→+99、真实 loader 增量 0、Metaspace +4.45→+3.61 MB 且四分位衰减；`soak --strict` 绿。
- **已修（L）**：畸形输入在扫描层被 `catch(Throwable ignored)` 静默吞掉。新增 `ClassFileScan` 统一报告器（注入式 `Warner`/`Ledger`/`ClassSink` 三个接缝），批次扫描与启动扫描 4 处改走同一接缝：`UNREADABLE-CLASS / MALFORMED-CLASS / NO-CLASS-NAME / TIMESTAMP-UNKNOWN / SYNC-FAILED` 各一行英文 warn + 台账条目，且被拒文件 fail-closed 不进后续阶段。
- **已修（M）**：类级泛型 `Signature` 漂移从静默变为可观测（`[SIG-DRIFT] <class>: class generic signature changed.`），并新增『运行时 `getDeclaredFields()` 与新字节声明不一致（缺字段/类型不符/多出字段）』的陈旧视图告警；参照物取真正送进 JVM 的字节。**只报不拦**，既有 PASS/REJECT 语义不变；字段增/删/重排不告警（降噪）。
- **新增读数（O，T12 运行时矩阵）**：JBR 21.0.8 与 JBR 25.0.4.1 在 13 行结构/行为判定上完全一致；Temurin 17/11 只 applied body/lambda/static-final/no-op，其余 UOE；JBR 把两种非法 major 包成 InternalError；产物实测 major 55×419 + 49×149（无 65，JBR 17 可加载，早先『major 65 冲突』的自测结论已由一手复核推翻）。
- **未修（新崩溃面，O 的 FINDING-O1，下一批 P）**：JBR 25 上 `class-file major` 与属性版本不一致的畸形类（实测 major=45）在**绕过门禁的 raw 层**触发 SIGSEGV（`VM_EnhancedRedefineClasses::do_topological_class_sorting+0x178`，exit 134）。门禁当前只判 `major >= 45 && major <= MAX`，因此 major=45 的降级类能过门禁 → 产品路径可达。修法建议：门禁要求 payload major **等于已加载类的 major**（降级/升级都不合法），并把 major=45/70 两形态补进 T10 corpus。
- **边界（如实记录）**：① K 未覆盖 JBR 17/25/DCEVM；`classes.host.ephemeral.peak` 语义收紧——只存在于抛弃式 loader 的副本不再出现在 `keySet`/`values`；② L 的启动扫描仍只有 warn（无轮次台账），`@OnReload` 实例缓存 / nest-host 前缀兜底 / classpath URI 取证兜底未纳入；③ M 只比本类 declared fields（祖先导致的子类偏移漂移、方法/注解视图陈旧不在范围），偏移仅读数；④ O 未覆盖 JBR 17（本机无发行包）、Trava/DECVM 11（用 Temurin 11 作非增强列）、产品门禁列；⑤ 三个探针载体（concurrency/soak/runtime-matrix）仍是独立 shell 入口，未下沉 CI。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
