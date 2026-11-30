文档类型：实测记录

> 口径与实现状态以 [`docs/status.md`](../../../docs/status.md) 为唯一真相源；本文只登记本探针的读数、
> 实测协议与归因边界，不登记实现状态。

# T03 并发热更 / GC / 序列化对抗探针

业务线程在热更进行中持续读写、反射、遍历 `EnumMap`/`EnumSet`、分配对象并触发 GC、并发请求热更、以及
热更前后跨版本序列化/反序列化。所有断言只落在**业务终局**（字段值、引用同一性、迭代内容、反序列化读回
的值、`@OnReload` 真实回调次数），不使用"没抛异常"/日志/计数器作为通过判据。

探针驱动的是**产品同一条链路**（引擎由 `api/src` + `core/src` 现场编译，源码级同提交）：
`ClassDiffUtil.diff` → `InitFix.transform` →（需要补丁时）`StageASkeleton` 阶段 A →
真实 `Instrumentation.redefineClasses` → `InitFix.afterRedefine` → 阶段 C；并发请求场景走真实入口
`RemoldAgent.handleFileChange` + `RemoldAgent.triggerHotswap`（持 `HOTSWAP_LOCK`）。

## 运行

```bash
JBR_HOME=/opt/idea/jbr bash tests/adversarial/concurrency/run.sh   # 验收命令；缺产物时自动构建
SEED=12345 bash run.sh          # 复现某个 seed（也可 bash run.sh --seed 12345）
ONLY=rw-hotswap bash run.sh     # 单场景快速迭代
REBUILD=1 bash run.sh           # 强制重建引擎+夹具+探针
```

- `JBR_HOME` 必须是 JBR（`-XX:+AllowEnhancedClassRedefinition`）；`--version` 实测 `21.0.8+9-1163.69`。
- 一个场景一个 JVM；`run.sh` 负责判定表、负对照、以及 `rw-hotswap` 的双跑判据比较（C3 种子固定）。
- 每个场景有看门狗、`-XX:ErrorFile=b/logs/hs_err_%p.log`；崩溃/超时/`hs_err` 一律记为 `CRASH`，
  不参与通过率。**超时永远是 `CRASH`，不会被改判成 `PASS`/`UPSTREAM`。**
- 看门狗**按场景派生**，不是全局一个数字：
  - 普通场景 = `RUN_TIMEOUT`（默认 180s）；
  - `gc-storm` = `GC_STORM_BUDGET_MS/1000 + GC_STORM_HEADROOM_S`（默认 60s + 240s = **300s**）。
    推导：预算只在轮间检查，而单轮 `redefineClasses` **不可中断**，所以最坏会"超预算一轮"；余量必须
    覆盖"一台慢机上的一整轮"，而不是覆盖整个预算（那是预算自己的事）。240s 余量 = 默认预算的 4 倍，
    本机单轮实测约 0.15s（60 轮 / 8.8s），即余量能容忍单轮比本机慢 ~1600 倍；
  - `RUN_TIMEOUT` **显式设置时压过一切**（运维手动口）：此时 `gc-storm` 也用它，判定行会写
    `timeout after Ns; explicit RUN_TIMEOUT overrides the derived gc-storm watchdog`；
  - 启动时打印 `TIMEOUT POLICY: ...`，汇总行带 `gc_storm_watchdog=300s budget=60s`，超时判 `CRASH` 时
    的 DETAIL 直接引用真正生效的那个看门狗，事后能区分"真挂"与"这台机器太慢"。
- `gc-storm` 的"裸重定义"阶段按**墙钟预算**跑（默认 60s，`GC_STORM_BUDGET_MS=` 或
  `-Dcg.gcStormBudgetMs` 可调，另有 `-Dcg.gcStormMaxRounds`=60 的轮数上限），不再按固定 20 次：
  每轮是一次 VM 级 `redefineClasses`，慢 runner 上单轮就要数秒，固定次数会撞穿 180s 被判 `CRASH`
  （"不是证据"）。预算与 `RUN_TIMEOUT` 的经验关系：预算 ×3 ≈ `RUN_TIMEOUT`，因为预算只在轮间检查，
  最多再超一轮；预算内**一轮都没跑完**、或风暴没命中而 Remold 失败 → 判 `FAIL`（显式报出
  `rounds/budget/elapsed`），绝不静默 `PASS`。
