# MX-INV-3-R2 收尾：变异七档、M3 定档、C1–C8 矩阵与 dir stamp 缺陷

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 战役批次 N3，基线 `feat/mxin3-r2` @ `821d035`。本批只做三件事：把 M3 与"重复追加"两个变异的档位用
> **读数**定死、把 C1–C8 契约逐条对到证据（不追认）、修掉目录形态 stamp 的构建缺陷（§6）。
> 所有"通过"都以退出码 + 独立 Oracle 读数给出；**NOT_CONSTRUCTED / EQUIVALENT / SURVIVED 各档不合并**。

## 1. 产物指纹

| 产物 | 读数 |
|:--|:--|
| agent jar | `stamp.product.id=agent`、`stamp.git.sha=821d0352af7f9e827de5702b2afd590c4b0a522f`、`stamp.git.dirty=false`、**无 `stamp.built.at`**、13 行 |
| plugin jar | `stamp.product.id=plugin-mixin`、`stamp.product.entries.sha256=cf434e22a4cee4925c2e6e7f9e56c35a9181cee86e3cf57b3096a0b9a4bbdec4`、`stamp.classes.count=24`、**无 `built.at`** |
| 闸锚类 | `remold/mixin/MixinHotSwap.class` 条目字节 sha256 = `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c`；条目重算、stamp `.post`、门读数三方一致 |
| 目录形态 | `plugin-mixin/build/classes/java/main/META-INF/remold-build-stamp` 存在且 `stamp.form=dir`（**本批修复后才在任何构建路径下都成立**，见 §6） |

**跨 SHA 混引的规定**：N1 的指纹记于 `ebcb3ab496b6f0…`（[`28-mxin3-r2-baseline.md`](28-mxin3-r2-baseline.md)），本批在
`821d0352af7f…` 上复测得到**同一**锚类 sha 与**同一** entries 摘要，故 N1/28 的读数与当前结论可混引——
但每条证据仍在其条目后标注它出自哪个 SHA；其余来自 `23`/`24`/`25`（更早的实现，行号已漂移）的引用一律标
「历史实现，不可与当前结论混引」。

## 2. 变异矩阵（七档严格区分）

| # | 变异点 | Oracle | 退出码 | 判定 | 依据 |
|:--|:--|:--|:--|:--|:--|
| M1a | `flushPendingTargets` 去掉 `PENDING.clear()`（[`24`](24-mx-inv3-session-recovery.md)） | `capture-lifecycle`（每候选一次 redefine 计数账） | 1 | **KILLED** | `new.redefinitionsAfter-before ≠ 1` ⇒ 断言变红（N1 在 `ebcb3ab` 重跑，结论未变） |
| M1b | 同上变异 | `session-recovery` 单独作 Oracle | 0 | **SURVIVED-OBSERVABLE** | 同一变异在只跑恢复序列时不可观测：恢复路径的断言不数 redefine 次数（两层可观测性差异，不是弱测试的同一回事） |
| M3 | `MixinHotSwap:773-774` 短路 `clearBlocked`（把 `isBlocked` 判断去掉/恒假） | `capture-lifecycle` + `session-recovery` | 0 | **SURVIVED-STRUCTURAL-UNREACHABLE** | §3：被拒轮 `isBlocked(target)=false`、`GATE_REJECTED=0`，`BLOCKED` 从未写入 ⇒ 短路的是 no-op |
| DUP | 同一捕获点 `PENDING.addAll(targets)` 写两遍（`MixinHotSwap:358`） | `capture-lifecycle` | 0 | **EQUIVALENT**（两栏都实测，见 §4） | 变异后 `new.redefinitions=1`、`same.redefinitions=1`、`pending.after=[]/{}`、`handler@` 每次调用 1 次；锚类 sha `85579cc0→db87f530` 证明量到的是新产物 |
| BATCH | 同一变异族但打在"`batch` 翻倍"处（旧证据，[`25`](25-mx-inv3-mutations.md) 的 KILLED 行） | `capture-lifecycle` | 1 | **KILLED**（旧证据引用，未重跑） | 那是**不同位置**：`batch` 复制发生在本轮 drain 之后、直接影响 redefine 次数；本节 DUP 打在入队之前的集合语义上 |
| M2/M5/M6/M7 | 多目标混合批、伪造恢复等（N2 交付） | `tests/adversarial/mx-inv3-r2/run.sh` | 3 | **NOT_CONSTRUCTED** | N2 结论：合成类闸门 `MixinInnerClassHotSwap:562` 的前提 `:564` 要求 `live != null` ⇒ 裸 JVM 构造不出（与风险 41 同源）。**这是正确行为，不是失败**，本批未改动 `tests/adversarial/mx-inv3-r2/` |
| — | `run.sh --strict` 由 exit 1 变 exit 0 的成因 | — | 0 | **INCONCLUSIVE** | 历史状态（[`24`](24-mx-inv3-session-recovery.md) §6：三行 RED）与当前的 4 行 GREEN 之间跨了多个实现；**未**在修复前 commit 上重跑，故成因未取到（§7 风险） |

