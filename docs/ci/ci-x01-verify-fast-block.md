# CI-X01-V1：Fast Gate 失败阻断的真机负对照

> **文档类型**：实测记录（读数与判据；机制状态见 [`docs/status.md`](../status.md)）

真机实验，PR [#129](https://github.com/I-hope1/Remold/pull/129)，基线 `main@ff6348c`。全部读数是 GitHub 返回的
原始状态字符串，不是推断。**结论分级见 §4**：身份无关的四条已真机验证，'非管理员被阻断'一条为 **INCONCLUSIVE**。

## 1. 实验设计

- **分支**：`verify/fast-block-20261205-022432`（从 `ff6348c` 拉出，未动 `main`）。
- **注入点**：新增测试 `tests/src/CiNegativeControlTest.java`，唯一用例
  `injectedFailureMustBlockTheGate()` 调 `fail("__ci_negative_control__ CI-X01-V1 injected failure: …")`。
- **为什么它是真失败**：`Fast Probes` 的 `Quick core regression` 步骤真的执行
  `./gradlew :tests:initFixOracle :tests:test`，JUnit 断言失败 ⇒ Gradle 非零退出 ⇒ 该 job 真红。
- **四条硬约束的满足方式**：required check 名称/job id 未改；没有 `continue-on-error`；没有改任何 workflow
  条件（`.github/workflows/**` 零 diff）；没有删除或跳过任何其它检查（同一 run 里其余 9 个 job 全部 `pass`）。
  注入的是**测试**，不是 workflow。
- **可辨认性**：测试类名与断言消息都带 `__ci_negative_control__` 哨兵，任何后来翻到这条红 run 的人都能一眼看出
  这是故意制造的红，而不是门坏了。

## 2. 注入轮读数（run 47467371412，head `c1812ee`）

| 名称 | 状态 | 耗时 | 备注 |
|:--|:--|:--|:--|
| **Fast Probes (PR: quick core regression + build-stamp freshness)** | **fail** | 3m34s | 注入的 JUnit 断言失败 |
| **Core PR Adversarial Gate (core/\*\* needs a real probe run)** | **fail** | 6s | **required context** |
| Test Matrix (javac 8/11/17/21/25) | fail | 2m8s | 同一注入测试，矩阵也跑 `:tests:test` |
| Build Distributable Jars | pass | 56s | |
| Build Native Libraries | pass | 1m58s | |
| P0.5 Probe (JBR 17 / 21 / 25) | pass / pass / pass | 1m46s / 1m35s / 2m15s | |
| Test on DCEVM (JBR 21) | pass | 1m23s | |
| Verify Native Libraries (macOS) / (Windows) | pass / pass | 4m38s / 1m0s | |

`gh pr view 129 --json mergeStateStatus,mergeable` → **`BLOCKED`** / `MERGEABLE`。

**required 门的失败原因（产物自己说的，不是我们推断的）**：

```
##[error]the fast-probes job did not succeed (result=failure). skipped / cancelled / failure are al…
##[error]Process completed with exit code 1.
```

**失败行可追溯**（Fast Probes job `145508069489` 日志）：
`CiNegativeControlTest.injectedFailureMustBlockTheGate() FAILED` → `CiNegativeControlTest.java:17`。

## 3. 修复轮读数（run 47468175601，head `e7072f1`）

同一个 PR、同一分支，只多一个提交删掉注入的测试文件，其它不变。

| 名称 | 状态 | 耗时 |
|:--|:--|:--|
| **Fast Probes (PR: quick core regression + build-stamp freshness)** | **pass** | 2m47s |
| **Core PR Adversarial Gate (core/\*\* needs a real probe run)** | **pass** | 11s |
| Test Matrix (javac 8/11/17/21/25) | pass | 2m33s |
| Build Distributable Jars / Build Native Libraries | pass / pass | 50s / 1m55s |
| P0.5 Probe (JBR 17/21/25) | pass / pass / pass | 2m10s / 2m6s / 1m55s |
| Test on DCEVM (JBR 21) | pass | 1m2s |
| Verify Native Libraries (macOS) / (Windows) | pass / pass | 5m0s / 57s |

`gh pr view 129 --json mergeStateStatus,mergeable` → **`CLEAN`** / `MERGEABLE`。

## 4. 结论分级

| 结论 | 等级 | 读数来源 |
|:--|:--|:--|
| Fast Probes 真失败（非 skipped、非造假） | **真机已验** | run 47467371412 该 job `fail`，3m34s |
| required context 随之 FAIL（身份无关） | **真机已验** | 同一 run 的 required job `fail`，`result=failure` 原文见 §2 |
| 失败可追溯到注入的那一行测试 | **真机已验** | `CiNegativeControlTest.java:17` + 哨兵消息 |
| GitHub 报告的合并状态 | **读数已取**：注入轮 `BLOCKED` → 修复轮 `CLEAN` | `gh pr view --json mergeStateStatus` |
| 修复后同一 PR 恢复 PASS | **真机已验** | run 47468175601，Fast `pass` + required `pass` |
| **“普通贡献者被真正阻断、无法合并”** | **INCONCLUSIVE** | 仓库只有一个协作者且 `admin=true`，没有非管理员身份可测；`enforce_admins=false` ⇒ **管理员本就可绕过**，管理员看到的 `BLOCKED` 不能代替"合并不了" |

## 5. 分支保护适用身份范围

`gh api repos/I-hope1/remold/branches/main/protection`（实验前后各取一次，值一致）：

```
contexts=["Core PR Adversarial Gate (core/** needs a real probe run)"]
strict=false
enforce_admins=false
```

`enforce_admins=false` 意味着**管理员可以绕过**这条 required check。因此本次能证明的是：
**required context 变红 + GitHub 报告 `BLOCKED`**；**不能**证明"任何人都合并不进去"。
要覆盖非管理员路径，需要一个非 admin 协作者身份（本仓库没有），否则该条只能是 INCONCLUSIVE。

## 6. 回收与证据位置

| 项 | 值 |
|:--|:--|
| PR | **#129** `[CI-X01-V1] DO NOT MERGE - temporary negative control for the required gate` — 已**关闭**，`mergedAt=never` |
| 注入轮 SHA | **`c1812ee5fb91d3c95643a822c923b6c758980cc3`**（run 47467371412） |
| 修复轮 SHA | **`e7072f1188a27b8f31a9cf9bf495b50d7a77140e`**（run 47468175601） |
| 远端分支 | `verify/fast-block-20261205-022432` — **已删除**（`git ls-remote --heads origin` 计数 0） |
| `main` | 仍为 `ff6348c495871c27ff1633bcf3ba820b287a6950`，未被本次实验触碰 |
| 保护规则 | 实验后复查：contexts / `strict` / `enforce_admins` 与实验前**逐字段一致** |
| 原始读数 | `docs/ci/evidence/pr129-checks-round2.txt`、`pr129-round2.json`、`run-injected.json`、`run-fixed.json` |

**回收动作是实验设计的一部分**：关闭 PR 不会删分支，所以分支被单独删除并复查；否则 `verify/fast-block-*`
会永久留在分支列表里，和真实待合分支混在一起。`gh pr checks 129` 在关 PR、删分支后仍可读出上面两张表，
即证据不依赖分支是否存在。