- 判定与退出码：`PASS`=0、`REJECT`=3（拒绝已确认）、`HAZARD`=5（见下）、`UPSTREAM`=4（归因上游，仅
  `gc-storm`）、`FAIL`=1；任一 `FAIL`/`CRASH`/对照坏掉 → `run.sh` 退出 1。

### 超时留现场（看门狗触发时）

`run.sh` 自己看孩子进程（不再用裸 `timeout`），到点先取现场再杀：

1. `jcmd <pid> Thread.print`（不可用时退回 `kill -3`）把**完整线程栈**追加进该场景的日志
   （`b/logs/<scenario>-<control>.log`），并写 `########## THREAD DUMP (watchdog fired ...) ##########` 横幅；
2. 随后 `kill -9`，判定仍是 **`CRASH`**，DETAIL 追加 `stalled-in=<分类>`；
3. 分类只看 `main` 线程栈顶：`vm-redefine`（卡在 `Instrumentation.redefineClasses` 里）、
   `initfix-patch`、`probe-hotswap`（卡在探针自己的驱动/等待）、`probe-sleep`、`unknown`；同时把
   `OBS <scenario>.<control>.stalledIn = <分类>` 落进日志，汇总行也会显示 `stalledIn=`。

所以下次红的时候能一眼分开"VM 里卡住"与"探针在等一个永远不会来的信号"。
`bash tests/adversarial/concurrency/timeout-control.sh` 是这条路径的**对照实验**（故意让子进程卡住 +
`RUN_TIMEOUT=5`），断言：仍然 exit 1、行仍是 `no-trigger=CRASH`、`control_bad=1`、线程栈确实落盘。

### `gc-storm` 的 `no-trigger` 控制组必须是确定性短路径

历史故障（PR #106 连续两轮红）：`gc-storm` 的 `no-trigger` 控制组里**先起了 4 个 `while (!stop) System.gc()`
的风暴线程**，而 `stop` 只在（被跳过的）热更之后才置位，于是控制组在 GC 风暴把 VM 拖住时会一直坐在那里，
直到看门狗把它杀掉 → 汇总读作 `no-trigger=CRASH`。现在：

- `no-trigger` 控制组**不起风暴、不进入裸重定义阶段**，只做"建实例 + 跳过触发 + 断言谓词为假"→
  `red(ok)`，全程毫秒级（日志里 `OBS ...storm.bounded = false`、`raw.rounds = 0`）；
- 主场景的风暴线程**同时受 `stop` 与截止时间约束**（预算 + `cg.gcStormHeadroomS`，与外壳看门狗的
  派生口径一致），即使 `stop` 没被发布也不会活过看门狗；
- `joinAll` 仍是 30s 有界并在超时后 `fail`（带栈）。

### 汇总结论的计数器不能再被 subshell 吞掉

`check_controls` 以前用 `echo` 回传结果，调用方 `notes="$(check_controls ...)"`，于是里面每一处
`CONTROL_BAD=$((CONTROL_BAD+1))` 都发生在命令替换的子 shell 里、被丢弃 —— 实测过 `no-trigger=CRASH`
却同时打印 `control_bad=0` 的自相矛盾行。现在 `check_controls` 只写全局 `CONTROL_NOTES` /
`CONTROL_BAD_DELTA`，调用方负责累加；`timeout-control.sh` 断言 `control_bad=1` 守住这条。

### CI artifact

`.github/workflows/ci.yml` 的 `adversarial-logs` 现在同时收集各探针的日志目录：`build/logs`、
**`b/logs`、`b/runs`**（concurrency）、`results/logs`、`results/criteria`，以及 `results/*.tsv`、
`results/*.log`。此前只收 `build/logs`，而 concurrency 写的是 `b/`，等于这个场景从未上传过日志。

## 判定表（本机 2 核 aarch64 / JBR 21.0.8，seed=20261129 实测）