七档计数：KILLED 2（M1a、BATCH）、SURVIVED-OBSERVABLE 1（M1b）、SURVIVED-STRUCTURAL-UNREACHABLE 1（M3）、
EQUIVALENT 1（DUP）、NOT_CONSTRUCTED 4（M2/M5/M6/M7）、INCONCLUSIVE 1（`--strict` 成因）、NOT_EXECUTED 0。

## 3. M3 定档论证（SURVIVED-STRUCTURAL-UNREACHABLE）

**源码链**（`plugin-mixin/src/remold/mixin/MixinInnerClassHotSwap.java`）：

| 环节 | 行号 | 内容 |
|:--|:--|:--|
| 容器 | `:83` | `private static final Set<String> BLOCKED = ConcurrentHashMap.newKeySet();`（键是**宿主目标类**点分名） |
| 唯一写入点 | `:739` | `blockHost(hostDotName, ...)` → `BLOCKED.add(hostDotName)` |
| 写入者的调用者 | `:592 / :606 / :630 / :638 / :646 / :655` | 全部在 `redefineSyntheticSafely` **内部**的拒绝分支里 |
| 闸入口前提 | `:562` → `:564` | `if (inst == null || live == null || bytes == null) return false;`——`live == null` 时**直接返回，不写 BLOCKED** |
| 消费者 1 | `:287`、`:757` | 两处调用 `redefineSyntheticSafely` 的捕获路径 |
| 消费者 2 | `MixinHotSwap.java:773-774` | 每轮 flush 入口：`if (isBlocked(name)) clearBlocked(name);` ← **M3 变异的位置** |

**读数**（`reject-only` 行，本轮产物，`tests/adversarial/mixin-capture/results/logs/reject-only.log`）：

| 读数 | 值 | 含义 |
|:--|:--|:--|
| `reject.redefineDynamic` | `false` | 拒绝来自**具名类布局门**（`LAYOUT-READERS … dangling=1`），不是合成类闸门 |
| `reject.blocked.target` | **`false`** | 被拒轮之后 `MixinInnerClassHotSwap.isBlocked("mxat.app.Target")` 为假 |
| `reject.gateRejected` | **`0`** | 合成类闸门的 `GATE_REJECTED` 计数为 0 ⇒ `blockHost` 从未被执行 |
| `reject.redefinitionsBefore/After` | `1 / 1` | 被拒轮零 redefine（C5 的同一条读数） |

**结论**：N1 的载体（以及本轮的 `reject-only`）在拒绝时**从未写过 `BLOCKED`**——拒绝发生在具名类布局门，
而 `BLOCKED` 只能由合成类闸门写入，后者在裸 JVM 上因 `live == null`（`:564`）提前返回。因此
`MixinHotSwap:773-774` 的 `clearBlocked` 短路在**本载体的可观测域内是 no-op**：删掉它不改变任何行为。

**为什么不是 SURVIVED-OBSERVABLE**：后者要求"写过 BLOCKED、但行为读数没变"。反证是 `blocked.target=false` +
`gateRejected=0`——若写过，`isBlocked` 在其后的同一轮里应当为真（清除只发生在下一轮 flush 入口），且
`GATE_REJECTED` 至少为 1。两个读数都是零，说明写入路径根本没被走到，而不是走到了却没被观测。

**为什么不是 EQUIVALENT**：EQUIVALENT 指"两个实现可观测等价"，这里被短路的分支在当前载体里**根本不可达**，
它连"执行一次没效果"都谈不上；把它记成 EQUIVALENT 会让将来有人以为"这条清除逻辑已被证明多余"。

**边界**：该档位只对**具名类布局门**这条拒绝路径成立。合成类闸门拒绝时（需要真实 `live` 合成类）`BLOCKED`
会被写入、`clearBlocked` 就不是 no-op——那条路径在裸 JVM 上 NOT_CONSTRUCTED（§2 的 M2/M5/M6/M7 同源）。

## 4. 重复追加 = 两栏等价（内容 + 执行次数）

