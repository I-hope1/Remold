# mixin-capture 载体：新鲜度门从 mtime 启发式换成 build-stamp 判定

> **文档类型**：实测记录（只登记读数与判据；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 39、风险 40）
>
> 批次 S1。把 `tests/adversarial/mixin-capture` 的产物新鲜度门从 **mtime 启发式**换成
> **judge 运行中 JVM 实际加载产物自带的 build-stamp**（复用 `tests/src/AgentFreshness`，AF-X01 的那一套），
> 并给出三个**互不相同**的反向对照与原有变异的重跑读数。
>
> 载体命令：`bash tests/adversarial/mixin-capture/run.sh --strict`（判定）／`expect.sh`（已知态断言）／
> `gate-control.sh`（本批新增的反向对照）。诊断日志落 `results/logs/`，对照用产物落 `results/gate-control/`。

## 1. mtime 载体盘点（`tests/adversarial/*/run.sh`）

按"mtime 用来判**产品**是否可信"还是"只用来决定**何时重建**"分两类——只有前者才是本批要迁的判据。

| 载体 | mtime 用途 | 是否产品新鲜度判据 | 本批处置 |
|:--|:--|:--|:--|
| `mixin-capture/run.sh` | `core/src` vs agent jar；`plugin-mixin/src`／`tests/src` vs 各自 `.class` 哨兵 | **是**（前一条） | **已迁移**（§2）；后两条保留，见 §5 |
| `pending-lifecycle/run.sh:50` | `core/src` vs `$AGENT` | **是** | 未迁（本批范围外，登记 §5） |
| `r42-reader-coverage/run.sh:25` | `core/src` vs jar | **是** | 未迁（归 ①/S2，登记 §5） |
| `mixin-at/run.sh:35,61` | `plugin-mixin` 类 vs 源码（决定 rebuild）；自身 `src` vs 自身 `agent.jar` | **部分**（`agent.jar` 是它自建的探针产物，不是产品） | 未迁，登记 §5 |
| `anon-ambiguity`／`concurrency`／`initfix-cas`／`serialization-triage` | 自身 `src`/`build.sh` vs `$B/.built` | 否（只决定重建自己的探针） | 不需迁 |
| `agent-freshness/run.sh` | 产品缺失/源更新时触发重建 | 否（它是门本体，判定靠 stamp） | 不需迁 |

盘点结论：**判"产品可信"的 mtime 载体共三台**（`mixin-capture`、`pending-lifecycle`、`r42-reader-coverage`），
比派发时的"两台"多一台 `pending-lifecycle`——它同样拿 `core/src` 与 `$AGENT` 比 mtime 后决定是否拒判，
形态与本批迁掉的那段一致，只是没人把它算进来。本批只迁 `mixin-capture`，其余两台登记在 §5。

## 2. stamp 判定怎么接

判据**只有一处实现**：`tests/src/AgentFreshness`（先 `CodeSource` 定位产物，为 `null` 时退到唯一
`-javaagent:` 候选；stamp 条目从**同一产物**里读；三条轴 `product` / `build-output` / `sources`）。
本批没有另写第二套判据，只是把它的出口接进载体：

| 位置 | 做什么 | 为什么在这里 |
|:--|:--|:--|
| `src/MixinCaptureProbe.java` 的 `gate()` | 在**行 JVM 内**判自己加载的产物，打印 `gate.verdict` / `gate.reason` / `gate.via` 与逐轴 `gate.reading.*`；非 `FRESH` 直接 `exit 2` | 只有行 JVM 自己的 `CodeSource`/`-javaagent` 才是"这一行实际加载了什么"的运行期事实 |
| `run.sh` 的 pre-flight（`--gate-only`） | 用**同一套** `JAVA` 参数跑一次 `--gate-only`，产出 `artefacts: … stamp=FRESH via=…` 一行；非 0 即 `INV3B-INCONCLUSIVE` + `exit 3` | 让"本轮到底跑了谁的字节"在每轮开头就有一行读数，而不是等某一行红了再去猜 |
| `run.sh` 的行循环 | 每行仍独立判一次（`gate()` 在 `runRow()` 之前） | pre-flight 与行 JVM 的 classpath 可能不同（行 JVM 多一段 `$row`），判据必须跟着**加载方**走 |
| mtime（保留的两条） | 只决定**何时重建** `plugin-mixin` / `tests` 的 class 目录 | 这两处输出**不在** stamp 覆盖面内（stamp 覆盖 `api/src` + `core/src`），见 §5 |

三态落点与 `expect.sh` 对齐：`FRESH` → 继续判行；`STALE` → `INV3B-INCONCLUSIVE`（exit 3）；`INCONCLUSIVE`
（缺 stamp / 定位不到 / 多候选）→ 同样 exit 3。**没有任何一条路径把非 FRESH 当成 PASS 或 KILLED**：
`gate()` 的返回值只有 `0`（fresh）与 `2`，`1` 在语义上不存在——"产物判不了"不是行结论。

## 3. 三个反向对照（各自证明的事不同）

`bash tests/adversarial/mixin-capture/gate-control.sh` —— 每个对照都换掉**加载的那份产物**，grader 只看
"行 JVM 实际加载的 jar"：

