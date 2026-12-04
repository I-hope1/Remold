# CI-X01 失败告警、防静默退化与分层生效验证清单

> **文档类型**：实测记录（本文登记读数与方案；机制状态以 [`docs/status.md`](../status.md) 为准）
>
> **实现状态：本文只到方案与清单，未改 `.github/workflows/*.yml`、未扩展 `verify-ci-gate.py`。**
> 现状实测：`python3 .github/workflows/verify-ci-gate.py` → `CI GATE OK`，**7 条**反向对照全部被拒
> （详见 §1 与 §1.1 的版本差）。本批未新增 workflow job。

## 1. 现状自检能力（实测）

`verify-ci-gate.py`（519 行）已具备结构 + 行为两层校验，并含 7 条**负向对照**（把错误写法注入副本后必须被拒）：

| # | 注入的错误 | 对应不变量 |
|:--|:--|:--|
| 1 | verdict 把 `skipped` 当作 pass | 防"跳过即放行" |
| 2 | `pull_request.types` 不含 `labeled` | `ci:adversarial` 通道必须真的能派发 |
| 3 | gate 的 `if:` 不含 `always()` | 必需检查 skipped ≠ 失败 |
| 4 | workflow 级 `paths:` 过滤 | 不产生 run ⇒ 永远 pending |
| 5 | `cancel-in-progress` 恒为 true | labeled run 不能被常规 run 取消 |
| 6 | 常规 job 缺 label 守卫 | 打标签不得触发整个矩阵 |
| 7 | `adversarial.if` 读 `event.label.name` 而非 PR label 数组 | 事件字段选错 |

### 1.1 版本差（本批实测，留痕）

本批在**陈旧 base** 上跑出的读数是 **7 条**负对照（`CI GATE OK`，exit 0）；而 `feat/ci-x01-layered`
（C2B，`8d9caa5`）上的现网版本是 **17 条**（`--controls` 实测 exit 0）。同一命令、两个数字
（在 `8d9caa5` 上复测：`CI GATE OK … 17 negative controls rejected`，exit 0），差别只在代码版本——**这说明"命令通过"不能证明"跑的是最新那版自检"**，与 AF-X01 那条新鲜度门是同一类病：
判据必须能回答"我跑的是哪份产物"。后续批次的读数请连同 base sha 一起记。

这套自检是 X6 的**已有基础**，但**还缺一条**：目前没有任何对照防"PR 改动 workflow 缩小自身必需检查范围"，
见 §3。

## 2. 失败告警：单一 Issue（X5）

**方案**：定时/标签层的失败与 INCONCLUSIVE 汇总进**同一个长期 Issue**（标题固定，如 `CI: nightly adversarial
digest`），每次运行**更新正文**而不是新建——检索键用固定标题 `in:title` + `author:github-actions[bot]`，
命中则 `PATCH` 该 Issue，未命中才 `POST` 建一次。

要点：
- **幂等键**必须是"固定标题 + bot 作者"，不能用运行 id 或日期——否则每天一个 Issue。
- 正文写**最近一次**结果，历史留在 Issue 评论（每次运行 append 一条评论），避免正文无限增长。
- Issue **不关闭**（它是看板不是任务），关闭语义留给人工。
- 告警只覆盖**定时/标签层**：PR Fast Gate 失败靠 PR 检查变红，不额外开 Issue，否则同一失败两条通道。

## 3. 报告五态（X5）与"INCONCLUSIVE 不计入通过率"

必须区分、且**不得互相折叠**：

| 态 | 含义 | 计入通过率 | 计入失败 |
|:--|:--|:--|:--|
| `PASS` | 跑通且判定为真 | 是（分子） | — |
| `FAIL` | 跑通且判定为假 | 是（分母） | 是 |
| `INCONCLUSIVE` | 跑了但**无法判定**（如新鲜度门对不上、产物不可证） | **否**（不进分母） | 否（但进告警正文） |
| `ENV_UNCOVERED` | 环境本身不具备（缺 JBR/DCEVM/平台） | 否 | 否（进正文，标覆盖缺口） |
| `PROBE_UNREACHABLE` | 探针入口都到不了（编译失败、依赖缺失） | 否 | **是**（这是基础设施坏，不是"没覆盖"） |