**容器语义**（内容等价的第一半，源码读数）：

| 容器 | 行号 | 类型 | 推论 |
|:--|:--|:--|:--|
| `PENDING` | `MixinHotSwap.java:74` | `Set<String> PENDING = new LinkedHashSet<>()` | 重复 `add`/`addAll` 不改变集合内容；保序 |
| `PENDING_INNER` | `:84` | `Map<String, Set<String>> = new LinkedHashMap<>()`，值域 `:507` `computeIfAbsent(...).addAll(...)` 也是 `LinkedHashSet` | 同上（每 Mixin 一组目标点分名） |
| 入队点 | `:358`（捕获路径）、`:537`（`scheduleTargets`） | `PENDING.addAll(targets)` | 同一批目标写两遍，集合内容相同 |
| 出队点 | `:711-720` | `batch = new ArrayList<>(PENDING); PENDING.clear();` | drain 出来的 `batch` 也相同 |

**两栏定档**：

| 栏 | 状态 | 依据 |
|:--|:--|:--|
| **内容等价** | **已证** | 集合语义（`LinkedHashSet`，上表行号）+ 变异后 `pending.after = []/{}`（队列照常排空，内容没有翻倍） |
| **执行次数等价** | **已证（实测）** | 变异"同一捕获点 `addAll` 两遍"后跑 `capture-lifecycle`：`new.redefinitionsBefore/After = 1/2`（新候选**恰好一次** redefine，与基线相同）、`same.redefinitionsBefore/After = 1/1`、`trace.second` 里 `handler@` 每次调用 **1** 次、`VERDICT=GREEN` |

**基线 vs 变异对照**（同一 Oracle，同一命令 `run.sh --only capture-lifecycle`）：

| 读数 | 基线（未变异） | 变异（重复 addAll） |
|:--|:--|:--|
| `same.redefinitionsBefore/After` | `1 / 1` | `1 / 1` |
| `new.redefinitionsBefore/After` | `1 / 2` ⇒ 差 **1** | `1 / 2` ⇒ 差 **1** |
| `pending.after` | `[]/{}` | `[]/{}` |
| `handler@` 每调用次数 | 1 | 1 |
| 锚类 sha256（前 24 位） | `85579cc08709f7f2afd55067` | `db87f5301fe4b687e9f76b3f` |
| 载体退出码 | 0 | 0 |

执行次数等价之所以**必须实测**：集合语义只能推出"drain 出来的 `batch` 内容相同"，推不出"每目标 redefine 一次"——
那取决于 drain 之后每轮怎么走（`flushPendingTargets` 对 `batch` 逐项 redefine，且 `WORKER.execute` 可能被多次调度）。
本轮的读数把这个空隙补上了。

**恢复**：变异后 `git checkout -- plugin-mixin/src/remold/mixin/MixinHotSwap.java`，`git diff -- plugin-mixin/src` 为 **0 行**，
重建后锚类 sha 回到 `85579cc08709f7f2…`。变异**没有**提交。

**与 BATCH 那处 KILLED 的区别**：旧证据（[`25`](25-mx-inv3-mutations.md)）打的是"`batch` 翻倍"——那在本轮 drain **之后**，
直接让同一目标被 redefine 两次，所以 KILLED；本节 DUP 打在**入队前**的集合语义上，被 `LinkedHashSet` 吸收，
所以 EQUIVALENT。两处不同位置，不可互推。

## 5. C1–C8 契约矩阵

原文定义摘自 [`23-mx-inv3-state-contract.md`](23-mx-inv3-state-contract.md) §C1–C8（下文"原文"列为摘要，定义未改写）。
证据状态列只回答"当前证据是否仍成立"，**不追认**。

