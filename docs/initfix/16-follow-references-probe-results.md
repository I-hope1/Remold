# 16 `FollowReferences` vs Stage A + `Unsafe` 实测记录

> **文档类型**：实测记录（只记实测读数与观测边界；实现状态以 [`docs/status.md`](../status.md) 为准）

本文记录对 JVMTI `FollowReferences` 能否作为 [`15-custom-migration-design.md`](15-custom-migration-design.md)（Custom Migration）底层实现机制的同进程实测读数，为 `ADR-MIG-1` 提供可复现的一手证据。

---

## 1. 实验环境与复现口径

- **分支与提交**：`feat/follow-references-migration-probe`（探针基线提交 `77b06ec`）
- **运行时**：`JBR-21.0.8+9-b1163.69`（`-XX:+AllowEnhancedClassRedefinition`，`-Xmx1g`）
- **原生库**：本机 `g++ -O2 -std=c++2b` 编译 `core/cpp/tool.cpp` 产出的 `tests/build/native/libtoolprobe.so`
- **探针入口**：历史探针提交 `77b06ec` 中的 `tests/src/FollowReferencesMigrationProbe.java` 与 `core/cpp/tool.cpp` 对比入口（`ADR-MIG-1` 拍板生产不采用 `FollowReferences` 后已从工作树清理，复现可检出 `77b06ec`）
- **执行命令（排他串行单跑）**：
  ```bash
  ./gradlew :tests:followReferencesMigrationProbe -Pp05.jbr=/home/ubuntu/toolchains/jbr-21 --console=plain
  ./gradlew :tests:verifyLogLanguage :tests:test --tests remold.LibToolTest --console=plain
  ```

---

## 2. 实测读数

### 2.1 `[1]` 同堆快照性能与数据等价性

- **堆构造**：200,000 个常驻背景对象（`BgNode` 链式 + 子数组，制造约 180~195 万条堆引用边）+ `N` 个目标类 `BenchPlayer` 实例（2 个 `int` 基本字段 + 3 个引用字段含循环引用 `partner`）。
- **轮次口径**：同一 JVM 进程同一堆内，每档 2 轮预热 + 7 轮交替实测（`Iterate+Unsafe` ↔ `FR-PrimOnly` ↔ `FR-Full`）；所有轮次结束后校验 `LibTool.taggedObjectCount() == 0`（均通过）。
- **等价性校验**：全部三档下 `FR-Full` 与 `Iterate+Unsafe` 抓取的实例数、基本字段值、引用字段对象身份（`==`）均 **100% 一致**；`FR-PrimOnly`（传 `klass = BenchPlayer.class`）抓取的引用字段数恒为 **`0`**（实证 JVMTI `FollowReferences` 的 `klass` 参数过滤被引用方而非引用方）。

| 目标数 `N` | 路径 | min (ms) | **median (ms)** | max (ms) | 分段中位数与资源读数 |
|:--|:--|--:|--:|--:|:--|
| `100` | `Iterate+Unsafe`（全 5 字段） | `6.16` | **`6.19`** | `6.21` | `enum=6.13ms`, `unsafeRead=0.06ms`, 桶 tag ≤ 64 |
| `100` | `FR-PrimOnly`（仅 2 基本字段） | `54.16` | **`54.28`** | `54.66` | `followSTW=54.22ms`, `getObjs=0.02ms`, `clean=0.02ms`, `tags=101` |
| `100` | `FR-Full`（全 5 字段） | `167.41` | **`167.62`** | `168.35` | `followSTW=167.43ms`, `getObjs=0.10ms`, `clean=0.06ms`, `tags=301`, `refCallbacks=1,781,626`（命中 `300`） |
| `1,000` | `Iterate+Unsafe`（全 5 字段） | `7.52` | **`7.57`** | `7.78` | `enum=7.02ms`, `unsafeRead=0.54ms`, 桶 tag ≤ 64 |
| `1,000` | `FR-PrimOnly`（仅 2 基本字段） | `57.73` | **`60.70`** | `61.67` | `followSTW=59.61ms`, `getObjs=0.80ms`, `clean=0.21ms`, `tags=1,001` |
| `1,000` | `FR-Full`（全 5 字段） | `181.70` | **`184.56`** | `186.21` | `followSTW=177.24ms`, `getObjs=6.46ms`, `clean=0.64ms`, `tags=3,001`, `refCallbacks=1,821,497`（命中 `3,000`） |
| `5,000` | `Iterate+Unsafe`（全 5 字段） | `9.89` | **`11.02`** | `12.85` | `enum=10.21ms`, `unsafeRead=0.83ms`, 桶 tag ≤ 64 |
| `5,000` | `FR-PrimOnly`（仅 2 基本字段） | `77.62` | **`80.17`** | `87.48` | `followSTW=61.09ms`, `getObjs=17.62ms`, `clean=1.25ms`, `tags=5,001` |
| `5,000` | `FR-Full`（全 5 字段） | `370.23` | **`373.74`** | `381.14` | `followSTW=211.34ms`, `getObjs=158.30ms`, `clean=3.25ms`, `tags=15,001`, `refCallbacks=1,952,937`（命中 `15,000`） |

