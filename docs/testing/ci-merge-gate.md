# Core PR 合并门禁：改 `core/**` 必须让对抗探针真跑且成功

> **文档类型**：设计规格（本文件只定义门禁判据、接线方式与机器校验办法；门禁的落地状态、残余风险与验收证据一律以 [`docs/status.md`](../status.md) 为准）

判据编号 **C7**：*改 `core/**` 的 PR 必须让 Adversarial Probes 实际执行且成功，`skipped` 不算通过*。

本文件回答四个问题：判什么（§1～§2）、为什么这样接（§3）、补救路径怎么走（§4～§5）、怎么在不跑 CI 的前提下机器验证（§6）。分支保护属仓库设置而非 workflow 文件，见 §7 的**人工**步骤。

## 1. 判定表

输入两个信号：本次 PR 是否改了 `core/**`（含 `core/testseam/**`）、`needs.adversarial.result`。

| `core_changed` | `needs.adversarial.result` | 门禁 | 说明 |
|:--|:--|:--|:--|
| `false` | 任意（含 `skipped`） | **pass** | 没改 core，不要求对抗探针；打印 `no core/** change; adversarial gate not required` |
| `true` | `success` | **pass** | 探针真跑过且绿 |
| `true` | `skipped` | **fail** | 探针没跑 = 没有证据；`::error::` 文案点名补救动作（加 `ci:adversarial` 标签） |
| `true` | `cancelled` / `failure` | **fail** | 与 `skipped` 同级的拒 |
| 取不到（`unknown` / 空） | 任意 | **fail** | fail-closed：判不出"没改 core"就不放行 |

## 2. 判定伪代码

```
core_changed = git diff --name-only "$BASE_SHA...$HEAD_SHA" | grep -q '^core/'
if core_changed is false:                pass
if needs.adversarial.result != success:  fail   # skipped / cancelled / failure / unknown 一律 fail
```

实现落点：`.github/workflows/ci.yml` 的 job `core-pr-adversarial-gate`，两个步骤 `scope`（算改动范围）与 `verdict`（判退出码）。

**fail-closed 细节**：

- 取不到 `github.event.pull_request.base.sha` / `head.sha` → 直接失败，不猜；
- `git diff` 本身失败（浅克隆、base 不可达、无关历史）→ 失败；"diff 读不出来"绝不当成"没改 core"；
- `scope` 步输出缺失（例如步骤被 `if:` 跳过）→ `verdict` 收到 `unknown` → 失败；
- 三点 diff（`base...head`）以 merge-base 为基线：只算本 PR 自己引入的改动，不把 base 分支后续提交算进来。

## 3. 接线方式与三条被否决的方案

**采信的接线**：门禁是一个独立 job，`needs: [adversarial]` + `if: always() && github.event_name == 'pull_request'`，判定全部发生在 job 内部的 shell 里。

`always()` 是承重件，不是装饰：`adversarial` 的默认条件是 schedule / workflow_dispatch / 带 `ci:adversarial` 标签，日常 PR 上它就是 `skipped`。门禁 job 必须在"上游被跳过"的情况下**仍然运行**，才能把 `skipped` 判成 `fail`。

| 否决方案 | 否决理由 |
|:--|:--|
| 用 workflow 级 `paths: ['core/**']` 限定触发 | 命中不到时**整个 run 不产生**。若门禁是必需检查，它不会变红，而是永远停在 *Expected — Waiting for status to be reported*：一个不产生 run 的静默态比明确失败更难排查，且与 C7 想禁止的"静默通过"只差一步。 |
| 用 job 级 `paths` / `if: success()` 收窄 | `if: success()` 会让门禁自己也跟着 `skipped`；GitHub 上"必需检查被跳过"不等于失败，等于把 C7 变成空气。 |
| 让日常 PR 直接进 `adversarial` job | 该 job 很贵（45 条目 reject + 100/1000 轮 soak + 并发/GC/序列化 + 3 运行时矩阵，`timeout-minutes: 360`），把每个 PR 都拖进去会显著抬高常规反馈成本，且与" nightly 长跑"的设计冲突。所以仍然按 **人加标签** 解锁（§5）。 |