| 契约 | 原文（摘要） | 当前证据 | 状态 |
|:--|:--|:--|:--|
| **C1** 队列排空 | 被拒轮结束后 `PENDING`/`PENDING_INNER` 为空，被拒目标不在队列等待自动重试 | `reject-only` 读数 `pending.after` 为空；结构上 `:711-720` 取走即清空（`821d0352`，当前实现） | **成立**（当前实现实测） |
| **C2** BLOCKED 置位/延后清除 | 被拒轮结束后 `BLOCKED(T)` 为真，清除只发生在下一轮 `:773-775` | 本轮 `isBlocked(T)=false`、`GATE_REJECTED=0`（§3 读数）：**具名类布局门**的拒绝不写 `BLOCKED`；写 `BLOCKED` 的合成类闸门在裸 JVM 不可构造（§2 的 NOT_CONSTRUCTED） | **INCONCLUSIVE**：缺"合成类闸门真实拒绝"这条路径。`reject-then-legal` 的 GREEN 证明的是**行为层**（同会话恢复），**不是** `BLOCKED` 置位/清除机制层，不能把前者写成整条 C2 成立 |
| **C3** 同签名不重复评估 | 同一候选签名在会话内不重新评估，重试被 `stays aborted` 抑制且计数不增 | 抑制逻辑 `:589-594` 位于 `redefineSyntheticSafely` 内 ⇒ 与 C2 同一前提；载体读数里 `stays aborted` 从未出现（`gateRejected=0`） | **INCONCLUSIVE**：缺合成类闸门拒绝路径；`capture-lifecycle` 的"同候选不重复 redefine"证明的是**产品层的候选去重**，不是这条签名账 |
| **C4** 换候选后自愈 | 换成不同候选后同会话内该目标必须成功 redefine，无需重启 | `reject-then-legal` 行 GREEN（拒绝 → 换合法候选 → 同会话恢复，`session.afterReject.service` 与恢复后的 service 相同）；`capture-lifecycle` 的 `new.redefinitions` 差 1 | **成立（具名类布局门层）**；`BLOCKED` 清除分支未执行（同 C2 的边界） |
| **C5** 零部分应用 | 被拒轮宿主与合成类都保持上一版 | `reject.redefinitionsBefore/After = 1/1`、`trace.afterReject` 与 `baseTrace` 相同且仍含 `v1-tag` | **成立** |
| **C6** 列表内容去重保序 | 列表内容 = 该轮受影响目标点分名，去重、按首次出现顺序 | 结构：`PENDING` 是 `LinkedHashSet`（`:74`）；行为：§4 的重复 `addAll` 变异后队列内容与执行次数都不变 | **成立（去重 + 顺序由容器保证）**；"按首次出现顺序"没有单独的**顺序读数**（只由容器语义保证），属**结构性成立、无独立行为 Oracle** |
| **C7** 捕获在 reload 成功后 | 捕获发生在 reload 成功之后，失败/被拒模板不进列表、不推进快照 | `reject-only`：被拒候选之后 `pending.after` 为空；`:347-357` 的 `recordMixinReport`/`LAST_RELOADED_BYTES.put` 在 `PENDING.addAll` **之前** | **部分成立**：拒绝后不进列表有读数；"不推进快照"没有独立 Oracle（未构造"reload 失败后快照未推进"的读数）⇒ 该半句 **INCONCLUSIVE** |
| **C8** 无基线要求重启 | 闸 4（无基线字节）拒绝后要求重启，不得静默降级为返回入参 | 代码在 `redefineSyntheticSafely` 的 `baselineMissingReason` 分支（`:645-646`）；前提同 `:564` 的 `live != null` | **INCONCLUSIVE**：与 M2/M5/M6/M7 同源，裸 JVM 构造不出（风险 41） |

**同源归并**：C2 / C3 / C8 的 INCONCLUSIVE 全部指向同一个阻断——**合成类闸门需要 `live != null`**（`:562/:564`），
裸 JVM 拿不到"已加载的合成内部类"，这与 `docs/status.md` 风险 41 是同一件事。C7 的 INCONCLUSIVE 是**另一个**
原因（缺快照推进的 Oracle），不要并到风险 41 名下。

## 6. dir stamp 构建缺陷：红 → 绿

**缺陷**：`writePluginDirStamp` 无 declared output 且只被 `jar` 依赖 ⇒ 不含 `jar` 的构建路径（例如载体启动时的
`:plugin-mixin:classes`，或 `compileJava --rerun` 之后）不会写目录形态 stamp ⇒ 门对目录形态产物判
`INCONCLUSIVE`（`stamp-missing`）⇒ 载体 refuse。