**逐对象 1-hop `FollowReferences(initial_object)` 对照**（1 轮预热 + 5 轮实测）：

| 样本数 `N` | min (ms) | median (ms) | max (ms) | 单实例均值 | 回调计数 |
|--:|--:|--:|--:|--:|:--|
| `50` | `2.42` | `2.51` | `2.84` | `0.050 ms/inst` | `prims=100, refs=150` |
| `200` | `9.25` | `9.65` | `9.99` | `0.048 ms/inst` | `prims=400, refs=600` |

### 2.2 `[2]` 真实 JBR Stage A + Stage C 迁移端到端验证

- **演进形态**：V1 `PlayerRecord { int level, int experience, String rawTag }` → V2 `{ int level, int experience, long totalExperience, String tagPrefix, String tagSuffix }`（新增业务计算字段 + `rawTag` 拆分并在 V2 删除）。
- **实测结果**：
  - `StageASkeleton.buildWithLiveConstructors` 提交 Stage A 后，旧字段 `rawTag` 与新字段在堆实例上物理共存，旧 `describe()` 正常运行；
  - 窗口内新建 5 个实例即刻由 V2 构造器初始化；提交前对照确认 200 个存量实例的新字段仍为零值/null；
  - `LibTool.getInstances` 找到全部 205 个实例；`MIG-X10` 负向校验拦截未知字段与错类型；条件 CAS 提交 200 个存量实例；
  - Stage C 收敛删除 `rawTag`（`NoSuchFieldException`），200 个存量实例读到迁移终局值（`200/200`），5 个窗口实例完整保留 V2 构造器原值（`5/5`）。

### 2.3 `[3]` 并发修改窗口（`MIG-X07` TOCTOU）

- 后台线程在 `synchronized(target)` 内持续递增 `level` 并置 `experience = level * 100`：
  - **P1 快照一致性（STW 内）**：20 次 `FollowReferences` 抓取，`20/20` 满足 `experience == level * 100`（零对象内撕裂）；
  - **P1 → P2（5ms Java 计算）→ T2 提交**：`10/10` 次触发过期写入（`totalExperience != liveLevel * 1000L + liveExperience`，平均漂移 `223,597` 步）；
  - **暂停对照**：暂停后台线程后执行相同链路，`10/10` 全部一致。

### 2.4 `[4]` GC Root / 栈局部 / Monitor 盲区

- 目标对象同时被 `HeapHolder.ref` 与工作线程栈局部变量 + `synchronized(stackLocal)` 持有：
  - `LibTool.getReferrers` 命中 `HeapHolder`（正向对照通过）；
  - 原生 `FollowReferences` 边分类读数：`heapField=1`，`STACK_LOCAL=4`（全部 `referrer_tag_ptr == nullptr`）；
  - 模拟对象替换（改写 `HeapHolder.ref = replacement`）后观测到：工作线程栈局部变量仍指向旧实例（`splitBrain=true`），且另一线程在工作线程未释放旧锁期间直接进入 `synchronized(holder.ref)`（`brokenMutualExclusion=true`）。

---

## 3. 观测边界说明

- 本实测在 JBR 21.0.8、1 GiB 堆、200k 背景对象与 5 字段目标类下完成；不同 GC（如 ZGC/Shenandoah）或百万级目标实例下的绝对毫秒数会随堆规模变化，但 `FollowReferences` 的全堆边回调、`GetObjectsWithTags` 的 $O(T^2)$ 缩放趋势及 GC Root `referrer_tag_ptr == null` 属 JVMTI 规范与 HotSpot 实现结构性特征。

---

## 4. 后续对抗探针实测读数（JBR 21.0.8 & JBR 25.0.5）

