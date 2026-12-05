# CI-X01-V2：`ci:adversarial` 标签触发的真机验证

> **文档类型**：实测记录（读数与判据；机制状态见 [`docs/status.md`](../status.md)）

真机实验，PR [#130](https://github.com/I-hope1/Remold/pull/130)，base `main@ff6348c`，PR head `ddae921`。
PR 内容**只改 `docs/ci/`**（无 `core/**` 改动），所以即使全量层很慢或失败，required 也不该被牵连——这正是
用来证明「required 不被污染」的最强形态。

## 1. 实验设计

1. 从 `ff6348c` 拉 `verify/label-20261205-024203`，只加一个 docs-only 提交 `ddae921`；
2. 开 PR #130（标题带 `DO NOT MERGE`），等常规检查跑完，记录 **baseline checks 全表**；
3. 打标签 `ci:adversarial`（`gh pr edit` 因 GraphQL projects 弃用报错，改用
   `gh api -X POST …/issues/130/labels`），记录**新增的 run 与 checks**；
4. 全量层跑动期间再取一次 checks（时间关系证据），跑完取终态与 artifact 内的 SHA；
5. 收尾：移除标签、关闭 PR、删远端分支、前后对比保护规则。

## 2. baseline vs 打标签后（集合差）

**baseline（`CI` run 47469098289，11 条，全 pass）**：
`Build Distributable Jars`、`Build Native Libraries (…)`、`Core PR Adversarial Gate (core/** needs a real probe run)`、
`Fast Probes (…)`、`P0.5 Probe (JBR 17/21/25)`、`Test Matrix (javac 8/11/17/21/25)`、`Test on DCEVM (JBR 21)`、
`Verify Native Libraries (macOS arm64 & Rosetta x64)`、`Verify Native Library (Windows x64)`。

**打标签后新增的 checks（逐条）**：

| 新增 | 来源 workflow | 说明 |
|:--|:--|:--|
| `Adversarial Full (label, not required)` | `Adversarial Full` | **全量层本体**，本次唯一新增的判定 context |
| `Build Native Libraries (Linux, Android, macOS & Windows)`（**同名第二条**） | `Adversarial Full` | 全量层自带 native 构建（跨 workflow 的 `needs` 不存在，必须自建），因此与 `CI` 里那条**同名但不同 run** |

**没有出现的**：`Test Matrix`、`Test on DCEVM`、`P0.5 Probe (×3)`、`Verify Native Libraries`、`Verify Native Library`
**均未出现第二份**——即打标签**没有**触发第二遍常规矩阵。这一条正是把 `labeled` 从 `ci.yml` 的
`pull_request.types` 里移除的目的（`ci.yml` 现为 `types: [ opened, synchronize, reopened ]`）。
分支上的 run 列表也只有两条：`CI`（completed/success）+ `Adversarial Full`（新），**没有第三个 run**。

## 3. 全量层读数与它验证的 SHA

| 项 | 值 |
|:--|:--|
| run | 47469923281（`Adversarial Full`，`pull_request`，head `ddae9215bf88bf3c688518b201a53b25fb8e5629`） |
| 终态 | **success** |
| `Adversarial Full (label, not required)` | **pass** |
| artifact `adversarial-full-report` | 245 230 B，已下载 |
| artifact 内 `validated_sha` | **`ddae9215bf88bf3c688518b201a53b25fb8e5629`** |
| 与 PR head 比对 | **相同**（记录的是**它自己那一轮**的提交，不是可变的 `main`） |
| 五档计数 | `pass=4 fail=0 inconclusive=0 env_skipped=0 probe_unreachable=0`，`verdict=PASS` |
| 探针逐条 | `reject PASS`、`soak PASS`、`concurrency PASS`、`runtime-matrix PASS` |

## 4. required 不受污染的**时间关系**证据

| 时刻 | `Core PR Adversarial Gate` | 全量层 | `mergeStateStatus` |
|:--|:--|:--|:--|
| baseline 结束 | **pass** | 未触发 | `CLEAN` |
| 标签后、全量层 `in_progress`（`Build Native Libraries` 仍是 `pending`） | **pass**（结论仍是 Fast 层的） | in_progress | **`UNSTABLE`**（非 `BLOCKED`，`mergeable=MERGEABLE`） |
| 全量层结束后 | **pass** | success | `CLEAN` |

关键点：**全量层跑动期间 required 已经是 pass**，且它的结论来自 `fast-probes`（该 run 里 `fast-probes` 与
required 都在 `CI` 这次 run 内，与 `Adversarial Full` 那次 run 无关）。因此 required **不依赖**全量层。
`mergeStateStatus` 在期间是 `UNSTABLE` 而不是 `BLOCKED`：非 required 的 pending check 会让合并框显示"未就绪"，
但**没有阻断力**（`mergeable` 始终 `MERGEABLE`）。

**没有**在真仓库制造全量层失败：那会触发失败告警 Issue，属于另一项验证，且会留噪声。就"required 不被污染"
这一条而言，"全量层在跑、required 已 PASS、合并状态非 BLOCKED" 已经足够。

## 5. 两个 context 名的逐字对比

```
protection.required_status_checks.contexts[0] = "Core PR Adversarial Gate (core/** needs a real probe run)"
本次 checks 里出现的全量层 context      = "Adversarial Full (label, not required)"
```

两串**逐字不同**（前缀、括号内容、`(label, not required)` 后缀都不同），不存在"名字相近导致 required 结论被
覆盖"的路径。GitHub 侧也确实把它们当成两条独立 check（见 §2 表格的同名并列）。

## 6. 结论分级

| 结论 | 等级 | 依赖的读数 |
|:--|:--|:--|
| 标签只额外触发全量层 | **真机已验** | §2 集合差：仅 `Adversarial Full (…)` + 全量层自带 `Build Native Libraries` |
| 不触发第二遍常规矩阵 | **真机已验** | §2：Test Matrix / DCEVM / P0.5 / verify-native 均无第二份；分支仅 2 个 run |
| required 不被全量层污染 | **真机已验** | §4：全量层 in_progress 时 required 已 pass；终态仍 pass |
| 全量层记录自己那一轮的 SHA | **真机已验** | §3：artifact `validated_sha == PR head` |
| 两个 context 名不同 | **真机已验** | §5 逐字两串 |
| 全量层**失败**时 required 仍 pass | **未验** | 需要一次真失败的全量 run，会触发告警 Issue 噪声，本批按说明未做 |
| 非管理员被阻断 | **INCONCLUSIVE** | 仓库仅 `I-hope1`（admin），`enforce_admins=false` |

## 7. 回收与证据位置

| 项 | 值 |
|:--|:--|
| PR | **#130** `[CI-X01-V2] DO NOT MERGE - ci:adversarial label verification` — 已**关闭**，`mergedAt=never` |
| SHA | PR head **`ddae9215bf88bf3c688518b201a53b25fb8e5629`**（全量层验证的就是它） |
| 标签 | `ci:adversarial` **已移除**（`DELETE …/issues/130/labels/ci:adversarial` 后 `labels=[]`） |
| 远端分支 | `verify/label-20261205-024203` **已删除**（`ls-remote --heads origin 'verify/label-*'` 计数 0） |
| `main` | 仍 `ff6348c495871c27ff1633bcf3ba820b287a6950` |
| 保护规则 | 实验后：`contexts=["Core PR Adversarial Gate (core/** needs a real probe run)"] strict=false enforce_admins=false`，与实验前逐字段一致 |
| 证据 | `docs/ci/evidence/pr130-checks-{baseline,label-inprogress,final}.txt`、`adversarial-full-run-report.txt`、`adversarial-full-probe-states.tsv`、`run-full.json`、`pr130-final.json`、`protection-after.json` |
