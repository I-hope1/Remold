# CI-X01 盘点 · 现状与分层拓扑

> **文档类型**：实测记录（只登记读数；机制状态以 [`docs/status.md`](../status.md) 为准）
>
> 只读批次：本轮 `git diff --stat` 仅 `docs/ci/`，未改 `.github/workflows/`、测试或产品代码。

## 1. 现状清单（逐条给行号）

**触发**（`.github/workflows/ci.yml`）

| 触发 | 行 | 说明 |
|:--|:--|:--|
| `push` → `main` | `:4` | `paths-ignore: docs/**`、`**/*.md`（只改文档不跑 CI） |
| `pull_request` | `:14` | `types: [opened, synchronize, reopened, labeled]`；`labeled` 必须显式列出，否则 `ci:adversarial` 通道永不派发 |
| `schedule` | `:17` | `cron: '0 18 * * *'`（nightly，含 1000 轮 soak 档） |
| `workflow_dispatch` | `:19` | 输入 `full_soak`（默认 false） |

**concurrency**（`:32-33`）：`group: ci-${{ github.ref }}-${{ github.event.label.name || github.event_name }}`；
`cancel-in-progress: ${{ github.event.label.name == '' }}` —— labeled run 单独分组且不取消，避免打标签把常规 PR 跑取消掉。

**9 个 job**（行号 = 声明处）

| job | 行 | 依赖 / 条件 |
|:--|:--|:--|
| `test` | `:40` | `needs: build-native`；矩阵 javac 8/11/17/21/25 |
| `test-dcevm` | `:104` | `needs: build-native` |
| `p05-probe` | `:161` | `needs: build-native`；矩阵 JBR |
| `build-native` | `:235` | 无依赖（原生库 artifact 的生产者） |
| `adversarial` | `:300` | `needs: build-native`；`if` 在 `:314-317`：`schedule` ∨ `workflow_dispatch` ∨ (`pull_request` ∧ label 含 `ci:adversarial`) |
| `core-pr-adversarial-gate` | `:439` | `needs: [adversarial]`；`if: always() && event_name == 'pull_request'`；`timeout-minutes: 10`（`:455` 附近） |
| `build-jars` | `:527` | — |
| `verify-macos` | `:633` | — |
| `verify-windows` | `:723` | — |

**两个关键 job 的判定逻辑**

- `adversarial`（`:300`）：三条通道（schedule / dispatch / PR 打 `ci:adversarial` 标签），日常 PR 与 `push` **都不进**。
  注释（`:302-309`）明确：探针很贵（45 条目 reject + 100/1000 轮 soak + 并发/GC/序列化 + 3 运行时矩阵），
  且 `needs: build-native` **必须同文件**——探针会 `:core:shadowJar`，原生库要取同一次运行的 artifact，
  跨文件 `needs` 不成立。
- `core-pr-adversarial-gate`（`:439`）：三步全部落在退出码上——本 PR 改了 `core/**` ⇒ 要求
  `needs.adversarial.result == success`，**skipped/cancelled/failure 一律判失败**；没改 `core/**` 则放行。
  用 `if: always()` 的理由写在 `:449-452`：日常 PR 上 `adversarial` 是 skipped，本 job 必须仍然运行才能把
  skipped 判成 fail（若写 `if: success()`，GitHub 上"必需检查 skipped"**不等于失败**，与 C7 相反）。
  同理不用 workflow 级 `paths:`（`:453-455`）：不产生 run 会让必需检查永远停在
  `Expected — Waiting for status to be reported`。

## 2. branch protection 现状（实测，非推测）

```
gh api repos/I-hope1/Remold/branches/main/protection
→ 404 {"message":"Branch not protected"}
```

**当前 `main` 没有任何分支保护，因此也没有 required status checks。**

这条读数直接影响本战役的立论方式：
- **好消息**：分层改造不会因为"job name 变化"打断任何既有 required check，改名的自由度是目前最大的时候。
- **代价**：现在没有任何合并前阻断是**服务端强制**的，`Core PR Adversarial Gate` 之所以"卡住 PR"，靠的是它作为
  job 失败被人工遵守，而不是保护规则。**分层一旦开始，就应该同时把 required checks 固化下来**，否则"改名不会打断"
  只是暂时的，等将来补保护时会一次性撞上全部名字。
- 因此 §5 特别写明哪些 **job id / name 必须原样保留**：`core-pr-adversarial-gate` 的 `name:`
  与新增 Fast Gate 的 `name:` 一旦被写进保护规则，就不再是自由改动项。

## 3. adversarial 套件分类（分组 + 耗时）