两条判定纪律：
1. **`INCONCLUSIVE` 既不算过也不算挂**，单独一栏展示——把它算进通过率就是虚增，把它算进失败率则会诱使
   大家去"降低门槛让它变 PASS"。
2. **`PROBE_UNREACHABLE` 与 `ENV_UNCOVERED` 必须分开**：前者是"本该能跑却跑不起来"（要修），
   后者是"这批环境本来就没有"（登记即可）。二者合并会让基础设施故障长期沉在"环境限制"里。

## 4. 防"PR 改 workflow 缩小自身必需检查"（X6）

这是当前**唯一的真空白**。`verify-ci-gate.py` 校验的是 workflow 的**结构正确性**，不校验"这次改动是否
削弱了必需检查"。建议补三条负向对照（加进 `verify-ci-gate.py` 的 mutation 列表）：

1. **删除或跳过必需 job**：把 Fast Gate job 的 `if:` 改成恒 false，或整段删除 → 必须被拒。
   判据：必需 job 的**存在性**与其 `if:` 字符串都在允许集合内。
2. **缩小触发面**：`pull_request.types` 删掉 `opened`/`synchronize`（只留 `labeled`）→ 必须被拒。
   判据：必需 job 依赖的触发类型集合是**允许集合的超集**。
3. **判定步骤空转**：gate job 的步骤里新增 `if:` 或 `continue-on-error: true` → 必须被拒。
   （现状 `:453-455` 的注释已写明"本 job 的步骤里没有任何 `if:`"，但**没有机器校验**。）

另加一条**自证规则**：任何改动 `.github/workflows/**` 或 `verify-ci-gate.py` 的 PR，必须同时跑
`verify-ci-gate.py`（含上述新增对照）作为必需检查——**改门的人不能自己不开门**。

## 5. 分层生效验证清单（人工一次性，不挂 CI）

分层改完后按序核验，每步给读数：

1. **保护规则已固化**：`gh api .../branches/main/protection` 非 404，且 `contexts` 含 Fast Gate 的名字。
   （**当前实测为 404 `Branch not protected`**——见 `docs/ci/ci-x01-inventory.md` §2，这一步目前必然不过。）
2. **日常 PR 只跑 Fast Gate**：开一个只改 `core/**` 的测试 PR，检查列表应只出现 Fast Gate 与既有常规 job，
   **不出现** `Adversarial Probes`。
3. **标签通道可用**：给同一 PR 打 `ci:adversarial` → `Adversarial Probes` 出现且跑全量；
   **不得**因此取消已有的 Fast Gate run（concurrency 分组）。
4. **必需检查不会被"跳过"骗过**：故意让 Fast Gate skipped（如临时改 `if:`）→ PR 必须**红**，不是 pending、不是绿。
5. **定时层独立**：`workflow_dispatch` 触发全量 → 不阻塞任何 PR；失败只进 §2 的单一 Issue。
6. **告警幂等**：连续两次失败 → 同一个 Issue 被更新两次，**Issue 数量不变**。
7. **五态可区分**：构造一次 `INCONCLUSIVE`（新鲜度门故意放陈旧 jar）→ 报告显示 INCONCLUSIVE，
   且**通过率分母不变**；再构造一次 `PROBE_UNREACHABLE` → 显示为失败而非"环境未覆盖"。

## 6. 本批未做（明确边界）

- 未新增告警 workflow YAML（§2 只是方案）。
- 未向 `verify-ci-gate.py` 添加 §4 的三条负向对照。
- 未固化 branch protection（§5 第 1 步实现的执行动作，属 Lead 侧）。
