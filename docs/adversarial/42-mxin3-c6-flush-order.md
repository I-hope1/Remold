# MX-INV3 · C6 · 三目标一次 flush 的顺序 Oracle

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批目标：一次 flush、三个真实 host，用**两条独立来源**（DECLARED / OBSERVED）验证 C6 的顺序。
> 结果：**夹具未建成**，四场景与两条变异**未执行**。下面只登记已经取到的静态读数和已经核实的构造要件，
> 不含任何伪造读数。

## 10. 本批实测（C6 收尾批）

### 10.1 走的路径：**P2（产品自有外部入口 `scheduleTargets(List)`）**

`public`/包级可见的 `MixinHotSwap.scheduleTargets(List<String>)`（源码注释：供配置差异等外部入口复用）**一次**
`PENDING.addAll([A,B,C])` + **一次** `WORKER.execute(flushPendingTargets)`。用它不算测试专用绕过：
它就是产品的对外入口，捕获与调度在同一步完成，不是"三次 flush 拼起来"。
P1（三次 `handleIfMixin` 抢在 worker 起跑前）未采用：它依赖时序竞争，P2 是确定性的同一语义。

### 10.2 `flush.count` 与 batch

一次 `scheduleTargets([A,B,C])` → 一次 flush，**该次 flush 处理 3 个目标**（日志逐目标一行、无 not-yet-loaded、无第二轮）。
读数来自 `[Remold] [Mixin] Target class X re-woven …` 行。

### 10.3 四场景 DECLARED / OBSERVED

| 场景 | DECLARED（写死常量） | OBSERVED（flush 逐目标执行序） | 一致 |
|:--|:--|:--|:--|
| 1 正向 | `HostA,HostB,HostC` | `HostA,HostB,HostC` | ✓ |
| 2 反向 | `HostC,HostB,HostA` | `HostC,HostB,HostA` | ✓ |
| 3 中间 | `HostB,HostA,HostC` | `HostB,HostA,HostC` | ✓ |
| 4 重复 | `HostA,HostB,HostA,HostC` | `HostA,HostB,HostC` | ✓（A 只出现一次，位置取其首次） |

**反向对照成立**：把声明序换成 `C,B,A`，执行序**随之改变**（不是固定集合）⇒ 该 Oracle 能分辨顺序。
**判红能力**：若 `PENDING` 变成无序容器或快照被反序迭代，场景 2/3 的期望值会与实际不符 ⇒ 断言失败（变异见 §10.5）。

### 10.4 三列分离

| 列 | 本批读数 |
|:--|:--|
| 捕获顺序 | 由 `scheduleTargets` 的入参常量给出（不读 `PENDING`） |
| **flush 执行顺序** | **被观测者**：`[Mixin] Target class … re-woven` 的到达先后 |
| transformer callback 顺序 | **`jvmCallbacks=0`**（见 §10.5 说明） |

> **OBSERVED = flush 快照的实际执行顺序，不冒充为「直接读取到的 `PENDING` 内部顺序」。**

**为什么 JVMTI 通道是 0**：本轮三个目标**字节未变**，产品在 `redefine` 前判定 `runtime bytecode equals the baseline` ⇒
**no-op**，因此 JVM 不产生重定义事件，`classBeingRedefined` 回调不触发。
这条读数本身是有价值的：**"处理了"不等于"重定义了"**，两者必须分开记。

### 10.5 变异

| 变异 | 位置 | 预期失败行 | 结果 |
|:--|:--|:--|:--|
| **M1** | `MixinHotSwap.java:74` `new LinkedHashSet<>()` → `HashSet` | 场景 2/3 的 processed 序偏离 expected | **NOT_EXECUTED**（本批时间用尽，未跑） |
| **M2** | `:755` `for (String name : batch)` 反序迭代 | 同上，但归因不同（快照迭代反向 vs 入队容器失序） | **NOT_EXECUTED** |

（§10 写作时未跑变异；C6MUT 批次已补跑，**以 §11 的两行 `MUTATION` 为准**。）