| 场景 | 驱动 | 终局断言 | 判定 |
|:--|:--|:--|:--|
| `rw-hotswap` | 1 写线程不停 `bump()`、1 读线程不停 `snapshot()`，中间做形状变更（新增字段）热更 | 不丢写（`seq == 基线 + 写次数`）、不撕裂（每次读到 `val == seq*2`）、新增字段只可能是 0/7、收敛后读到的就是新方法体 | PASS |
| `reflection` | 反射线程持续 `Method.invoke`/`Field.getInt`/`getDeclaredFields()`，期间热更 | 热更前拿到的 `Method` 句柄在热更后调用到**新方法体**；字段数与 `Field.getInt` 与业务值一致 | PASS |
| `enummaps` | 预填 `EnumMap`/`EnumSet` 后边遍历边热更枚举（常量集不变，仅方法体） | 无 `ConcurrentModificationException`、内容/顺序/identity 不变、收敛后是新 `label()` | PASS |
| `enum-append-reject` | 枚举**追加常量**过布局门 | 决策必须是 `REJECT`；旧宇宙完好（`values().length`、ordinal、`valueOf("C")` 仍 `IllegalArgumentException`） | REJECT |
| `gc-pressure` | 分配线程持续 `new byte[32KB]`，阶段 A 与补丁之间强制一次 `System.gc()` | 窗口内确有 GC 完成；引用同一性与数组内容存活；补丁仍落到存活实例；收敛后新方法体 | PASS |
| `gc-storm` | 4 线程 `System.gc()` 风暴 + 结构热更；先用**纯 `redefineClasses`**（不经 Remold）在**墙钟预算 60s** 内做同条件对照 | 终局要么完全未生效（v1）要么完全生效（v2+补丁），**绝不半完成**；Remold 失败但纯重定义同样失败时归因上游；预算内 0 轮 = 无对照 = `FAIL` | PASS / UPSTREAM / FAIL（0 轮或无对照失败） |
| `concurrent-trigger` | 8 线程同时走真实入口 `handleFileChange`+`triggerHotswap`（同一份变更） | 只真跑一轮（`@OnReload` 计数 == 1）、字段只补一次、`peakConcurrentHotswaps == 1`、重复请求幂等 | PASS |
| `serialization` | v1 实例序列化 → 热更到 v2（新增字段）→ 旧字节反序列化；另含 `readObject` 夹具 | 旧字段完好；普通夹具新字段是类型默认 **0**（构造器初值 7 不执行）；`readObject` 夹具新字段是 **42** | PASS |
| `serialization-old-ois` | 热更**前**创建并已读过对象的 `ObjectInputStream`，热更后继续读下一对象 | 旧字段完好；新字段若是 0/7 之外的**不确定值**则记 HAZARD | HAZARD（成因与归因见 [`docs/serialization/01-ph-x08-phase0-triage.md`](../../../docs/serialization/01-ph-x08-phase0-triage.md)：**流级**陈旧描述符 + 槽位搬移，裸 `redefineClasses` 路同样复现，不是 Remold） |
| `pause-protocol` | 2 万级活实例 + 进度线程测停顿；先用"注入 300ms 停顿"校准检测器 | 业务线程在整轮与阶段 A 窗口内都在推进、无 >2s 停顿、全部实例都被补丁 | PASS |

每个场景另跑两条负对照，全部通过才计入判定：`no-trigger`（去掉重定义/去排变更，终局断言必须变红）、
`irrelevant`（换同形态但无关的类热更，主判据必须仍为假、且诱饵类确实变了）。

本轮汇总：`pass=8 reject=1 hazard=1 upstream=0 fail=0 crash=0 control_bad=0`（10 场景，20 条负对照全绿，
`rw-hotswap` 同 seed 双跑判据一致）。

> 下表读数取自同一轮（10 场景全跑）；停顿/吞吐类数字多轮会浮动，只用于"是否停世界/是否 >2s"的定性判定。
> `gc-storm` 的 13/20 是另一轮风暴命中样本，不是同一轮数字。

## 实测读数（同轮）

