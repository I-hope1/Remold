# CI-X01-V3：指定非 HEAD 旧 SHA 的 `workflow_dispatch` 真机验证

> **文档类型**：实测记录（读数与判据；机制状态见 [`docs/status.md`](../status.md)）

真机实验：`workflow_dispatch` 指定一个**不是当前 HEAD** 的旧 SHA，看它验证的是那个提交，还是偷偷跑了最新
`main`。另有一个**负对照**：指定一个不存在的 SHA，看它是否 fail-closed。未改任何 workflow，`main` 未提交。

## 1. 实验设计

- 当前 `main` = **`ff6348c495871c27ff1633bcf3ba820b287a6950`**。
- 指定的旧 SHA = **`ca2d7e1a3d6ba849e236ebff73c3a877e70de47d`**（比 `main` 落后 2 个提交，是 `main` 的祖父提交）。
- dispatch 方式：`gh workflow run adversarial-full.yml --ref main -f sha=<old>`。语义上 workflow **定义**取自
  `main`（所以 `github.sha` 是 `main` 的提交），**被测代码**取自 `inputs.sha`。
- **行为差异**：`ca2d7e1a` 与 `main` 之间只差 docs 提交（无代码/探针差异），所以**本实验没有构造行为差异**，
  身份判定依靠下面 §2 的三处独立读数。**如实说明，不编造差异。**

## 2. 正向：指定旧 SHA 的读数

| 读数 | 值 | 语义 |
|:--|:--|:--|
| 指定 SHA | `ca2d7e1a3d6ba849e236ebff73c3a877e70de47d` | 我们要验证的提交 |
| run | **47470980094** | `Adversarial Full`，`workflow_dispatch`，终态 **success** |
| `gh run view --json headSha` | `ff6348c49587…` | **workflow 所在 ref（`main`）的提交**，不是被测提交 |
| run 日志 `::notice::validating` | `ca2d7e1a3d6ba849e236ebff73c3a877e70de47d` | 该行由 **checkout 之后的 `git rev-parse HEAD`** 打印 ⇒ 工作区真的在旧 SHA 上 |
| artifact `validated_sha` | `ca2d7e1a3d6ba849e236ebff73c3a877e70de47d` | 报告自述"验证了谁" |
| artifact 内 jar 的 `stamp.stamp.git.sha` | `ca2d7e1a3d6ba849e236ebff73c3a877e70de47d` | **产品级读数**：这次构建出的 jar 自己的 build stamp 也点名旧提交 |
| 五档 | `pass=4 fail=0 inconclusive=0 env_skipped=0 probe_unreachable=0`，`rate=100%`，`verdict=PASS` | 四个探针真跑且全绿 |
| `main` 现值 | `ff6348c49587…` | **不等于**被测 SHA，说明没有"顺手跑 main" |

**关于「三处独立读数」的实情**：`GITHUB_SHA`（= run 的 `headSha`）在这条路径上**必然等于 `main`**，因为
`workflow_dispatch` 的 `github.sha` 是 workflow 所在 ref 的提交，不是 `inputs.sha`。所以「GITHUB_SHA == 指定
SHA」这一条在本设计下**不成立，也不应该成立**；真正的绑定证据是 **`git rev-parse HEAD`（日志 notice 行）** 与
**jar 自带 build stamp**——两者都不依赖环境变量，也不是把输入原样回显。
`stamp.stamp.git.dirty=true` 一并记录：dispatch 出来的工作区被 git 判定为 dirty，这不影响 SHA 归属，但如实登记。

## 3. 负对照：不存在的 SHA

dispatch `-f sha=1111111111111111111111111111111111111111`（不存在）→ run **47471001631**，终态 **failure**。

| 读数 | 值 |
|:--|:--|
| 失败步骤 | `Run actions/checkout@v7`（checkout 阶段就失败：远端没有这个提交） |
| 报告 `validated_sha` | **`unknown`** |
| 五档 | `pass=0 fail=0 inconclusive=0 env_skipped=0` **`probe_unreachable=4`** |
| 逐条 | `reject/soak/concurrency/runtime-matrix` 全部 `PROBE_UNREACHABLE`（step outcome `skipped`） |
| verdict | **FAIL**（`::error::$unreachable probe(s) never ran and the environment did not declare them uncovered; treating the run as …`） |
| 告警 Issue | **#131** `[ci] Adversarial Full failure`（**OPEN**） |

两点如实说明：

1. **设计里的 `requested sha=… but the checkout resolved …` 守卫这次没有被触发**——因为 checkout 本身先失败了，
   run 到不了 `Resolve the commit under validation`。所以本批证明的是「不存在的 SHA **不会静默跑 main**」
   （`validated_sha=unknown` + 四探针 `PROBE_UNREACHABLE` + verdict FAIL），**不是**证明那条显式守卫的文本。
   要触发它需要一个"checkout 成功但 HEAD ≠ 请求 SHA"的状态，`inputs.sha` 直接决定 checkout ref 时构造不出。
2. **`PROBE_UNREACHABLE` 与 `ENV_SKIPPED` 没有被混用**：`env_skipped=0`、`probe_unreachable=4`——这正是
   我们反复堵的那条静默退化。
3. **告警 Issue #131 是负对照故意制造的真实告警**，按指示**保留不删**（删了就丢证据）。

## 4. 结论分级

| 结论 | 等级 | 依据 |
|:--|:--|:--|
| dispatch 旧 SHA 真的 checkout 了那个提交 | **真机已验** | 日志 notice 行 = `git rev-parse HEAD` = 旧 SHA |
| artifact 记录的 `validated_sha` 与之一致 | **真机已验** | §2 表格 |
| 构建出的 jar 自身 stamp 点名旧 SHA | **真机已验**（产品级，非回显） | `stamp.stamp.git.sha` |
| 没有偷偷跑最新 main | **真机已验** | `headSha`/`main` 均 `ff6348c`，`validated_sha` 是旧 SHA，jar stamp 也是旧 SHA |
| 不存在的 SHA fail-closed | **真机已验** | run failure + `validated_sha=unknown` + 4×`PROBE_UNREACHABLE` + verdict FAIL |
| 显式 `requested sha ≠ resolved` 守卫的触发 | **未验** | checkout 先失败，构造不出该状态 |
| 行为差异（旧 SHA 跑出不同结果） | **未构造** | 新旧之间只差 docs 提交；本实验只证身份，不证行为差异 |

## 5. 回收与 run URL

| 项 | 值 |
|:--|:--|
| 正向 run | https://github.com/I-hope1/Remold/actions/runs/47470980094 （success） |
| 负对照 run | https://github.com/I-hope1/Remold/actions/runs/47471001631 （failure） |
| 告警 Issue | [#131](https://github.com/I-hope1/Remold/issues/131) — 负对照制造，**保留** |
| `main` | 仍 `ff6348c495871c27ff1633bcf3ba820b287a6950`，本次未提交 |
| 保护规则 | `contexts=["Core PR Adversarial Gate (core/** needs a real probe run)"] strict=false enforce_admins=false`，与实验前一致 |
| 临时分支 | 无（dispatch 不产生分支）；`git ls-remote --heads origin 'verify/*'` 计数 **0** |
| 证据 | `docs/ci/evidence/dispatch-{old,bogus}-sha-run-report.txt`、`…-probe-states.tsv`、`run-dispatch-{old,bogus}-sha.json`、`alert-issue-131.json`、`protection-after.json` |
