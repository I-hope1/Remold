# CI-X01 三层拓扑：PR Fast Gate（required）、Full Adversarial（非 required）、以及迁移前后的行为差异

> **文档类型**：实测记录（只登记拓扑与读数；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 39、风险 40）
>
> 战役 battle-20261204133859-4f46 的第二批（C2A / C2B）。C2A 在 `ci.yml` 内新增 `fast-probes` 并让 required 门消费它；
> C2B 把 `adversarial` 整体搬到独立 workflow。本文件记录**迁移后的实际拓扑**、`required context` 的冻结口径、
> 两层各覆盖什么、以及 `ci:adversarial` 标签语义的变化。
>
> 自检命令：`python3 .github/workflows/verify-ci-gate.py`（结构 + behaviour + 17 个负对照）、
> `python3 .github/workflows/verify-ci-gate.py --controls`（逐条读数）。**workflow 本身未在真机验证**（见 §6）。

## 1. 三层拓扑（迁移后）

| 层 | 载体 | 触发 | job（context 名） | required？ | 失败可见性 |
|:--|:--|:--|:--|:--|:--|
| **Fast（轻量、每 PR）** | `.github/workflows/ci.yml` | `pull_request: [opened, synchronize, reopened]`、push main、schedule、dispatch | `test` / `test-dcevm` / `p05-probe` / `build-jars` / `verify-macos` / `verify-windows` / `build-native` / **`fast-probes`** / **`core-pr-adversarial-gate`** | **仅 `Core PR Adversarial Gate (core/** needs a real probe run)`** | PR 页面红/绿；该 context 是分支保护唯一必需项 |
| **Full（昂贵、非 PR 阻塞）** | `.github/workflows/adversarial-full.yml` | `schedule`（每日 18:00 UTC）、`workflow_dispatch`（可指定 `sha`）、`pull_request: [labeled]` 且 label = `ci:adversarial` | **`Adversarial Full (label, not required)`** | **否，且永不进 branch protection** | 只让这一条 context 红；PR 仍可合，全量失败通过该 run 的 artifact 与 run 页面暴露 |
| 本地载体（不进 CI 调度） | `tests/adversarial/*` | 人工 | — | — | 见 §4 的覆盖分配表 |

`fast-probes` 的内容：`:core:verifyAgentBuildStamp`（产物身份）+ `:tests:initFixOracle` + `:tests:test`（含
`verifyTestCount` 的"总数 ≥ 基线、0 skipped"）+ `bash tests/adversarial/agent-freshness/run.sh --strict`。
它 `needs: [build-native]`（同一次运行的 native artifact，且 native 失败就该拦 PR），**不带** `paths:`、
**不带** label 守卫（两者任一都会让 required 门拿不到结果）。

## 2. required context 冻结说明

- 必需检查的 context 名是 **`Core PR Adversarial Gate (core/** needs a real probe run)`**，来自 `ci.yml` 里
  `core-pr-adversarial-gate` 的 `name:`。**job id 与 `name:` 在 C2A/C2B 里都一字未动**——branch protection 指向它，
  改名等于所有 PR 永久停在 "Expected — Waiting for status to be reported"。
- `verify-ci-gate.py` 现在把它当硬约束逐字节比对（`REQUIRED_CONTEXT`），并比对新层的 context 名必须是
  `Adversarial Full (label, not required)`、且不得与必需名相同或可混。
- required 门只消费 `needs.fast-probes.result`：`success` 放行，`skipped`/`cancelled`/`failure`/`unknown` 一律红，
  **且判在 core 范围之前**（范围只决定文案，不决定轻量回归要不要过）。
- 全量层**不得**出现在 required 门的 `needs` 里（负对照 "the required gate depends on the full layer" 盯着这条）。

## 3. Fast 与 Full 的覆盖分配

| 覆盖 | Fast（每 PR） | Full（每日/手动/标签） |
|:--|:--|:--|
| 编译 + 原生库 | ✅ `build-native`（整条 PR 依赖它） | ✅ 自带 `build-native`（不复用别的 run 的 artifact） |
| JUnit 全量 + InitFix oracle + 测试数守卫 | ✅ | ➖（不重复跑） |
| 产物身份 / build-stamp | ✅ `:core:verifyAgentBuildStamp` + agent-freshness 载体 | ✅ 报告里记录 jar 的 `stamp.*` |
| reject 语料 + 崩溃回归 | ➖ | ✅ `reject/run.sh --strict` |
| soak（100 / 1000 轮） | ➖ | ✅ nightly 默认 1000 轮；dispatch 由 `full_soak` 控制 |
| GC / 并发 / 序列化 | ➖ | ✅ `concurrency/run.sh` |
| 真实 JBR 21/25/17 运行时矩阵 | ➖ | ✅ `runtime-matrix/run.sh` |

## 4. 迁移前后：`ci:adversarial` 标签的语义变化（本批的核心价值）

| | 迁移前（C2A 之前 / C2A 之后到 C2B 之前） | 迁移后（C2B） |
|:--|:--|:--|
| 改 `core/**` 的 PR 能否直接合 | **不能**：required 门要求 `adversarial` 成功，而它日常 skipped ⇒ 必须先打 `ci:adversarial` 让对抗探针真跑 | **能**：required 门要求 `fast-probes` 成功，它在每个 PR run 里都跑 |
| `ci:adversarial` 标签的作用 | 「解锁 required 门」——不打就合不了 | 「额外跑一次全量」——**不打也能合** |
| 谁在卡 PR | 昂贵的一次性探针（45 条目 reject + soak + 矩阵） | 轻量快速回归（约 3–4 分钟的 job） |
| 全量什么时候跑 | 只在有人打标签（或 nightly）时 | 每日定时 + 手动 + 可选标签，与 PR 合流解耦 |
| 标签打错/漏打的后果 | PR 永久 pending | 无（只影响"这次要不要多跑一遍全量"） |

