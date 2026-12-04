# 风险 42 影响面盘点 · `classToPath` 传递与 `dangling=0` 依赖

> **文档类型**：实测记录（只登记读数与清单；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 42）
>
> 只读盘点：本批**未修改** `core/src`、`plugin-mixin/src` 与任何载体代码（`git diff --stat -- core/src
> plugin-mixin/src` 为空）。所有行号取自 `feat/dangling-inventory@2868c03`。判定口径：`RemovedMemberScanner.scan`
> 的读者宇宙 = **已加载的工程类（内存字节）+ 由 `classToPath` 反推的构建输出根下枚举出的 class 文件**；
> 根集为空 ⇒ `isProjectClass` 恒 false ⇒ `post` 只剩批次类自己 ⇒ `dangling=0` 而 `scanned()` 仍为 `true`
> （风险 42 的漏报形态）。

## 1. 调用点清单

### 1.1 `RemovedMemberScanner.scan` 的生产调用点（共 2 处）

| # | 位置 | `classToPath` | 覆盖率判定 |
|:--|:--|:--|:--|
| P1 | `core/src/remold/DynamicRedefineExecutor.java:490` | **传**，但只有一条：`Map.of(className, classFile)` | **可能不足**：根集只含该类的构建输出根；读者在**其它输出根**（另一个模块、另一个 `classes/` 目录、jar）时枚举不到。`classFile == null` 时走不到 `scan`（`:482-490` 的 `scan` 初值是 `NOT_SCANNED`，属 fail-closed） |
| P2 | `core/src/remold/BatchLayoutCoordinator.java:659` | **传**，批次 map `classToPath` | **可能为空**：该 map 由 `BatchHotswapExecutor.java:172-208` 的 `ClassFileScan` 逐文件填入，条目在 `:598`、`:635` 被 `remove`；凡本批没有磁盘落点（织入/对齐生成的类、被 `remove` 的类）⇒ 该类的根不参与枚举，若整批都没落点则根集为空 = 风险 42 的漏报形态 |

`scan` 只有这两个生产调用点；`RemovedMemberScanner.java:78` 的二元重载只被下列测试与载体使用。

### 1.2 `decideLayout` 的调用点（消费扫描结果，共 2 处生产）

| # | 位置 | 传入的 scan | 说明 |
|:--|:--|:--|:--|
| D1 | `core/src/remold/DynamicRedefineExecutor.java:498` | 来自 P1 | 与 P1 同根集；`Set.of(className)` 作为本批集合 |
| D2 | `core/src/remold/BatchLayoutCoordinator.java:760` | 来自 P2 | 批次级；`LayoutDecisionEngine.hostNameOf` 逐宿主判 |

`LayoutDecisionEngine` 本身是纯函数（`RemovedMemberScan` 进、`LayoutDecision` 出），**不自行取根**：
它继承 P1/P2 给出的 scan，所以它的判据完备性与上表完全一致——这一点在清单里单列，避免以后有人以为
"换成 `LayoutDecisionEngine` 就安全了"。

### 1.3 测试与载体侧的调用点

| # | 位置 | `classToPath` | 用途 |
|:--|:--|:--|:--|
| T1 | `tests/src/remold/BatchHotpathOptimizationTest.java:839` | **空 map**（`Map.of()`） | 断言"无删除时零成本空表"，**不依赖** `dangling=0` 作接受结论 |
| T2 | `tests/src/remold/BatchHotpathOptimizationTest.java:844` | **空 map** | 同上（共享 cache 复用） |
| T3 | `tests/src/remold/BatchHotpathOptimizationTest.java:865` | **空 map** | 同上（diff 日志 cache） |
| T4 | `tests/adversarial/r42-reader-scope/src/remold/R42Probe.java:87` | **传**（两种根：空 / 含读者） | 正是为风险 42 造的对照载体；`roots-empty` 与 `roots-with-reader` 两行给出漏报/正常两条读数 |

`tests/src/remold/RemovedMemberScanIsolationTest.java:74/112/137/196` 走 `applyScanResult`、
`RedteamRuntimeBytecodeRegressionTest.java:258/267` 走 `removedMembers`——两者都**不经过** `scan`，不取根，
因此不在本清单的"未传 `classToPath`"口径内。

## 2. 依赖 `dangling=0` 的既有结论