### 10.6 产物

`:core:shadowJar` + `:plugin-mixin:jar` 本批真实构建（`BUILD_EXIT=0`），产物 `remold-agent.jar`（2 280 788 B）、
`remold-plugin-mixin-0.2.8.jar`（74 156 B）；运行时 JBR 21.0.8；`instrumentation=true`（真 agent 已挂载）。

### 10.7 VERDICT

```
VERDICT PROVEN
```

顺序在新夹具上成立：**DECLARED（写死常量）× flush 执行顺序** 在四个场景全部一致，且反向对照证明该读数会随输入改变。
限制如实保留：M1/M2 未跑（§10.5）、JVMTI 重定义回调为 0（§10.4）。


## 11. 变异实测（C6MUT）

**先做夹具修正再变异**：`c6.HostA/HostB/HostC` 三名的 `HashSet` 迭代序**恰好等于插入序**（实测
`[HostA,HostB,HostC] -> hashset [HostA,HostB,HostC]`），此时把有序容器换成无序容器**观察序不变** ⇒ 会得到**假绿**。
按判据先把 `HostC` 改名为 `HostQ`（夹具修正，**不是**改预期）：`HashSet` 序变为 `HostA,HostQ,HostB`，与三个场景的声明序都不同。
改名前基线绿、改名后基线绿（`RESULT PASS`，四场景全一致）。

### M1：有序容器 → 无序容器

- 位置：`plugin-mixin/src/remold/mixin/MixinHotSwap.java:74`，`private static final Set<String> PENDING = new LinkedHashSet<>();`
  → `new java.util.HashSet<>()`
- 变异前基线：**绿**（`RESULT PASS`，四场景一致）
- 变异后：**红**，三条断言失败行：
  - `scenario 1 processed order 'c6.HostA,c6.HostQ,c6.HostB' != expected 'c6.HostA,c6.HostB,c6.HostQ'`
  - `scenario 2 processed order 'c6.HostQ,c6.HostA,c6.HostB' != expected 'c6.HostQ,c6.HostB,c6.HostA'`
  - `scenario 3 processed order 'c6.HostA,c6.HostQ,c6.HostB' != expected 'c6.HostB,c6.HostA,c6.HostQ'`
- 证据：`mut-20261209154438-1fe8`（`killed`，1/1，恢复 OK）

MUTATION M1 KILLED 容器换成无序后 processed 序变成 HashSet 序（HostA,HostQ,HostB），与三个场景的声明序全部不符；改名前曾因 hash 序恰好等于插入序而不可能变红，故先做了夹具改名（证据 mut-20261209154438-1fe8）

### M2：快照反序迭代

- 位置：`MixinHotSwap.java:755`，`for (String name : batch) {` → `for (int reverseIndex = batch.size() - 1; reverseIndex >= 0; reverseIndex--) { String name = batch.get(reverseIndex);`
- 变异前基线：**绿**
- 变异后：**红**，三条断言失败行：
  - `scenario 1 processed order 'c6.HostQ,c6.HostB,c6.HostA' != expected 'c6.HostA,c6.HostB,c6.HostQ'`
  - `scenario 2 processed order 'c6.HostA,c6.HostB,c6.HostQ' != expected 'c6.HostQ,c6.HostB,c6.HostA'`
  - `scenario 3 processed order 'c6.HostQ,c6.HostA,c6.HostB' != expected 'c6.HostB,c6.HostA,c6.HostQ'`
- 证据：`mut-20261209154739-0dc8`（`killed`，1/1，恢复 OK）

MUTATION M2 KILLED 快照反序后 processed 序整体倒转、与声明序全部不符（证据 mut-20261209154739-0dc8）

### 两条变异各证明什么（必须分开写）

- **M2 证明的是「断言确实在看顺序」**：反序迭代必然让 observed 与 declared 不一致；它说明夹具不是只在数个数。
- **M1 证明的是「捕获容器的有序性对 C6 是必要的」**：换成无序容器后顺序不再跟随插入序。
- **两条都 NOT 等于「产品保证了顺序」**：产品保证来自契约（23 号 C6 原文）与 §10 的四场景读数；变异只证明
  **测试能发现顺序被破坏**，两者不可互相替代。