| 读数 | 值 |
|:--|:--|
| `rw-hotswap` 读/写次数、撕裂数 | 422074 / 11092888 / **0** |
| `rw-hotswap` 收敛后 | `v2:11092890:22185780:7`、`tag=host-v2`；窗口内 v1/v2 前缀都观测到 |
| `reflection` 调用数、热更后旧句柄结果 | 287654；`v2:1:2:7`；`getDeclaredFields()=4` |
| `enummaps` 迭代次数 / 条目 / 收敛 `label()` | 478968 / 1436904 / `kind-v2`；无 CME |
| `enum-append-reject` 决策 | `REJECT`（`enum constant set changed: [+[C] -[]]`）；旧宇宙未变 |
| `gc-pressure` GC 次数（前→后）、窗口内 GC | 3 → 23，窗口内 1 次；引用同一性/内容存活；`v2:...:7` |
| `gc-storm`（风暴命中时，`GC_STORM_BUDGET_MS=60000` 默认预算） | 纯重定义 **60 轮 / 8.8s**（先撞轮数上限 60）：18 次成功、**42 次 `InternalError`**；Remold 同样失败但终局仍为 v1（未半完成）→ `UPSTREAM`（退出码 4） |
| `gc-storm`（预算生效档，`GC_STORM_BUDGET_MS=3000`） | 纯重定义 **20 轮 / 3.05s**（预算在轮间检查，超一轮），15 次 `InternalError` → 仍 `UPSTREAM` |
| `gc-storm`（反空转档，`GC_STORM_BUDGET_MS=1`） | 1 轮 / 0.19s、0 次 `InternalError`；Remold 侧失败但无对照可归因 → **`FAIL`**，`run.sh` 退出码 1（`rounds=1/1ms elapsed=187ms rawErrors=0` 写进判定行） |
| `concurrent-trigger` | `peak=1`、`reloads=1`、`applied=1`、`gen=gen-v2`；重复请求后仍 1 |
| `serialization` 旧流 / readObject / 旧 OIS | `b=0`（`rec-v2:1:n1:0`）/ `b=42` / `b=-367429638`（每次不同） |
| `pause-protocol` | 21129 实例、`twoPhase=true`、补丁 21129/21129、窗口内进度 12572、最大停顿 75ms（多轮 26~75ms）、校准 300ms |

## 实测到的停顿协议（不是假设）

- 形状变更（新增字段且存在活实例）走**两阶段**：阶段 A 只换骨架（形状），JVM 侧真实 `redefineClasses`
  后由 `InitFix.afterRedefine` 在阶段 A 与阶段 C 之间给存活实例补字段，最后阶段 C 提交终态字节码。
- **整轮不停世界**：进度线程在整轮里持续推进（`progressDuringRound` 百万级），阶段 A 窗口内也持续推进
  （`progressDuringWindow=12572`），说明补丁窗口是**可被业务线程穿过**的，不是 STW。
- 观测到的最大应用线程停顿 26~75ms（多轮；校准：注入 300ms 停顿 → 检测器报 300ms，证明检测器有效）；没有 >2s
  停顿，也没有死锁（读/写/迭代/反射线程都在 30s 内 join 成功）。
- **半完成状态未观测到**：读线程只看到 `v1:*` 或 `v2:*:7`；`added=0` 的 v2 观测数为 0——从业务视角，
  阶段 A 期间方法体仍是 v1，`v2` 串只会在补丁之后出现。`gc-storm` 里失败的那次终局是彻底未生效（v1）。
- 补丁覆盖率：21129/21129 个活实例都读到了 `:7`。

## 写死的口径（跨版本语义）

- **反射**：热更前取得的 `Method` 句柄在热更后**重派发到新方法体**（实测 `v2:1:2:7`），`Field` 同样按
  新布局读写；`getDeclaredFields()` 立刻看到新形状。
