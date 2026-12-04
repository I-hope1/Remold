# R42 读者扫描覆盖面读数 · `roots` / `post` / `mapped` / `scanned` / `unmapped`

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 42）
>
> 批次 R1，只加观测、**不改判定**。载体：`tests/adversarial/r42-reader-coverage`
> （`bash tests/adversarial/r42-reader-coverage/run.sh`，每个场景一个独立 JVM 子进程，读数落 `results/`）。
> 五读数由产品在 `core/src/remold/RemovedMemberScanner.java` 的 `emitCoverage(...)` 直接打印，
> **取自该次调用自己的运行时对象**（派生的根集、刚建好的 `post`、批次→文件映射），不从入参或预期值推算。

## 1. 五个读数的定义与取值来源

| 读数 | 定义 | 取值来源（运行时对象） |
|:--|:--|:--|
| `roots=N` | 本次扫描实际覆盖的根集合数量 | `projectClassRoots(classToPath)` 返回的 `Set<Path>` 本身 |
| `post=M` | 本次待检查的 post 类数量 | 扫描前刚组装完的 `post` map（批次新字节 + 已加载工程类内存字节 + 根下枚举到的 class 文件） |
| `mapped=K` | 实际有磁盘落点映射的类数量 | `batch ∩ {classToPath 中值为非 null 的键}`（**集合交**，不是算术） |
| `unmapped=U` | 没有磁盘落点映射的类数量 | `batch − mapped`（**集合差**） |
| `scanned=S` | 实际完成扫描的类数量 | 交给判定器的 `post` 集合大小；同时 `neverScanned = batch − post` 显式列出"连宇宙都没进"的批次类 |

日志族沿用 `[LAYOUT-READERS]`，形如：
`[LAYOUT-READERS] coverage stage=completed roots=1 post=3 mapped=1 unmapped=1 scanned=3 batch=2 rootsSet=[…] mappedClasses=[…] unmappedClasses=[…] neverScanned=[…]`。
`stage` 取 `roots-derived` / `post-built` / `completed` / `abort-uncached` / `abort-exception`，
中止路径也会留下一行，避免"没有读数"被读成"扫过了"。

## 2. 六场景读数表（含类名清单）

夹具固定：批次两类 `r42cov.Victim`（删 `gone()`）、`r42cov.Other`；读者 `r42cov.Reader` 以
`invokevirtual r42cov/Victim.gone()I` 调用被删方法，编译进根输出目录。

| 场景 | roots | post | mapped | unmapped | scanned | `unmappedClasses` | `neverScanned` | `Victim.readers` |
|:--|--:|--:|--:|--:|--:|:--|:--|:--|
| 单类有落点 | 1 | 3 | 2 | 0 | 3 | `[]` | `[]` | `[r42cov.Reader]`（**找到**） |
| 多类部分有落点 | 1 | 3 | 1 | 1 | 3 | `[r42cov.Other]` | `[]` | `[r42cov.Reader]`（根枚举到） |
| 整批无落点 | 0 | 2 | 0 | 2 | 2 | `[r42cov.Victim, r42cov.Other]` | `[]` | `[]`（**漏报**） |
| 根集为空（值为 null） | 0 | 2 | 0 | 2 | 2 | `[r42cov.Victim, r42cov.Other]` | `[]` | `[]`（**漏报**） |
| 读者在根外（内存加载） | 1 | 3 | 1 | 1 | 3 | `[r42cov.Other]` | `[]` | `[r42cov.Reader]`（磁盘枚举命中） |
| 根可读、单个类文件不可读 | 1 | 2 | 1 | 1 | 2 | `[r42cov.Other]` | `[]` | `[]`（**漏报，且无任何 warn**） |

**类名级差异（谁没被扫）**：

- `整批无落点` / `根集为空`：`post` 只含 `r42cov.Victim`、`r42cov.Other` 两个批次类，
  **`r42cov.Reader` 不在宇宙里**（`post` 里没有任何批次外类）。此时 `scanned=true`、`readers=[]`、
  日志仍打 `dangling=0` —— 这就是风险 42 的形态，读数是 `roots=0 / unmapped=2 / scanned=2`。
- `根可读、单个类文件不可读`：`roots=1` 且根枚举**成功**，但 `Reader.class` 读取失败被
  `collectClassFiles` 的 `catch (Throwable ignored)` 静默吞掉（源码注释称"缺失的类会在解析期表现为 UNKNOWN"），
  实测没有 warn、没有 inconclusive：`post=2`、`readers=[]`、`scanned=true`。**"扫描结果不完整"这一档因此是可构造且静默的。**
- `根不可读`（目录权限）行同样 `roots=1 post=2`，但根下类文件一个也没进 `post`，行为与上一条同形。

**未构造成功**：
- **扫描中途抛异常**（`stage=abort-*`）：两条中止路径（`uncached>0`、判定器抛异常）都只能在**真机 agent**
  里触发——前者需要"已加载但缓存无字节"的工程类，后者需要判定器内部异常。本载体是进程内直接驱动，二者均未构造出，
  故 `abort-uncached` / `abort-exception` 两行**本批无读数**，缺的是：一个装了真 agent 的宿主进程 +
  一条"读不到缓存字节"的构造手段（例如在 `CacheWarmingTransformer` 前抢跑）。

## 3. 两个生产调用点的实际覆盖

盘点（[`14-dangling0-inventory.md`](14-dangling0-inventory.md)）确认生产 `scan` 调用点只有两处：