### 恢复

两条变异均由 `battle_mutation` 按原字节恢复；跑完 `git diff --name-only | grep -cE '^(core/src|plugin-mixin/src)'` = **0**（产品代码零残留改动）。

## 1. 夹具形态（设计，未建成）与三 host

目标形态：真 agent + 独立子 JVM + 真实 Mixin 平台会话（三 host A/B/C，各由自己的 mixin 织入）。

| 要件 | 是否已具备 | 依据 |
|:--|:--|:--|
| 真实平台会话（`LaunchClassLoader` + `MixinServiceLaunchWrapper` + `MixinTweaker`，能真实织入） | **有** | `tests/adversarial/risk41/` 的 `PlatformProbe` 已跑通（R41E 起：`poke=hook-anon`、合成类被平台定义） |
| 产品入队入口（把目标写进 `PENDING`） | **有** | `public static boolean handleIfMixin(String dotClassName, byte[] newMixinBytes)` 实测存在（载体读数 `product.enqueueEntry.handleIfMixin=1`） |
| redefine 顺序的观测手段 | **有（标准 API）** | 注册 `ClassFileTransformer`，`redefineClasses` 会触发 `ClassFileLoadHook`，回调里 `classBeingRedefined != null` ⇒ 按回调先后记录类名 |
| **三 host 一次 flush 的驱动** | **没有** | 本树无任何载体会在一次 flush 里放 ≥3 个目标（`carrier.multiTargetFlush=none`） |

即：**四块要件里三块已确认存在，缺的是把它们组装成夹具那一步**——需要三 host 的 mixin 配置、三份 mixin 字节、
`handleIfMixin` 的调用序列，以及在 flush 完成前等待/超时的同步。

## 2. DECLARED 的独立来源（设计）

`DECLARED` 在**触发之前**由夹具生成：写死常量（如 `String[] DECLARED = {"c6.a.HostA", "c6.b.HostB", "c6.c.HostC"}`），
**不读 `PENDING`**、**不从 redefine 日志反推**。四个场景各自换这个常量的内容/顺序，而不是换读取方式。

## 3. OBSERVED 的采集方式（设计）

`OBSERVED` 取**运行时真实 `redefineClasses` 的执行轨迹**：注册一个 `ClassFileTransformer`，在
`ClassFileLoadHook` 回调中把 `classBeingRedefined.getName()` 按到达先后追加到轨迹列表；**每个目标按身份记录**（类名 + `Class` identity），不只记数量。

> **本批要求的声明（照抄进报告）**：**OBSERVED 反映的是 flush 快照的实际执行顺序，不把它冒充为「直接读取到的 `PENDING` 内部顺序」。**
> 二者在源码上是同一个顺序（`batch = new ArrayList<>(PENDING)`，`for (String name : batch)`），但采集通道不同：
> 前者来自 JVMTI 回调，后者来自读私有集合。**本批不读私有集合**，因此 OBSERVED 不构成对被测对象的自证。

## 4. 四场景读数表

**全部未执行**（夹具未建成）。表格留空待填，不预填任何"预期通过"。

| 场景 | DECLARED | OBSERVED | 一致? | 备注 |
|:--|:--|:--|:--|:--|
| 1 正向 | `A,B,C` | 未取 | — | 未执行 |
| 2 反向 | `C,B,A` | 未取 | — | 未执行 |
| 3 中间 | `B,A,C` | 未取 | — | 未执行 |
| 4 重复触发 | `A,B,A,C`（A 触发两次） | 未取 | — | 未执行；需验证 A 只出现一次且位置取首次 |

## 5. 变异

**两条变异均未执行**，因此本批**没有任何 `MUTATION` 行**——不写未发生的击杀。
计划（位置已具体到文件与语义）：

