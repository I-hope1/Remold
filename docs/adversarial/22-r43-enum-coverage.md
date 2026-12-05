# R43 枚举完整性：类根没走完时不能宣布"没有读者"

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 43）
>
> 战役 battle-20261205010707-ee62（N1）。改动面：`core/src/remold/RemovedMemberScanner.java`（`collectClassFiles`
> 改 `Files.walkFileTree` 并登记完整性、可证性判据加第四条理由、`coverage` 行加 `walkComplete`）、
> `tests/src/remold/R43EnumCoverageFailClosedTest.java` + `R43EnumCoverageWalkTest.java` + `R43Fixtures.java`（新增）、
> `tests/adversarial/r42-reader-coverage/real-jbr.sh`（`unreadable-subtree` 行由"观察行"改为"声明行"）。
>
> 复现：`./gradlew :tests:test --tests '*R43*' --console=plain`；`JBR_HOME=/opt/idea/jbr bash
> tests/adversarial/r42-reader-coverage/real-jbr.sh`（退出码 0 = 每一行与声明一致）。

## 1. 缺陷形状与红基线（未修复）

`collectClassFiles` 原先用 `Files.walk` 把每个工程根下的 class 灌进读者宇宙：外层
`catch (Throwable t) { warn(...) }`、单文件 `readAllBytes` 另有一层 `catch (Throwable ignored)`。
两处都只留一行警告，**不参与可证性判据**。于是"少了一棵子树"与"这棵树本来就没有读者"在结果集上完全同形。

未修复前，两条互不依赖的读数：

| 读数来源 | 场景 | 修复前读数 |
|:--|:--|:--|
| `R43EnumCoverageFailClosedTest.unenumerableSubtreeCannotSupportANoReaderVerdict` | 类根下一个子目录 `chmod 000`，批次类是被删字段的 `r43e.Victim` | 红：`AssertionFailedError`（`expected: <false> but was: <true>`，即 `scan.scanned()` 为真） |
| `real-jbr.sh` 的 `unreadable-subtree` 行（真 agent + 真 `Instrumentation`，独立子进程） | 同一形状 | `verdict=WAIVE_NO_READERS`、`scanned=true`、`readers=[]`、`post=1`、`coverage provable=true` |

红基线的口径要特别说明：**行为类只依赖既有产品 API**（`scan` + `decideLayout`），所以它在未修复实现上能编译、并且在断言处真红；
walk 记账的断言需要新 API，编译不过，因此拆到 `R43EnumCoverageWalkTest`、不参与红基线（把它留在同一个类里，红基线就只是
`javac` 报 `cannot find symbol` 的假红）。

`post=1` 是这条缺陷最刺眼的读数：读者宇宙里只剩批次类自己，而"读者为空"因此在**结构上必然成立**
——`isConclusiveFor` 在宇宙只含批次类时恒真，这就是风险 42 的同一个病在文件系统枚举层复现。

## 2. 判据改法

1. **枚举完整性单独记账**（`ClassFileWalk`）：三类失败源各记一条，失败登记之后仍继续访问兄弟节点
   （一处坏树不该掩盖别处的读数）。
2. **`walkComplete` 是一个显式布尔**，不靠"结果集是否为空"推断：中断的遍历与"枚举完但为空"只能靠它分开。
3. **可证性判据加第四条理由**，与既有三条并列（顺序即优先级，新理由排最后，不掩盖更具体的读数）：

```
instrumentation is not installed, so the loaded classes that may carry readers cannot be enumerated
no project class root was derived, so out-of-batch readers could not be enumerated
batch classes with removed members have no file on disk (...), so the roots their readers live in are unknown
batch classes with removed members are missing from the reader universe (...)
the class file walk over the project roots did not complete (<failures>), so readers under those roots were not all enumerated
```

第四条成立 → `coverageProvable=false` → `applyScanResult(..., false)` → `NOT_SCANNED` → 走
`LayoutDecisionEngine` 既有的"`REMOVED_FIELD` && `!scan.scanned()`"与"删过方法 && `!scan.scanned()`"拒绝分支。
**调用方没有新增分支**：判据落在产出 coverage 的那一处。