耗时**未取到**：本轮只拉到最近 3 次 run 的 id 与结论（`47345786550` 无结论=进行中、`47344418976` success、
`47342765606` success），没有取 job 级时长。缺的是 `gh run view <id> --json jobs`（或 job 详情页）的
`startedAt/completedAt` 差值。**不估。**

| 分组 | 内容 | 实测耗时 | 阻断价值 |
|:--|:--|:--|:--|
| 编译 / 快速单测 | `:tests:test`（1533 例量级）、`initFixOracle` | 未取到 | 合并前必须跑 |
| 快速确定性探针 | 45 条目 reject 判定类（纯 JVM、无原生库） | 未取到 | 合并前必须跑 |
| mutation | 载体脚本内施加 + sha256 还原（`battle_mutation`/载体 `mutation-check.sh`） | 未取到 | 合并前跑**受影响模块**的，不是全量 |
| GC / 并发 stress | 100/1000 轮 soak、并发/GC/序列化 | 未取到 | 延到定时 |
| 真实 JBR / DCEVM 矩阵 | `p05-probe` 矩阵、`test-dcevm` | 未取到 | 延到定时 |
| Mixin 载体 | `mixin-at`、`mixin-capture`（含 stamp 门） | 未取到 | 视改动面：改 `plugin-mixin/**` 时进 Fast Gate |
| 跨模块 / 平台 | `verify-macos`、`verify-windows`、`build-jars` | 未取到 | 延到定时（PR 上按路径条件触发） |

## 4. 阻断价值判定

判据只有一条：**它能不能在几分钟内抓住 core 语义回归**。

- **合并前必须跑（→ PR Fast Gate）**：编译 + 快速单测（`test` 的非矩阵子集）、快速确定性探针（45 条目 reject）、
  受影响模块的 mutation（`core/**` 或 `plugin-mixin/**` 改动时各跑各的）。理由：这些是语义回归的第一现场，
  延到 nightly 意味着回归在合并后 12 小时内无人知晓。
- **延到定时**：GC/并发 stress、真实 JBR/DCEVM 矩阵、`verify-macos`/`verify-windows`、1000 轮 soak。
  理由：耗时是分钟级到十几分钟级，且它们抓的是"极端条件下的稳定性"，不是"这次改动对不对"。
- **两者都要（但 PR 用轻量版）**：Mixin 载体（PR 跑 `--strict` 五场景，定时跑变异 + soak）；
  45 条目 reject（PR 跑快速子集，定时跑全量）。

## 5. 新拓扑（三层）

| 层 | trigger | job 集合 | required | 失败告警 |
|:--|:--|:--|:--|:--|
| **PR Fast Gate** | `pull_request: [opened, synchronize, reopened]` | 编译 + 快速单测 + 快速确定性探针 + 受影响模块 mutation | **是**（`name:` 固化后写进保护规则） | PR 检查变红，作者当场可见 |
| **PR 全量（标签）** | `pull_request: [labeled]` 且 label = `ci:adversarial` | 现有 `adversarial` 全量 + 矩阵 | **否**（不作 required） | 评论回写结论，不阻断合并 |
| **定时全量** | `schedule: cron` + `workflow_dispatch(full_soak)` | 全量 + 1000 轮 soak + 3 运行时矩阵 + 跨平台 | 否 | 日报/失败通知，次日处理 |

**"required check context 名字保持不变"的具体做法**：

1. **保留** `core-pr-adversarial-gate` 这个 job id 与它的 `name:`（`Core PR Adversarial Gate (core/** needs a real probe run)`）
   原文不动——它现在是"PR 改了 core/** 就必须有真跑证据"的判据，语义在分层后依然成立，只是它依赖的
   `adversarial` 改为"Fast Gate 里的轻量子集 + 标签/定时里的全量"。
2. **新增** Fast Gate job 的 `name:` 一经写进保护规则即冻结；改名必须同步改保护规则，且**先加新名、再删旧名**，
   否则中间态 PR 会停在 `Expected — Waiting for status to be reported`。
3. 定时/标签层**不注册为 required**——这正是分层的意义：重任务失败不应阻塞无关 PR。
4. 顺序：**先固化保护规则 → 再改 workflow**。当前 `main` 未受保护（§2），先把要 required 的名字写进
   branch protection，再动 job，能避免"改完才发现 required context 找不到"。

## 6. 本批未取到的数据

- 每一类 adversarial 的**真实耗时**（§3 全列"未取到"）：缺 `gh run view <id> --json jobs` 的 job 级时间戳。
- **取到耗时之后**才能给 §4 的"几分钟内"一个具体阈值；现在的分组是按机制与既有注释
  （`:302-309` 对昂贵的说明）判的，不是按时长判的——这一条属于推断，标记在此。