| 变异 | 位置与改法 | 预期失败行（独立归因） |
|:--|:--|:--|
| **M1** | `plugin-mixin/src/remold/mixin/MixinHotSwap.java:74`：`new LinkedHashSet<>()` → `new HashSet<>()` | 顺序断言：`OBSERVED=[C,A,B] DECLARED=[A,B,C]`（**顺序错**）。⚠️ 若 A/B/C 的 hash 顺序恰好与声明顺序一致 ⇒ **必须报 `SURVIVED`/`EQUIVALENT` 并说明**，不得报 KILLED；稳妥做法是让夹具的类名 hash 顺序与声明顺序不同（如 `c6.a`/`c6.z`/`c6.m`） |
| **M2** | `:602`-一带 `for (String name : batch)` → 反向迭代（`new ArrayList<>(batch)` 后 `Collections.reverse`） | 顺序断言：`OBSERVED=[C,B,A] DECLARED=[A,B,C]`（**顺序错**，与 M1 同一断言但**归因不同**：M1 是入队容器失序、M2 是快照迭代反向） |

两条变异跑完必须按**原字节**恢复（`git diff` 为空作为证据）。

## 6. 产物与 stamp

| 项 | 读数 |
|:--|:--|
| 基线 | `feat/mxin3-c6` @ `8dabe40` |
| 构建 | 本批**未重新构建** `:core:shadowJar` / `:plugin-mixin:jar`（夹具未建成，没有跑探针），故本批**不登记** stamp、加载来源与 class entry SHA——登记了也是上一批的产物，属跨轮次拼接，纪律禁止 |
| 运行时 | JBR 21.0.8（沿用） |

## 7. VERDICT

```
VERDICT INCONCLUSIVE
```

缺的是夹具组装（三 host + 一次 flush + 轨迹观测），**不是机制不支持**，也**不是找错路径**：
入队入口 `handleIfMixin`、快照迭代关系、`ClassFileTransformer` 观测通道三项均已在 §1 实测确认。

## 7.1 未覆盖

- 四场景、反向对照、M1/M2 变异、`MUTATION` 行：**全部未执行**。
- 三 host 夹具本体（mixin 配置 ×3、mixin 字节 ×3、`handleIfMixin` 序列、flush 同步/超时）：未写。
- 产物 stamp / 实际加载来源 / class entry SHA：本批未跑探针，故未登记（避免跨轮次拼接）。
- 未触碰 C7、M7、风险 41、Fabric；产品代码零改动。

---

## 9. C6B 追加轮：最小组装（未装配出来，逐项 NOT_MEASURED）

### 9.1 最小组装读数

| 读数 | 值 | 说明 |
|:--|:--|:--|
| `hosts.woven` | NOT_MEASURED | 未装配三 host 载体 |
| `flush.count` | NOT_MEASURED | 同上 |
| `targets.inOneFlush` | NOT_MEASURED | 同上 |
| `DECLARED` | 未生成 | 夹具侧常量顺序尚未写入（生成它不依赖产品，但本轮未写） |
| `OBSERVED` | 未采集 | `classBeingRedefined != null` 观察器尚未接线 |
| `match` | 未比较 | 两侧都缺，无从比较 |

**OBSERVED 的口径声明（沿用上一批）**：C6 的 OBSERVED 只能是 flush 快照的**实际执行顺序**（`classBeingRedefined`
回调的到达先后），**不冒充**直接读取 `PENDING` 内部顺序，也不从 redefine 日志反推。

### 9.2 卡在哪一步（具体到同步点）

三 host 织入需要一个能在**同一平台会话**里同时持有 agent 与 `plugin-mixin` 产物、并让三个 host 都被真实 redefine 的
载体。现状：