4. **读数落地**：`[LAYOUT-READERS] coverage provable=… walkComplete=… walkAborted=… walkFailures=[…]`，
   每条失败另有 `warn("[LAYOUT-READERS] reader walk incomplete: kind=… path=… detail=…")`（拒绝路径必须可见，
   不能只走受 `DEBUG` 门控的 `log(...)`）。

## 3. 三类失败源 → 读数 → 终局

| 失败源 | 可恢复性 | 读数（`kind=` 与附带字段） | 检测点 | 终局 |
|:--|:--|:--|:--|:--|
| **子类树不可枚举**（权限 / IO） | 通常持续存在，重试无意义，需重启或降级 | `kind=subtree-unreadable path=<绝对路径> detail=<异常>` | `visitFileFailed(dir, exc)` | `provable=false` → `NOT_SCANNED` → `REJECT` |
| **walk 被抛出打断** | 最危险：已枚举部分残缺，结果集看不出 | `kind=walk-aborted path=<根> detail=<异常>`、`walkAborted=true` | `walkFileTree` 外层 `catch (Throwable)` | 同上（且 `walkAborted` 与"走完但少了子树"分开记，读法不同） |
| **单文件读失败** | 局部可恢复：下一轮该文件可能可读 | `kind=file-unreadable path=<相对路径> detail=<异常>` | `visitFile` 内 `readAllBytes` 的 `catch` | 同上；**相对路径必带**，否则下一轮不知道该重试什么 |
| （附）类文件数到达上限 | 资源上限策略 | `kind=class-cap path=<根> detail=more than 20000 class files` | `preVisitDirectory` | 同"没看完"口径：`provable=false` |

三者处置一致（都是 fail-closed），但**理由文本互不相同**：`coverageReasonsStayApartFromEachOther` 断言
五条不可证理由各自唯一，且"根集为空"不被"walk 没走完"掩盖。

## 4. 修复后读数

| 读数 | 修复后 |
|:--|:--|
| `R43EnumCoverageFailClosedTest`（2 用例） | 全绿：子树不可枚举 → `NOT_SCANNED` + `REJECT`；**可证 + 无读者仍 `WAIVE_NO_READERS`** |
| `R43EnumCoverageWalkTest`（5 用例） | 全绿：`subtree-unreadable` 带路径、`file-unreadable` 带相对路径、`walk-aborted` 不靠结果集推断、干净根 `complete()=true`、五条理由互不相同且互不掩盖 |
| `real-jbr.sh` 的 `unreadable-subtree` | `REJECT`、`scanned=false`、`readers=[r42real.ReaderA]`、`post=2`、`coverage provable=false walkComplete=false walkAborted=false walkFailures=[kind=subtree-unreadable path=…/root/locked detail=java.nio.file.AccessDeniedException…]`，`reason=the class file walk … did not complete (…)` |
| `real-jbr.sh` 其余六行 | 与修复前逐列一致：`scanned-with-readers` REJECT/[ReaderA]、`scanned-no-readers` WAIVE_NO_READERS、`not-scanned-empty-roots` REJECT(roots=0)、`not-scanned-unmapped` REJECT(unmapped=1)、`decision-unscanned` REJECT、`no-removal` PASS（`R42-REAL-JBR OK`，退出码 0） |
| `run.sh --strict`（`Instrumentation` 桩） | 七行全 GREEN，`R42-COVERAGE OK`，退出码 0 |
| `:tests:verifyLogLanguage` | 0（新增日志全英文） |
| `R42CoverageFailClosedTest` / `R42CoverageGapTest` | 3 + 8 用例全绿，未改任何既有断言 |