因此门禁的步骤里**没有任何 `if:`**，也不带任何路径过滤：机器校验会静态断言这两点（§6）。

## 4. `ci:adversarial` 标签通道的复盘（此前是死的）

门禁判 `fail` 时给出的补救动作是"给 PR 加 `ci:adversarial` 标签"。**在此之前这条补救路径不通**，原因是一处自相矛盾的接线：

- `on.pull_request.types` 原来是 `[ opened, synchronize, reopened ]`，**没有 `labeled`**；
- 而 `adversarial` job 的 `if` 依赖 `github.event.label.name == 'ci:adversarial'`；
- GitHub 只派发 `types` 里列出的 `pull_request` 事件类型。于是"打标签"根本不产生 run，job 级 `if` 永远没有机会被求值——该通道从未触发过；
- 同一文件里两处注释互相打脸：文件头声称 `labeled` 用于手动触发对抗探针，`adversarial` job 上方又写"触发类型里根本没有 labeled"。

本轮把 `labeled` 加进 `types`，并**同时收窄副作用**，避免"打个标签"变成把整个矩阵取消重跑：

1. `concurrency.group` 带上了标签名，`cancel-in-progress` 只在"本次 run 不是标签触发"时为真 → 标签 run 独立成组、且不取消别人；push / synchronize 仍保留"新提交取消旧 run"的语义。
2. 常规 job（`test` / `test-dcevm` / `p05-probe` / `build-jars` / `verify-macos` / `verify-windows`）的 `if` 都加了"标签名为空"的前置判定 → 标签 run 只跑 `build-native` + `adversarial`。
3. `adversarial` job 自己的 `if` **没有改动**：它的三条触发通道（nightly / 手动 dispatch / 标签）按设计保留。

**成本口径**：加标签只多跑 `build-native` + `adversarial` 两个 job（矩阵 job 被前置判定挡掉）。本文件**不给时长数字**——我没有 CI runner 上的同轮次实测读数，各探针自身耗时见 `tests/adversarial/*/README.md`；凭本地读数折算 CI 时长属于跨口径拼接，按仓库"数据汇报铁律"不做。

## 5. 人工补救路径（三步，按设计必须由人加标签）

门禁**不自动**加标签：自动加会让每次改 `core/**` 的 PR 都静默承担对抗探针的成本，把"贵但必要"的判断降级成默认行为。流程固定为三步：

1. 门禁变红，日志里出现 `core/** changed but the adversarial job did not run (result=skipped)` → 给 PR 加标签：
   `gh pr edit <PR 号> --add-label ci:adversarial`
2. 该操作会派发一次新的 workflow run，其中 `adversarial` job 真正执行（另一条通道是维护者手动 `workflow_dispatch`，或等 nightly 结果——但 nightly 属主分支日程，**不计入任何具体 PR 的门禁**）。
3. 等 `adversarial` 变绿后，同一次 run 里的 `core-pr-adversarial-gate` 会重算并转绿；此时门禁通过。

注意：移除标签不会追溯撤销已经产生的绿，但只要 PR 再有新提交（`synchronize`），门禁就会因为没有标签而重新变红——这是有意的，避免"打完标签就跑一次、之后随便改"。

## 6. 机器校验：一条命令，不跑 CI

```bash
python3 .github/workflows/verify-ci-gate.py
```

退出码 0 才算通过。它做三件事：