- **序列化**：旧流 + 新类 → 旧字段保留、新增字段为类型默认 `0`（序列化不走构造器）；类显式
  `readObject` 时由它赋值（实测 42）。`serialVersionUID` 相同、字段增减不触发
  `InvalidClassException`，但**旧 `ObjectInputStream`** 的类描述符是热更前的：继续读同一类的下一个对象
  时旧字段正确、新增字段是**不确定值**（两次实测 `-367467686` / `-367475843`）——这是 JDK 层行为，
  Remold 无法重写已存在的流，故单列为 `HAZARD`（退出码 5），并在 `serialization` 场景里做容错断言。
- **枚举**：仅方法体变更可热更；追加/删减常量必须拒绝（`<clinit>` 不会重跑，`$VALUES` 与消费者
  `$SwitchMap$`、活 `EnumMap`/`EnumSet` 都无法安全扩容）。
- **并发请求**：真实入口持 `HOTSWAP_LOCK`，8 线程同时请求只真跑一轮（`@OnReload` 一次），
  `peakConcurrentHotswaps` 恰为 1；同一文件第二次请求按指纹跳过（幂等）。

## 归因边界（上游 JBR vs Remold）

1. **`System.gc()` 风暴下的 `redefineClasses`**：4 线程紧循环 `System.gc()` 时，纯 `Instrumentation.
   redefineClasses`（不经 Remold）在**墙钟预算内**反复重定义同一个类，裸 `java.lang.InternalError` 命中率
   很高（本机默认预算下 60 轮命中 42 次）；同一 JVM 里 Remold 的两阶段也会失败，终局仍未半完成。→ 归因
   **上游 JBR**，`gc-storm` 判 `UPSTREAM`（退出码 4）；风暴没命中（预算内 0 次 error）而 Remold 也成功 = 
   `PASS`（这一次被容忍）；风暴没命中但 Remold 失败 = `FAIL`（无对照可归因）。预算大小只影响"给裸对照
   多少次机会"，不影响判定口径。
2. **绕过锁直接并发 `processChanges`**：探针早期版本这样做，JBR 直接 SIGSEGV
   （`ConstantPool::klass_ref_at_noresolve`，aarch64 JBR 21.0.8）。真实入口 `triggerHotswap` 先在
   `HOTSWAP_LOCK` 内取快照再进 `processChanges`，所以这不是产品路径；本次把它作为"入口契约"记录在案
   （`concurrent-trigger` 走真实入口后不再复现）。
3. **旧 `ObjectInputStream` 读到不确定的新字段值**：JDK 序列化持有热更前的类描述符，属 JDK 层；
   Remold 侧无法修复已创建的流。业务建议：热更后不跨轮复用 `OIS`，或给新增字段写 `readObject`。

## 防幻觉与局限

- 前置基线、终局断言、两种负对照齐备；`pause-protocol` 额外做**测量工具强弱对照**（校准 300ms）。
- **本批次 `require_mutation:false`**：批次只新增 `tests/adversarial/concurrency/` 下的独立探针、脚本与
  文档，不改产品实现，变异检查（改坏实现看测试变红）在本批次没有可施加对象；其"先红后绿"能力由
  `no-trigger` 负对照（去掉重定义断言必红）与 `run.sh` 的判定门槛代替，真实实现变更的变异检查由对应
  实现批次承担。
- 单机 2 核：各场景串行、单 JVM；`gc-storm` 的风暴命中是概率性的（同一 seed 可能 `PASS` 或
  `UPSTREAM`）；`FAIL` 只在"预算内 0 轮"或"风暴未命中而 Remold 失败"时出现，这两种都是**判定**而不是噪声。
  停顿/吞吐数字只用于"是否停世界/是否有 >2s 停顿"的定性判定，不作性能结论。
- 墙钟预算的代价：单轮 `redefineClasses` 不可中断，所以最坏情况会超预算一轮。看门狗因此按
  "预算 + 单轮余量"派生（`gc-storm` 默认 60s + 240s = 300s），慢 runner 上仍能落到自己的判定
  （`rounds/budget/elapsed` 可读），不会因为一台慢机反复产出假 `CRASH`。若某台 runner 单轮就要 >240s，
  说明它本身已不适合跑该场景——那时超时仍如实报 `CRASH`（DETAIL 里写着派生看门狗与预算），
  而不是靠加循环次数或软化判定去赌。