本节补充记录针对双 ClassLoader、循环引用、C2 去优化、并发创建/GC、非幂等部分写入中断与全局熔断的对抗探针实测读数：

- **探针入口**：
  - [`tests/src/AdversarialCompositeMigrationProbe.java`](../../tests/src/AdversarialCompositeMigrationProbe.java)（`:tests:adversarialCompositeMigrationProbe`）
  - [`tests/src/AdversarialHardeningProbe.java`](../../tests/src/AdversarialHardeningProbe.java)（`:tests:adversarialHardeningProbe`，覆盖 `CM-X21`~`CM-X32`）

### 4.1 证据状态分级表

| 结论 / 现象 | 证据状态 | 实测读数与观测口径 |
|:--|:--|:--|
| 跨 `ClassLoader` 同名重定义导致另一加载器类解析错误 | **已实测** | JBR 21.0.8 & JBR 25.0.5 绕过前置门禁时，`loaderB` 重定义 `probe.adv.Base` 后 `Class.forName("probe.adv.Base", false, loaderA)` 返回 `loaderB` 的类（源码对应 `jvmtiEnhancedRedefineClasses.cpp:723` + `dictionary.cpp:321-334` 无运行期 `entry->instance_klass() == old_klass` 校验） |
| 后续重定义误判父类变更（`HIERARCHY_CHANGED`） | **已实测** | JBR 21.0.8 & JBR 25.0.5 上对被污染的 `loaderA` 执行 `Child` 重定义抛 `UnsupportedOperationException: attempted to change superclass or interfaces` |
| 污染后卸载 `loaderB` 触发跨加载器 `SIGSEGV` | **已实测** | JBR 21.0.8 绕过前置门禁、`loaderB` 污染 `loaderA` 并被 GC 完全卸载后，访问 `loaderA` 字段反射触发 `SIGSEGV (si_addr=0x88)` 于 `MemberName.getFieldType -> SharedRuntime::generate_class_cast_message(Klass*, Klass*, Symbol*)+0x68`（`R1=0x0`）；开启默认 `CrossLoaderConflictGate` 后在 Stage A 前以 `REJECTED_CROSS_LOADER_CONFLICT` 拦截，卸载并新建 `loaderC` 全程无污染、无崩溃（`CM-X27`） |
| 并发 `System.gc()` 撞上 `VM_EnhancedRedefineClasses::doit_prologue()` | **已实测** | JBR 21.0.8 后台 15ms 频率 `System.gc()` 竞态下触发 `java.lang.InternalError`（`JVMTI_ERROR_INTERNAL`）及后续不完整回滚 `SIGSEGV`；接入 `HotSwapCircuitBreaker` 后首次 `InternalError` 即以 `FATAL_JVM_INTERNAL` 熔断全局热更新（`CM-X28`） |
| JBR 25 + `-XX:+UseCompactObjectHeaders` 旧类版本残留（关联 `JBR-10785`） | **已实测** | JBR 25.0.5 默认对象头下 `CM-X21`~`CM-X32` 12/12 通过；附加 `-XX:+UseCompactObjectHeaders` 运行 `:tests:adversarialHardeningProbe` 时，`CM-X21` Stage C 后 `Field.get` 立即抛出 `IllegalArgumentException: Can not get probe.hard.Pt21 field probe.hard.CounterItem21.point on probe.hard.CounterItem21` |
| 跨 Stage C 布局压缩复用外部已缓存 `Field` 句柄（`CM-X26`） | **已实测** | `CM-X26` 实测 `Shift26.p` 偏移由 Stage A `40` 压缩至 Stage C `12`，`MigrationReport.layoutShiftedAtStageC() == true`；既有测试中跨 Stage C 复用旧 `Field` 曾触发 `Runtime1::is_instance_of` `SIGSEGV` |

### 4.2 `CM-X21`~`CM-X32` 双版本实测读数

- JBR 21.0.8（默认对象头）：`CM-X21`~`CM-X32` **12/12 通过**，`final JVMTI taggedObjectCount == 0`，`HotSwapCircuitBreaker` 退出时复位清洁。
- JBR 25.0.5（默认对象头）：`CM-X21`~`CM-X32` **12/12 通过**，`final JVMTI taggedObjectCount == 0`。
- JBR 25.0.5（`-XX:+UseCompactObjectHeaders`）：`CM-X21` 复现 `JBR-10785` 形态异常（见 4.1）。