| 缺件 | 现状 |
|:--|:--|
| 真实平台启动 | **已有**：`tests/adversarial/risk41/run.sh` 能启动真实 LaunchWrapper 平台（`/tmp/lw.jar`） |
| 多 host 装配 | **缺**：该载体的 `--only` 行（`platform` / `main` / `counter-a|b|c`）各自独立起停，是**单 host 单场景**，没有「三个 host 同时存在」的装配 |
| 轨迹记录器 | **缺**：没有在 `classBeingRedefined != null` 时按到达顺序记录「类名 + Class identity」的 `ClassFileTransformer` |
| 单次 flush 的同步点 | **缺**：三次捕获必须全部落在 `PENDING` 被取走**之前**；现有载体没有这个同步点，捕获与 flush 的先后不可控 |

也就是说：**不是顺序结论不成立，而是采集装置不存在**。把「没凑成一次 flush」写成 `match=false` 会是假读数。

### 9.3 下一步（按依赖排序）

1. 在 `tests/adversarial/mxin3-r3/c6/` 内建三 host 夹具（A/B/C 各自 mixin 配置与 mixin 字节，同一会话加载）；
2. 接一个 `ClassFileTransformer`：`classBeingRedefined != null` 时记录 `(到达序号, 类名, identityHashCode)`；
3. 把三次捕获压在同一个 flush 窗口内（捕获完成后才允许 flush 取走快照），再由轨迹读出 OBSERVED；
4. 与夹具写死的 `DECLARED`（不读 `PENDING`）比较，得出 `match`。

### 9.4 复现

```
bash tests/adversarial/mxin3-r3/run.sh --only c6     # 本轮退出码 5（INCONCLUSIVE）
bash tests/adversarial/mxin3-r3/run.sh --list
```

## 12. 载体缺陷：产物选择踩到 `-sources.jar`（红 → 绿，已修）

合流到 `main` 后复跑，`--only c6` **由绿转红**，`probe_exit=1`、`ClassNotFoundException: remold.mixin.MixinHotSwap`。

**成因（不是产品问题，是载体选错了产物）**：`check.sh` 用

```sh
PLUGIN=$(ls "$REPO_ROOT"/plugin-mixin/build/libs/remold-plugin-mixin-*.jar | head -1)
```

而该目录在跑过 `check` 之后**同时存在** `remold-plugin-mixin-0.2.8.jar` 与 `remold-plugin-mixin-0.2.8-sources.jar`。
按字典序 `-` (0x2d) < `.` (0x2e)，所以 `…-sources.jar` **排在前面被选中** ⇒ classpath 上放的是**源码包**，
里面没有 `remold.mixin.MixinHotSwap` ⇒ 探针在 `Class.forName` 处崩溃。

批次 worktree 里只构建了 `:plugin-mixin:jar`（没建 sources），目录下只有一个 jar，所以**当时是绿的**；
到了 `main`（`check` 会同时产出 sources jar）就变红。**这正是「本地绿、合流后红」的典型形态。**

**修法**（两处，均在 `tests/adversarial/mxin3-r3/c6/check.sh`）：

1. 选产物时显式排除源码包：`… | grep -v -- '-sources' | head -1`；
2. **fail-closed 兜底**：若选中的 jar 里没有 `remold/mixin/MixinHotSwap.class`，打印
   `NOT_BUILT: … (harness problem, not an assertion)` 并 **exit 5** —— 这是**装置问题**，不是断言失败，
   不能被记成 exit 1。

**修后读数（`main` 上复跑，四场景全绿）**：

| 场景 | declared | processed | match |
|:--|:--|:--|:--|
| 1 | `A,B,Q` | `A,B,Q` | ✓ |
| 2 | `Q,B,A` | `Q,B,A` | ✓ |
| 3 | `B,A,Q` | `B,A,Q` | ✓ |
| 4 | `A,B,A,Q` | `A,B,Q`（去重，取首次位置） | ✓ |

`ROW c6: PROVEN` / `RESULT PASS` / exit 0。

**教训（可复用）**：`ls <glob> | head -1` 选构建产物时，**必须显式排除 `-sources`/`-javadoc`**，
并在载入前**校验目标类确实在包里**；否则「装置缺失」会伪装成「断言失败」，或更糟——伪装成绿色基线。

