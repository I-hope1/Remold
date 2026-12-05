# CI-X01-V2：Full 层失败而 required 仍 PASS 的真机负对照

> **文档类型**：实测记录（读数与判据；机制状态见 [`docs/status.md`](../status.md)）

真机实验，PR [#133](https://github.com/I-hope1/Remold/pull/133)，base `main@a9bbde0`，PR head `14538b5`。
未改任何 `.github/workflows/**`，未改 branch protection，未用 `continue-on-error`，未跳过任何 job。

## 1. 设计

- **注入点**：`tests/adversarial/reject/run.sh` 的 `run_entry` 内，对语料条目 `A01-bad-magic` 断言一个**不可能成立**
  的期望值 `__ci_fullfail_impossible__`，断言不成立时按该载体既有方式把 `verdict` 置为 `FAIL` 并计入 `FAILED`。
- **为什么只影响 Full**：`reject/run.sh` **只**被 `adversarial-full.yml`（`:215`）调用；Fast Probes 跑的是
  `:core:verifyAgentBuildStamp` + `:tests:initFixOracle :tests:test` + `agent-freshness/run.sh --strict`，
  一次都不碰这个脚本。
- **为什么是真断言失败**：不是 workflow 改条件、不是脚本开头 `exit 1`、不是 `continue-on-error`；失败来自该载体
  自己的判定逻辑（期望 vs 实测），且失败行带哨兵 `__ci_fullfail_negative_control__`。
- 语料条目本身在**未注入时是绿的**（`got verdict=REJECT`，符合 manifest 期望）——注入只改变了"期望"这一侧。

## 2. 四态读数

| 项 | 值 |
|:--|:--|
| **Fast Probes** | **pass** |
| **Core PR Adversarial Gate (core/\*\* needs a real probe run)**（required） | **pass** |
| **Adversarial Full (label, not required)** | **fail** |
| **PR `mergeStateStatus`** | **UNSTABLE**（**不是** `BLOCKED`；`mergeable` 始终 `MERGEABLE`） |
| PR head SHA | `14538b5` (`14538b52982eb8e8e3e66d9edf50627f322a9605`) |
| Full run | **47475034693**（`Adversarial Full`，`workflow_dispatch`→`pull_request` 标签触发，终态 failure） |
| `main` 当时/现在 | `a9bbde00e86bb7372f7755c2d4414f56444d6516` |
| artifact `validated_sha` | `14538b52982eb8e8e3e66d9edf50627f322a9605`（== PR head） |

**存在性证据（证明 Full 真跑了、不是"没发生"）**：run `47475034693` 存在且终态 failure；报告里 `reject` 探针一行
为 `FAIL`；五档 `counts.pass=0 counts.fail=1 counts.inconclusive=0 counts.env_skipped=0 counts.probe_unreachable=3`
（见 §4 对 `probe_unreachable=3` 的解释）。

## 3. 同时刻快照（Full 已红 / required 仍绿）

同一份 `gh pr checks 133` 输出（`docs/ci/evidence/pr133-checks-full-failed.txt`）里同时出现：

```
Adversarial Full (label, not required)                     fail
Core PR Adversarial Gate (core/** needs a real probe run)  pass
Fast Probes (PR: quick core regression + build-stamp ...)  pass
```

即：**Full 红的同一刻，required 与 Fast 都是绿的**，`mergeStateStatus=UNSTABLE`（有非 required 的 pending/failed 检查
时 GitHub 显示"未就绪"，但**没有阻断力**）。baseline（未打标签时）`mergeStateStatus=CLEAN`，10 个常规 job 全 pass。

## 4. 失败性质排除表

| 可能被误认成"失败"的情形 | 排除依据 |
|:--|:--|
| checkout 失败 | `validated_sha=14538b5…` 已被解析并写进报告；四个探针 step 都到了（reject 真跑） |
| 环境缺失（`ENV_SKIPPED`） | `counts.env_skipped=0` |
| 产物不存在 / 身份不明 | 报告有 `validated_sha`，探针真的执行；`stamp` 相关行与 `product_sha256` 均在 artifact 内 |
| `INCONCLUSIVE` | `counts.inconclusive=0` |
| `PROBE_UNREACHABLE`（本次失败本身） | 失败探针 `reject` 的 state 是 **`FAIL`**、outcome `failure`；它不是 skipped |
| **`probe_unreachable=3` 的来源** | `soak`/`concurrency`/`runtime-matrix` 三个**下游**探针因前一个 step 失败而未执行（GitHub 默认 fail-fast 跳过后续 step），按五档规则**正确地**记为 `PROBE_UNREACHABLE`（不是把失败涂成"环境限制"）。整轮 `verdict=FAIL`，`rate_denominator=1 rate=0%`，不存在把红读成绿的路径 |

**失败行原文**（Full job `145533136074` 日志）：

```
ASSERT-FAILED [__ci_fullfail_negative_control__] A01-bad-magic: expected verdict=__ci_fullfail_impossible__, got verdict=REJECT
BAD A01-bad-magic: FAIL (log: build/runs/jdk21.A01-bad-magic.prod.log)
```

## 5. 告警幂等读数

| 读数 | 触发前 | 触发后 |
|:--|:--|:--|
| `gh issue list --search '"[ci] Adversarial Full failure"' --state all --json number` 长度 | **1** | **1**（未新建） |
| `gh issue view 131 --json comments --jq '.comments\|length'` | **1** | **2**（**+1**） |
| #131 最近一条评论头部 | — | `## Adversarial Full did not pass` / `validated sha: 14538b5…` / `verdict: FAIL` / run 链接 |

即：**同一条 Issue 被追加评论**，既没有新建第二条，也没有"没更新"。**#131 原有那条（CI-X01-V3 的故意负对照说明）
未被覆盖**，新评论追加在其后。两条数一起看才成立：数量不变 + 评论 +1。

## 6. 结论分级

| 结论 | 等级 |
|:--|:--|
| Full 层真红（真实断言失败，非上述五种伪失败） | **真机已验** |
| Full 红而 Fast / required 仍绿（同时刻快照） | **真机已验** |
| `mergeStateStatus` 非 `BLOCKED`（`UNSTABLE`） | **真机已验** |
| 告警幂等：数量 1 不变、评论 +1、历史保留 | **真机已验** |
| **全量层失败时普通贡献者是否仍能合并** | **INCONCLUSIVE**：仓库仅 `I-hope1`（admin）且 `enforce_admins=false`，无法用非管理员身份验证；管理员可绕过，本结论不覆盖管理员路径 |
| 下游探针因 fail-fast 被记 `PROBE_UNREACHABLE` 是否符合预期 | **读数为实**（`probe_unreachable=3`），是否应改为「未执行」单列一档属口径问题，本批不改五档定义 |

## 7. 回收与 URL

| 项 | 值 |
|:--|:--|
| PR | **#133** — 已**关闭**，`mergedAt=never`（未合并） |
| 标签 | `ci:adversarial` **已移除**（`labels=[]`） |
| 远端分支 | `verify/fullfail-20261205-033829` **已删除**（`verify/*` 计数 0） |
| Full run | https://github.com/I-hope1/Remold/actions/runs/47475034693 |
| 告警 Issue | https://github.com/I-hope1/Remold/issues/131 （本次失败评论已追加，**保留**） |
| `main` | 仍 `a9bbde0…`，本次未提交 |
| 保护规则 | 实验后：`contexts=["Core PR Adversarial Gate (core/** needs a real probe run)"] strict=false enforce_admins=false`，与实验前一致 |
| 证据 | `docs/ci/evidence/fullfail-{run-report.txt,probe-states.tsv}`、`pr133-checks-{baseline,full-failed}.txt`、`run-fullfail.json`、`pr133-final.json`、`issue-131-after.json`、`protection-after.json` |