| # | 结论所在 | 依赖形态 | 需要降级？ |
|:--|:--|:--|:--|
| C1 | [`docs/adversarial/10-mx-inv3-capture-contract.md`](10-mx-inv3-capture-contract.md) §2.1 表（删字段 / 改类型两行） | 把 `[LAYOUT-READERS] … dangling=0` 与 `[MIXIN-ALIGN] retained tombstone field(s)` 一起当作"门放行"的证据 | **需要标注**（在接受理由里注明"依赖 `dangling=0`，受风险 42 影响"）；结论本身（墓碑吸收）由 `[MIXIN-ALIGN]` 支撑，不因此翻转 |
| C2 | 同上 §2.2 表"R3 方法"行 | **直接**依赖：`scanned 1 class(es) … dangling=0` 就是"门没拒"的证据 | **需要标注**：该行结论（门放行 → 运行期 `NoSuchMethodError`）与风险 42 的漏报**同源**，不能用作"读者确实不存在"的证据 |
| C3 | [`docs/status.md`](../status.md) 风险 42 正文 | 记录该读数本身 | 不需要降级（它本来就是"漏报"的登记） |
| C4 | [`docs/status.md`](../status.md) 风险 41 的"R3 方法路径"一条 | 引 C2 的读数 | **需要标注**（同上） |
| C5 | `tests/adversarial/mixin-capture/README.md` 的"Measured blocker"段 | 引 C2 的读数 | **需要标注** |
| C6 | [`docs/adversarial/12-r42-reader-scope-investigation.md`](12-r42-reader-scope-investigation.md) | 这是漏报的**发现**本身 | 不需要降级 |

**已合并结论是否需要降级**：**不需要撤回任何结论**，但 **C1/C2/C4/C5 四条要在原处加一行"依赖 `dangling=0`，
受风险 42 影响"的标注**（本批只加标注，不改结论、不改实现）。

**未判定的部分**（缺什么）：`docs/status.md:114/115/117` 三行机制表说"删除的判据是批次外读者为空"，
其经验支撑来自 `docs/initfix/07-p05-probe-results.md` §13/§16 的 `P05Probe`/`ReaderScanProbe`。这两个探针是否
经过 `RemovedMemberScanner.scan`（即是否也吃根集）**未判定**——需要逐行读 §13.6 的装配代码；若它们只喂
`RemovedMemberReaders` 纯函数，则该三行不受风险 42 影响，反之要一并标注。

## 3. `plan.tsv` 的「未真机验证」标记

标记写在 `env` 列（`check.sh` 只校验列数与 `status` 枚举，`env` 不参与判定，因此加标记不会破坏解析）：

| 条目 | 理由 |
|:--|:--|
| `MX-X02` | 载体 `tests/adversarial/mixin-at` 在裸 JVM 上自建 Mixin 宿服务，**未在真机（Fabric/Forge）验证** |
| `MX-INV-3` | 同上；且拒绝面在裸 JVM 构造不出来（[`docs/status.md`](../status.md) 风险 41） |

`不死分支`（PR #118 的 `MixinHotSwap.java` 重复 `else if`）在 `plan.tsv` 里**没有对应行**（它是缺陷修复，
记录在 `docs/battles/` 与 `CHANGELOG.md`），因此本批不新增行；EXTREME 散文里以一句话记录该事实，
避免"未真机验证"清单看起来漏了它。

`bash tests/adversarial/plan-audit/check.sh` 实测：`rows=74 declared=74`、
`EXISTING=25 MISSING=13 NEEDS_REAL_JBR=2 PARTIAL=34 UNVERIFIED=0`、`PLAN AUDIT OK`（exit 0）。

## 4. 复现

```bash
grep -rn "RemovedMemberScanner.scan(" --include=*.java core plugin-mixin tests
grep -rn "decideLayout(" --include=*.java core/src | grep -v "public static"
grep -rn "dangling" --include=*.md docs/
bash tests/adversarial/plan-audit/check.sh
```

## 5. 本清单不能说什么

- 不能断言 P1/P2 在实际运行里**一定**根集为空：本批只读代码，没有在运行期打印 `roots`/`post` 大小。要判定只能
  加一次性观测（`roots=N`、`post=M`）再跑真机序列。
- 不能断言"未真机验证"= 结论错误：它只表示该条目只在裸 JVM 上测过。
- 不覆盖 JDK/第三方 jar 里的读者（`NON_PROJECT_PREFIXES` 之外的第三方包按设计排除，见 `docs/status.md:115`）。
