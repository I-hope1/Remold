# R42 修复：覆盖不可证完整时不再下"无读者"结论

> **文档类型**：实测记录（只登记读数与判据；状态与残余风险见 [`docs/status.md`](../status.md) 风险 42）

## 1. 数量启发式的边界分析（先做，结论决定后面怎么写）

战役目标里点名的 `post.size() <= newBatchBytes.size()` 启发式**在本基线的代码里不存在**——
`RemovedMemberScanner.java` 唯一的数量比较是 `into.size() > MAX_READER_SCAN_CLASSES`（类文件上限，不是完整性判据）。
所以本批的处置是：**不引入**它，并把它为什么不能当完整性判据写死在这里，防止以后有人"顺手优化"。

边界分析（假设有人真的写成 `post.size() > batch.size() ⇒ 覆盖完整`）：

| 形态 | 数量关系 | 实际覆盖 | 数量法的结论 |
|:--|:--|:--|:--|
| 重复类 | `post` 里同一个内部名出现两次（不同根下同名 class） | 宇宙里有重复，缺的类照样缺 | 数量变大 → 误判"完整" |
| 遗漏类 | 批次 10 类，`post` 只有 6 个批次类 + 5 个外部读者 | 少 4 个批次类的判定 | 数量变大 → 误判"完整" |
| 额外类 | 根下枚举到大量无关 class | 与批次覆盖无关 | 数量变大 → 误判"完整" |
| 同数异集 | `post={A,B,C}`、`batch={A,B,D}`（`C` 无关、`D` 缺） | `D` 没参与判定 | 数量相等 → 误判"完整" |

**结论：数量相等（或更大）不构成集合身份，更不构成覆盖证明。** 本批用**集合差**替代：
`missingFromUniverse = removedClasses − post`、`unmappedWithRemovals = removedClasses − {有磁盘落点的类}`，
两者任一非空即"覆盖不可证"。数量只保留为日志里的观测量，不进入任何判据。

## 2. 三态定义：三个理由 → 几个状态

| 状态 | 含义 | 能支撑"无读者"吗 |
|:--|:--|:--|
| `SCANNED_WITH_READERS` | 扫过，且至少一条被删成员命中读者 | 不能（结论是"有读者"） |
| `SCANNED_NO_READERS` | 扫过，宇宙可证覆盖，且没有命中 | **能，且只有它能** |
| `NOT_SCANNED` | 没扫成 / 扫了但覆盖不可证 | 不能——**不得折叠为"无读者"** |

**三个理由共用一个状态**：`未扫描`（本批没有删除）、`扫描失败`（判定器抛错、缓存缺字节）、
`范围不可证完整`（根集为空 / 带被删成员的类没有磁盘落点 / 该类没进宇宙）。理由不同但**处置完全相同**：
拒绝本次热更或要求重启。理由本身打在 `[LAYOUT-READERS] coverage provable=…  reason=…` 日志里供排查区分；
把它们拆成三个状态只会让调用方多三处分支，处置却一样。

实现位置：
- 状态定义与派生：`core/src/remold/RemoldAgent.java` 的 `RemovedMemberScan.Coverage` 与 `coverage()`
  （`scanned` 保留为 `!= NOT_SCANNED` 的旧口径别名，既有调用方不动）。
- 写判定的人：`core/src/remold/RemovedMemberScanner.java` 的 `applyScanResult(..., coverageProvable)`——
  `coverageProvable == false` 时**只记录命中的读者、不置 `scanned`**。守卫失效的根因就在这里：
  `isConclusiveFor(owner)` 只问"这条引用是否归属于它"，根集为空时宇宙只剩批次类，必然 conclusive，
  于是 `scanned` 永远为 true。**改在写判定的地方，比在外面加分支难绕过**。

## 3. 根集构造三处

| # | 位置 | 原状 | 现在 |
|:--|:--|:--|:--|
| 1 | `DynamicRedefineExecutor:490` | 单条目 map（只覆盖自己输出根）；无落点时根本不调 `scan` | 不变；由"根集为空 ⇒ 不可证"兜住，对方根下的读者看不到时判 `NOT_SCANNED` |
| 2 | `BatchLayoutCoordinator:659` | 批次 map 只含有磁盘落点的类 | 不变；带被删成员却没落点 ⇒ `unmappedWithRemovals` 非空 ⇒ `NOT_SCANNED` |
| 3 | 整批无落点 | 根集为空仍被判"扫描完成" | `roots.isEmpty()` ⇒ `NOT_SCANNED` |

三处都选择**"宁可拒绝，不要猜"**：不去伪造根、不去扩大扫描范围，只把"看不全"如实报成看不全。

## 4. 先红后绿

| 阶段 | 读数 |
|:--|:--|
| 修前（把修复反向移除） | `R42CoverageFailClosedTest` 两个断言红：`scanned()` 为 true、"未扫描就拒绝"守卫不触发 |
| 修后 | 三个用例全绿：空根集 ⇒ `NOT_SCANNED` 且 `decideLayout` 返回 `REJECT`；可证覆盖 ⇒ `SCANNED_NO_READERS` 且 `WAIVE_NO_READERS`（**没有变成一律拒绝**） |

对照组（`provableCoverageStillAllowsTheNoReaderPath`）是为了证明修复**没有把拒绝面放大**：
可证覆盖 + 无读者时仍然放行。删字段走 `WAIVE_NO_READERS`；只删方法的形态走另一分支，由上面两个断言覆盖。

## 5. 变异（`battle_mutation`，paths 只填实现文件）

| 变异 | 预期失败 | 结果 |
|:--|:--|:--|
| **M-A** `coverageProvable` 恒为 true（守卫再次失效） | 两个 fail-closed 断言 | **killed**（`R42CoverageFailClosedTest:79` 与 `:70` 红） |
| **M-B** `NOT_SCANNED` 折叠为 `SCANNED_NO_READERS`（三态折叠） | 第三态断言 | **killed**（`:70` 红） |

一次 `revert` 策略的变异被**作废**：它连带删掉了测试引用的枚举，红是编译失败而非断言失败，属退化击杀
（`mut-20261204120638-1b96`）。

## 6. 本批没有做什么

- 没有扩大扫描范围（JDK / 第三方 jar 的读者仍在范围外，见 `docs/status.md`）。
- 没有新增根集构造的来源：宁可 `NOT_SCANNED` 拒绝，不猜。
- 没有改 `RemovedMemberReaders` 的六档语义（纯函数不变）。