| 调用点 | 传入映射 | 本批运行期读数 | 覆盖判定 |
|:--|:--|:--|:--|
| `core/src/remold/DynamicRedefineExecutor.java:490` | `Map.of(className, classFile)`（单条） | 单类场景：`roots=1 / mapped=1 / unmapped=0` | 根 = 该类自己的构建输出根；读者在别的输出根（其它模块 / jar）时 `unmapped` 不含它（它不是批次类），但**它不会被枚举进 `post`** ⇒ 与"根集空"同形漏报 |
| `core/src/remold/BatchLayoutCoordinator.java:659` | 批次 map（`BatchHotswapExecutor:172-208` 逐文件填，`:598`/`:635` 移除） | 整批无落点场景：`roots=0 / mapped=0 / unmapped=2` | 整批都没有磁盘落点时根集为空，日志与**成功扫描**逐字同形 |

**本批没有在真实批次管线里跑这两个调用点**——载体直接调 `scan`，`roots/mapped/unmapped` 是同一函数、
同一份映射语义下的读数，但**不是**"这两个调用点在一次真实热更里各是多少"的读数。缺的是：真 agent + 真批次
（`BatchHotswapExecutor` 全链）里取这两行的 `coverage` 日志。

## 4. `docs/status.md:114/115/117` 逐行核实

**来源**：batch-c 的只读核实（静态读码 + [`12-r42-reader-scope-investigation.md`](12-r42-reader-scope-investigation.md) §4 交叉核对）
+ R1 本批运行期读数补证。两个维度**分开给**：

- **「不吃根集」= 该证据免疫风险 42**（它的数字不会被根集为空污染）；
- **「能证覆盖完整」= 该证据有能力说明读者宇宙没有遗漏**。

**四条证据装配全部免疫，但没有一条有能力。** 二者方向相反，不能合并成"证据没问题"。

| status 行 | 是否吃根集 | 判定 |
|:--|:--|:--|
| **114** 具名类与用户显式字段布局门 | ①"批次外读者为空"判据**受影响**；②"扫描未完成时一律拒绝"的守卫**失效**——`applyScanResult` 只要 `isConclusiveFor(owner)` 就置 `scanned=true`，根集为空时宇宙只剩批次类，**必然 conclusive**；所引 §13 是 `P05Probe` M7，不走门、不调 `scan` | **整行受影响** |
| **115** 删除成员的批次外读者分析 | **纯函数/六档语义不受影响**；**"接线/扫描范围/成本 25ms"受影响**（范围正是 `roots` 决定；25ms 是合成语料纯函数成本，不能当生产范围成本）。另：该行把静态字段实测归给 M7/M8，**实际是 M9**（`docs/initfix/07-p05-probe-results.md:843`）——只记录，不改 status（第二批统一改） | **分段判定** |
| **117** 重定义层三态存活判定与静态字段门 | **纯函数语义不受影响**；**"扫描未完成时只能拒绝"在根集为空这一形态下不生效**（与 114② 同源 = 风险 42 本体） | **语义不受影响、守卫受影响** |

**R1 运行期补证**：本批把"根集为空 ⇒ 后续以 `WAIVE_NO_READERS` 放行"这一**代码路径推断**变成了读数的一半——
`roots=0 / unmapped=2 / scanned=2 / readers=[]`（§2 表第三、四行），说明此时"没有读者"是真空宇宙的产物。
**但 `decideLayout` 实际返回 `WAIVE` 那一步仍未取到读数**（见下面实验缺口 1）。

**batch-c 列的三个实验缺口与本批状态**：

| # | 缺口 | 本批状态 |
|:--|:--|:--|
| 1 | 根集两形态正反对照，断言 `decideLayout` 前者 `REJECT`、后者 `WAIVE`（全仓 0 个用例） | **未做**：缺 `decideLayout` 的 `livenessSupplier` / `SuperclassDriftGate.DriftDecision` 夹具（本批只驱动到 `scan`，没接 `decideLayout`） |
| 2 | `applyRedefineLayoutGate` 端到端（全仓零测试调用者，只有 `BatchHotswapExecutor:680 → BatchLayoutCoordinator` 生产接线） | **未做**：需要真 agent + 真批次，超出本批"进程内直接驱动"的形态 |
| 3 | 根集构造直测（`projectClassRoots:378-387` 无任何测试；`isProjectClass` 的 `roots.isEmpty() → false` 是机制根） | **部分**：本批用 `roots=0` 与 `roots=1` 两形态给出了读数与类名清单，但**没有**对 `projectClassRoots` 本身做单元级断言 |

## 5. 本批没有改判定（自我声明）

- 相对批次基线 `3cdcd10`，`core/src` 的改动全部是 `emitCoverage(...)` 的调用与它的定义；**唯一一处替换行**
  是把手写类名转换 `internal.replace('/', '.')` 改成 `Names.external(internal)`——集成分支的
  `NameConversionGuardTest.newConversionsMustGoThroughNames` 要求所有类名转换走 `remold.util.Names`，
  这属于等价纯字符串转换改走正规路径，**不是判定改动**（守卫本身拦下过一次，过程见战报）。
  除这一行外没有删除行。
- `emitCoverage` 只读它收到的集合、只调 `info(...)`，**返回值、分支、`scanned()` 语义一律未动**；
  三条中止路径的 `return` 值（`Map.of()` / `out`）保持原样。
- 加观测前后同一序列的判定输出逐字相同：判定相关行（`scanned`/`readers`/`dangling`）在 7 个场景日志里
  与本批之前的载体（`r42-reader-scope`）同形；`git diff --stat -- core/src` 见证据 `ev-…`。
- 日志一律英文；`./gradlew :tests:verifyLogLanguage` 与两条 doc 守卫均真实跑过（退出码见批次汇报）。