1. **结构断言**：门禁 job 存在；`needs` 含 `adversarial`；`if` 含 `always()` 且不含 `success()`；job 与 workflow 都没有 `paths` 过滤；门禁的每个步骤都不带 `if:`；`scope` 步用 `^core/` 判据；`verdict` 步同时出现 `success` 与 `skipped`；`on.pull_request.types` 含 `labeled`；`adversarial` 的 `if` 仍按标签名判定；`concurrency` 的 group / cancel 都依赖标签名；六个常规 job 的 `if` 都含"标签名为空"判定。
2. **行为断言**（把 YAML 里的步骤正文抽出来**真跑**，不是比对文本）：
   - `scope` 步在一个临时 git 仓库里跑三种 diff：只改 `docs/**` → `core_changed=false`；改 `core/testseam/**` → `true`；改 `core/src/**` → `true`；再用一个不可达的 base SHA → **必须非零退出**（fail-closed）；
   - `verdict` 步按 §1 判定表跑六种组合：`true+skipped` fail、`true+success` pass、`false+skipped` pass、`true+cancelled` fail、`true+failure` fail、`unknown+success` fail；每个 fail 用例还要求真的打印 `::error::` 注解。
3. **负向对照**（反空转）：把 ci.yml 逐份复制并注入六个已知缺陷（见下表），校验器**必须拒绝全部六份**。一个从不喊红的审计不算审计：这一步保证校验器本身有牙，而不是"文本里出现了 `always()` 就算过"。

六档负向变异**已内建**在同一命令里（校验器每次都会构造这六份坏 YAML 并要求自己拒绝它们），因此它们不是可选步骤：

| 注入的缺陷 | 校验器反应 |
|:--|:--|
| `verdict` 把 `skipped` 当通过 | 行为断言红：`expected exit non-zero (fail), got 0` |
| `if` 用 `success()` 取代 `always()` | 结构断言红：`must use always()` + `must not use success()` |
| 给 `on.pull_request` 加 `paths` | 结构断言红：必需检查会停在 Expected |
| `cancel-in-progress` 改回恒 `true` | 结构断言红：标签 run 会取消常规 run |
| `types` 去掉 `labeled` | 结构断言红：补救路径变成死路 |
| 常规 job 去掉"标签名为空"判定 | 结构断言红：打标签会重跑五腿矩阵 |

## 7. 分支保护：需要人工开启（本仓库设置，不在 workflow 文件里）

workflow 只负责"跑起来并给出退出码"；"这个 job 不绿就不许合并"是**仓库分支保护设置**，任何 workflow 文件都改不了它。请仓库管理员在 GitHub 上对默认分支（或 `feat/*` 的合流目标）执行：

```bash
# 1) 先确认这个检查名在最近一次 PR run 里出现过（名字必须逐字一致，含括号）
gh api repos/:owner/:repo/commits/<PR head sha>/check-runs \
  --jq '.check_runs[].name' | grep 'Core PR Adversarial Gate'

# 2) 把它加进必需检查（保留已有的 required checks，不要覆盖）
gh api -X PATCH repos/:owner/:repo/branches/main/protection/required_status_checks \
  -f strict=true \
  -F 'contexts[]=Core PR Adversarial Gate (core/** needs a real probe run)'
```

人工步骤的判据：设置完成后，一个故意改 `core/**` 且不带标签的 PR 必须显示红色且"Merge"按钮不可点。**本文件不声称该设置已经生效**——它取决于仓库管理员的操作，与 workflow 内容无关。

## 8. 边界

- **只判 `core/**`**（含 `core/testseam/**`）。`api/**`、`plugin-*/**`、`gradle-plugin/**`、`tests/build.gradle` 等同样会影响探针有效性的路径，本门禁**不**覆盖；要扩面就改 `scope` 步的 `^core/` 正则为一条显式路径清单，并同步 §1 判定表与 §6 断言。
- 门禁只看**同一 workflow run 内**的 `needs.adversarial.result`，不查历史 run、不查 nightly：跨 run 复用旧绿等于用过期证据放行。
- `push` 事件不跑门禁 job（`if` 限定 `pull_request`）：合流后的主分支 push 由常规矩阵与 nightly 覆盖。
- 门禁不判断探针**内容**是否充分（那是探针自身的验收口径），只判断"真跑过且成功"这个事实。