| 阶段 | 命令 | 读数 |
|:--|:--|:--|
| **红** | `./gradlew :plugin-mixin:classes` → `bash tests/adversarial/mixin-capture/run.sh --only reject-only` | 第一步 exit 0 但 `build/classes/java/main/META-INF/remold-build-stamp` **不存在**；第二步 **exit 3**，`INV3B-INCONCLUSIVE: loaded product is INCONCLUSIVE via javaagent/both (agent,plugin-mixin)` |
| **修复** | `plugin-mixin/build.gradle`：`tasks.named('classes') { dependsOn writePluginDirStamp }` | 让任何消费 classes 输出的路径都带上目录形态 stamp |
| **绿** | 同一条命令 | 第一步后 stamp 存在（`stamp.form=dir`）；第二步 **exit 0**，`artefacts: … stamp=FRESH via=javaagent/both` |
| **加固** | `:plugin-mixin:compileJava --rerun` → `:plugin-mixin:classes` | `writePluginDirStamp` 重跑（无 outputs ⇒ 永不过期），stamp 存在 |
| **不削弱门** | 篡改 jar + `:plugin-mixin:verifyPluginStamp -x jar` | **exit 1**：`stamp.product.entries.sha256 does not match the archive`、`stamp.class.remold/mixin/MixinHotSwap.class.post does not match the jar entry` |
| **不破坏接线** | `:plugin-mixin:check :plugin-mixin:assemble` | **exit 0**，输出含 `> Task :plugin-mixin:verifyPluginStamp` 与 `[stamp] OK … entries=cf434e22…` |

**为什么用依赖而不是 `outputs.file`**（偏离 BRIEF 的示例写法，理由如下）：把该文件声明为 `writePluginDirStamp`
的输出，等于在 `:plugin-mixin:compileJava` 的输出目录里声明第二个产出者，于是**每一个**读该目录的任务都要
额外声明依赖——实测中 `:tests:compileJava` 第一个失败：

> `A problem was found with the configuration of task ':tests:compileJava' … Task ':tests:compileJava' uses this
> output of task ':plugin-mixin:writePluginDirStamp' without declaring an explicit or implicit dependency.`

消费者数量无界（tests、各 plugin 模块、载体），逐条补边不可维护。因此改为**不声明 output + 显式 `classes` 依赖**：
无 output 的任务永不 up-to-date ⇒ 每次被调度都重写 stamp（正是"每构建一份 provenance"需要的语义），
而依赖保证它随 `classes` 一定被调度。**没有引入 cycle**：`classes → writePluginDirStamp → compileJava`。

## 7. 风险与剩余边界

- **M2/M5/M6/M7 的阻断根因**：合成类闸门 `:562` 的前提 `:564` 要求 `live != null`；裸 JVM 构造不出真实"已加载
  合成内部类"。与风险 41 同源，**不是**本批的可修项（要修得先让平台真正 `defineClass` 一个合成类）。
- **C2 / C3 / C8 因此 INCONCLUSIVE**（§5），不得用 `reject-then-legal` 的 GREEN 代替。
- **agent jar 不可字节复现**：同 HEAD 两次 `--rerun` 得 `0e852b3f…` / `f9dddad8…`（N1 实测）；插件 jar 可复现。
  本批的"锚类 sha"读数因此只对插件产物稳定，不得用于 agent 产物比对。
- **`run.sh --strict` 变绿的成因未取到**：历史值 exit 1（三行 RED）与当前 4 行 GREEN 之间跨了多个实现提交，
  本批未在修复前 commit 上重跑同一载体，故**只登记状态变化，不登记原因**。
- **JBR 17**：本批全部在 `/opt/idea/jbr` 21.0.8 上跑；JBR 17 未覆盖，**不得用 21 冒充 17**。
- **C6 的顺序**只有容器语义支撑，没有独立顺序读数；**C7 的快照推进**只有代码位置支撑，没有行为读数。
- **`tests/adversarial/mx-inv3-r2/run.sh`** 对 M2/M5/M6/M7 打印 NOT_CONSTRUCTED 并 exit 3 是**正确行为**，
  本批未改动该载体（写域外）。

## 8. 复现

```bash
./gradlew :core:shadowJar :plugin-mixin:jar      # 两个产物（插件另写目录形态 stamp）
bash tests/adversarial/mixin-capture/run.sh      # 四模式（双产物预检）
bash tests/adversarial/mixin-capture/run.sh --only reject-only        # M3 读数：isBlocked / gateRejected
bash tests/adversarial/mixin-capture/run.sh --only capture-lifecycle  # §4 的执行次数 Oracle
bash tests/adversarial/mx-inv3-r2/run.sh         # N2 载体：M2/M5/M6/M7 仍应 NOT_CONSTRUCTED（exit 3）
./gradlew :plugin-mixin:verifyPluginStamp        # 门自身（篡改 jar 时应 exit 1）
```

§4 的变异手法（**不要提交**）：

```
plugin-mixin/src/remold/mixin/MixinHotSwap.java:358
  PENDING.addAll(targets);            →  PENDING.addAll(targets);
                                         PENDING.addAll(targets); // N3 mutation
# 跑完立刻：git checkout -- plugin-mixin/src/remold/mixin/MixinHotSwap.java
```