| 对照 | 做法（只动副本，不碰仓库） | 读数 | 证明什么 |
|:--|:--|:--|:--|
| `fresh`（正对照） | 直接加载本轮 jar | `FRESH` / `rc 0` / reason `match` | 判据在正常树上不误杀（否则后面三个红说明不了任何事） |
| ① `stale-fingerprint` | 副本里把 `stamp.sources.fingerprint` 改成 `0…0` | `STALE` / `rc 2` / reason **`sources`** | **陈旧 JAR 被拒**：stamp 自述的源码树与本工作区不符 |
| ② `missing-stamp` | 副本里删掉 `META-INF/remold-build-stamp` | `INCONCLUSIVE` / `rc 2` / reason **`stamp-missing`** | **"没有 stamp"不等于"默认最新"**：它是不可判，不是通过 |
| ③ `different-product` | 副本里把 `stamp.class.remold/RemoldAgent.class.post` 改成 `0…0`，用**副本**作 `-javaagent`，**好 jar 原地不动地留在 `core/build/libs/remold-agent.jar`** | `STALE` / `rc 2` / reason **`product`** | **门读的是加载的那份产物，不是期望路径上的那份**：若它信任构建目录，这一行必然是 `FRESH` |

第三条是这批对照里唯一能把"读实际加载产物"与"读预期构建目录"分开的实验；只做①的话，无论门看的是哪条路径都会红，
证明不了定位正确。三条的 reason 互不相同（`sources` / `stamp-missing` / `product`），说明它们打到的是三条不同的轴，
不是同一个 if 的三种写法。

## 4. 原有变异重跑（旧 mtime 结论 vs 新门结论）

原始变异见 [`11-mx-inv3-capture-carrier.md`](11-mx-inv3-capture-carrier.md) §3（`plugin-mixin/src/remold/mixin/MixinHotSwap.java`）。
本批用 `battle_mutation` 原样重跑（`mut-20261204131254-dc36`），**oracle 修正为绿行**：

先说明一个方法学问题：旧记录写的是"killed（exit 1，`MIXIN-CAPTURE FAILED`）"，但本载体在裸 JVM 下
`reject-only` / `reject-then-legal` / `legal-baseline` 三行**本来就是 RED**（风险 41/42：拒绝面构造不出来），
`run.sh --strict` 的基线退出码**就是 1**。红上判红无法区分"还是老理由红"与"新理由红"，所以旧 kill 结论
**不可归因**。本批改用**绿行** `capture-lifecycle`（基线 exit 0，实测 `OK(matched)`）作 oracle。

| 变异 | 预期变红 | 新门下的实测 | 与旧结论比 |
|:--|:--|:--|:--|
| **M1 队列不排空**（去掉 `PENDING.clear()`） | 队列/去重相关断言 | **KILLED**（`capture-lifecycle` RED → `MISMATCH(UNMATCHED)`，exit 1） | 结论一致（旧：killed），但旧结论的 oracle 不可归因，本行是**新测** |
| **M2 同字节被重试**（`alreadyReloaded` 恒假） | "同一份字节不再 redefine" | **SURVIVED**（exit 0，行仍 GREEN） | 结论一致，且旧文档已诚实登记为弱测试：去重实际发生在更底层（`[DYNAMIC-REDEFINE] no-op: … equals the baseline`） |
| **M3 重复追加**（`batch.addAll(PENDING)`） | 旧文档记"delta=2" | **KILLED**，但变红的断言是 **`check.7`「the capture list is drained after the rounds」**，不是文档记的"delta=2"（`check.3` 那次仍 PASS） | 结论一致（killed），**归因需要更正**：击杀点不是"候选被重复 redefine"，而是"轮次结束后捕获列表没排空" |

每个 trial 的 `artefacts:` 行都打印 `stamp=FRESH via=javaagent`，且 jar sha 在三个 trial 中**保持不变
（`4c66eeff452ed411`）**——这正是 §5 那个边界的实测证据：变异在 `plugin-mixin` 里，**stamp 看不见它**。
所以这三次 trial 的"被测字节是新的"是由 **mtime 哨兵 + 构建触发**保证的，**不是** stamp 保证的。本批不把这三条
写成"stamp 已验证"。

## 5. 仍用 mtime 的载体与后续计划（**未覆盖边界**）

stamp 的覆盖面是 `api/src` + `core/src`（`stamp.sources.fingerprint` 与 `stamp.classes` 都只描述这些）。
以下仍然只能靠 mtime，不能声称被 stamp 覆盖：

| 位置 | 为什么 stamp 覆盖不到 | 后续 |
|:--|:--|:--|
| `plugin-mixin/build/classes/java/main` | 它是**独立的 class 目录**，不随 agent jar 打包；stamp 不描述它 | 需要把 `plugin-mixin/src` 纳入 stamp 源码指纹，或为插件产物单独写一份 stamp（改 `build.gradle` 与 `AgentFreshness`，本批不动） |
| `tests/build/classes/java/main` | 同上（探针自身的字节） | 同上；当前用 `.class` 哨兵比较，且 `agent-freshness` 已有同类做法可参考 |
| `pending-lifecycle/run.sh` | 仍是 `core/src` vs jar 的 mtime 判据 | 按本批同一形态迁到 `AgentFreshness`（风险 39 的剩余面） |
| `r42-reader-coverage/run.sh` | 同上 | 归 ①/S2 |
| `mixin-at/run.sh` | 它自建 `agent.jar`（探针产物），不是产品 | 若要判，应先让它加载真实产品 |

## 6. 本批没有改产品

`git diff --stat -- core/src api/src plugin-mixin/src` 为空。迁移只发生在载体脚本与探针（`tests/adversarial/mixin-capture/`），
判据实现复用 `tests/src/AgentFreshness`（未改动）。载体在裸 JVM 下的**已知红**状态（三行 RED，风险 41/42）与
本批无关，`expect.sh` 继续断言该状态而不是要求载体变绿。