`post` 从 1 变成 2 的原因值得记下：`walkFileTree` 在失败后继续访问兄弟节点，所以可读部分的 `ReaderA`
这次**进了宇宙**（`readers=[r42real.ReaderA]`），但覆盖不可证，`applyScanResult` 只记读者、**不置 `scanned`**。
终局从 `WAIVE_NO_READERS` 翻成 `REJECT`，靠的是 `walkComplete=false` 这个布尔，而不是"读者变少了"。

## 5. 变异检查

`battle_mutation`（`mut-20261205011939-de0a`，logic 三 trial，测试命令
`./gradlew :tests:test --tests '*R43*' --console=plain`，基线 exit 0）：

| trial | 变异点 | 击杀 | 变红的断言 |
|:--|:--|:--|:--|
| 1 | `coverageReason` 的 `if (!walk.complete())` → `if (false && …)` | KILLED | `unenumerableSubtreeCannotSupportANoReaderVerdict`（行为类）、`coverageReasonsStayApartFromEachOther` |
| 2 | `visitFile` 的 `walk.fileUnreadable(rel, …)` → `if (false) …` | KILLED | `singleUnreadableFileIsNamedByRelativePath` |
| 3 | 外层 `walk.walkAborted(root, t)` → `if (false) …` | KILLED | `abortedWalkIsNotInferredFromAnEmptyResultSet` |

## 6. 反向对照：拒绝面没有放大

- **可证覆盖 + 无读者**：`scanned-no-readers` 仍是 `WAIVE_NO_READERS`（单测与真机两条都在）；
- **根集为空 / 无磁盘落点**：理由仍是各自的文本（`coverageReasonsStayApartFromEachOther`），
  终局仍是既有的 `REJECT`（`not-scanned-empty-roots` / `not-scanned-unmapped` 与修复前一致）；
- **没有删除成员的批次**：`no-removal` 仍是 `PASS`（扫描根本没进判定）。

## 7. 边界

- **类文件数上限（20000）现在也计入"没看完"**：到达上限的扫描从"warn 后继续用残缺宇宙判定"变成
  `provable=false`。这是本批唯一一处*行为收紧*超出三类失败源的地方，依据是同一条原则
  （没看完 ≠ 没有读者）；大型工程若真的超过 2 万个 class，字段/方法删除会稳定落到 `REJECT`，需要重启全量判定。
- `visitFileFailed` 里用 `Files.isDirectory(p)` 区分"子树"与"单文件"：当**父目录本身不可遍历**时这个探测
  只能返回 `false`，此时一个目录会被记成 `file-unreadable`。两种 kind 的处置一致，只有归因粒度的差别。
- `walk-aborted` 的端到端触发需要一个真正逃出 visitor 的异常；单测通过"`containsKey` 抛异常的自定义 map"
  注入（不改产品开测试后门）。真机侧只覆盖到 `subtree-unreadable`。
- 单测里的 `chmod 000` 需要 POSIX 权限位真正生效（非 root）；测试在前置检查里显式失败并说明原因，
  不会静默跳过。
- **旧边界的更正**：风险 43 原先登记"本用户下 `chmod 000` 构造不出该失败"，与实测相反——本用户下
  `Files.newDirectoryStream` 与真机 `visitFileFailed` 都拿到了 `AccessDeniedException`（本文 §4 的 detail 即证）。
- **红基线流程会留下陈旧 jar**：把 core 实现换回基线跑 `:tests:test` 时，Gradle 重建的是 `core/build/classes`，
  shadowJar **不会**跟着重建；此时直接跑真机载体，量到的仍是旧产品（本轮实测：`real-jbr.sh` 退出码 1，
  `unreadable-subtree` 回到 `WAIVE_NO_READERS`/`post=1`）。红基线之后必须先 `./gradlew :core:shadowJar`
  再跑载体，并用 `artefacts: … stamp.sources.fingerprint=` 与当前树核对。
- 只在 JBR 21.0.8 上复跑；JBR 17/25 与 DCEVM/TravaJDK 11 未回归。本批只改读者扫描的枚举与可证性，
  未改 `LayoutDecisionEngine` 的动作表，也未改 `RemovedMemberReaders` 的解析判据。