**一句话**：标签从"合并的前置条件"变成"额外的深度检查请求"。这是 C2A 留下的中间态（core PR 仍需标签）在 C2B 里
被解除的那一步——**如果你看到某条 PR 因为没有 `ci:adversarial` 而无法合并，说明跑的还是 C2B 之前的 workflow**。

## 5. 全量层的 SHA 固定与证据上报

- 被验证的提交是**一个具体 SHA**：`workflow_dispatch` 可用 `sha` 输入指定；未指定时取该 ref 的提交；
  PR 标签触发时取 PR 头提交。解析结果写进 `$GITHUB_STEP_SUMMARY`、`results/run-report.txt` 与 artifact，
  并且**给定 `sha` 输入时 checkout 的 HEAD 必须等于它**，否则 `::error::` 退出 1（不验证来路不明的提交）。
- 报告内容：`validated_sha` / `event` / `ref` / `run` / `actor` / runner 环境、`product_sha256`、
  jar 内的 `stamp.*`（读不到就记 `stamp.absent=true`，不猜）、以及每个探针的 `outcome`（来自 GitHub 记录的
  step outcome，**不从日志 grep**）。
- `upload-artifact` 带 `if: always()`：失败的那次 run 才是报告最该留下的那次。
- `concurrency.cancel-in-progress: false`：一次标签触发不得掐掉正在跑的 nightly。

## 6. 未在真机验证的部分（如实登记）

- **两个 workflow 都没有在真实 runner 上跑过**：本批的读数来自 YAML 解析、`verify-ci-gate.py` 的结构/行为自检
  （含真实执行两段 gate 脚本、17 个负对照）与本地 `./gradlew` 命令，**不是**一次 GitHub Actions 运行。
- 因此未验证：`actions/setup-java` 的实际安装顺序与 `JAVA_HOME_21_X64` 覆盖、
  `-Dorg.gradle.java.installations.fromEnv=...` 在 runner 上的解析、`upload-artifact` 的路径命中、
  nightly 的实际时长（估计 45–90 分钟，取决于 soak 档）与 `schedule` 的 SHA 取值。
- 分支保护侧的核对（确认只有那一个 required context、`Adversarial Full` 未被加入）由 lead 在 C2B 之后执行；
  本文件只登记"拓扑上它不可成为必需项"。

## 7. 现有 CI 全量覆盖面与战役清单的差集（登记，不在本批修）

战役目标里点到的 mutation matrix / Mixin / 跨模块，目前**不在** CI 的 Full 层里——迁移前 `ci.yml` 的 `adversarial`
只跑 4 条探针（reject / soak / concurrency / runtime-matrix），本批**原样搬走这 4 条，一条没删**。
其余载体目前只在本地跑（`tests/adversarial/mixin-capture`、`mixin-at`、`initfix-heap`、`mutation-redmap` 等），
接入 Full 需要先满足各自前提（例如 `mixin-capture` 在裸 JVM 下是**已知红**，必须经 `expect.sh` 断言其已知态才能进 CI），
属后续批次。本批不做"看起来覆盖更多"的假接线。

## 失败告警（Full 层）

Full 层失败**不得静默**：`adversarial-full.yml` 的 `adversarial-full` job 里有一个
`Raise or update the failure issue` 步骤，`if: always() && (failure() || cancelled() || steps.report.outputs.verdict == 'FAIL')`。

- **幂等键 = 固定标题** `[ci] Adversarial Full failure`。步骤**先** `gh issue list --search` 找到同标题的 open issue，
  再 `gh issue comment`；只有找不到时才 `gh issue create`。**没有裸 POST 路径**——否则每天一条，"告警"退化成噪音。
- 正文固定包含：被验证的 SHA、失败探针名与 state、每个探针的 step outcome、run 链接、五档计数表。
- 权限只加 `issues: write`（`contents: read`）；这个 job 不写仓库内容。
- 告警只在**失败**时出现；PASS 的 run 不建 issue、也不评论。

## 五档报告

每个探针归入恰好一档，摘要**分别计数**：

| 档 | 判据 | 进通过率分母 |
|:--|:--|:--|
| `PASS` | step outcome = success **且**产物身份已知 | 是 |
| `FAIL` | outcome = failure / cancelled / timed_out | 是 |
| `INCONCLUSIVE` | 结果无法判定，或产物身份不明（`stamp.absent=true`、jar 缺失） | 否 |
| `ENV_SKIPPED` | skipped **且**环境显式声明该探针未覆盖（`vars.ADVERSARIAL_ENV_UNCOVERED` 列出其名） | 否 |
| `PROBE_UNREACHABLE` | skipped **但环境没有声明** ⇒ 基础设施问题 | 否 |

**`ENV_SKIPPED` 与 `PROBE_UNREACHABLE` 绝不合并**：两者都表现为"没跑成"，但前者是"这批环境本来没有"，
后者是"该跑没跑起来"。合并之后基础设施故障会长期沉进"环境限制"栏，而且看起来完全合规。
因此 `PROBE_UNREACHABLE > 0` 时该次运行**判 FAIL**（`exit 1`），不只是记一笔。

通过率 = `PASS / (PASS + FAIL)`；三档非 PASS 全部排除。`stamp.absent=true` 时所有 PASS 降级为 `INCONCLUSIVE`，
产物身份不明不得计为通过。计数写进 `$GITHUB_STEP_SUMMARY`，五档表随 artifact（`probe-states.tsv`，
`if: always()`）一起上传。

<!-- ci-x01 label verification touch: docs-only, no behaviour change -->
