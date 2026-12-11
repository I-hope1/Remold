# 战报 · 战役 battle-20261211044823-ab0c

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-11T04:57:32.100Z · 阶段 reported · 基线 main@480e2ed2db33 · 证据 9 条（已作废 0）

## 1. 目标
正式版本缺 Gradle Plugin Portal 凭据时必须硬失败、不得静默降级为部分发布：确认 GRADLE_PUBLISH_KEY 与 GRADLE_PUBLISH_SECRET 在仓库中的存在性（只报告 present/missing，绝不读取或输出值），把 release.yml 中正式发布路径的凭据缺失从 notice+exit 0 改为 ::error+exit 1（prerelease 的跳过语义仍留在 step 级 if:，使两种情况在 step 结论上可区分），在 verify-ci-gate.py 增加对应断言与负对照（把 exit 1 改回 exit 0 必须被拒绝），并把规则记入 docs/adversarial/52-release-gate.md。不改产品代码与产品字节，不改 build-stamp schema，不改 required check 名称，不推任何 tag，不创建正式发布。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| G1 | G1 正式 tag 缺 Portal 凭据 → 硬失败（含断言与负对照） | high | merged | 1 | 5/5 | 0 | 2/2 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| - | (无改动) | - | - |

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| Q1 | 正式 tag 路径缺 Portal 凭据时发布必须硬失败；prerelease 仍可在 if: 处跳过；把硬失败改回静默跳过会被自动检查拒绝 | 202612110448, 202612110449, 202612110453, 202612110457 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| G1 | .github/workflows/release.yml:             echo "::error::configure both reposit…<br>.github/workflows/verify-ci-gate.py:         v.check(re.search(r"if \[ -z \"\$GR… | CI GATE FAILED (1 violation(s))<br>TypeError: Violations.check() takes 3 positional arguments but 4 were given | Q1 |
| G1 | .github/workflows/verify-ci-gate.py:         v.check(re.search(r"if \[ -z \"\$GR… | CI GATE FAILED (1 violation(s)) | Q1 |

## 4. 实证台账（压缩）
- [ev-20261211044857-a438] probe 批次 G1 · exit 0 · PASS · stdout 6b449edcb5a1
- [ev-20261211044902-fc4a] probe 批次 G1 · exit 0 · PASS · stdout 8af2f5dd0274
- [mut-20261211044906-3936] mutation 批次 G1 · killed · 基线 0 → 变异 1 · 不变量 Q1
- [mut-20261211044918-3cb8] mutation 批次 G1 · killed · 基线 0 → 变异 1 · 不变量 Q1
- [ev-20261211045339-f8e8] probe 批次 G1 · exit 0 · PASS · stdout ba4f569266e0
- [mrg-20261211045344-1ed4] merge 批次 G1 · OK · 06dd159
- [ev-20261211045348-7239] probe 批次 G1 · exit 0 · PASS · stdout a28a660d567d
- [ev-20261211045349-93ef] probe 批次 G1 · exit 0 · PASS · stdout bf818c21d01a
- [ev-20261211045709-9901] probe 批次 - · exit 0 · PASS · stdout fe68138e968c

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (10)
- **Portal 凭据存在性：两个 secret 均 present**（`GRADLE_PUBLISH_KEY`、`GRADLE_PUBLISH_SECRET`；只核对名称，**未读取、未输出任何值**）。因此正式发布不会走到硬失败的缺凭据分支——但那不等于可以保留静默跳过。
- **正式 tag 路径缺凭据 ⇒ 硬失败**：`Plugin Portal` 那一步只在正式路径被执行到（prerelease 与 `dry_run` 在 step 级 `if:` 处被拦掉），所以"走到这里却没凭据"= **部分发布**（GitHub Release 成功、Portal 无对应版本、整次发布看起来是绿的）。改动后该分支 `::error::` + **`exit 1`**，并写明两条出路（补两个 secret，或显式删掉这一步并留下决策记录）。
- **四态矩阵实测（从工作流 YAML 里抽出该步的 shell 直接跑）**：正式 tag 且无凭据 ⇒ **rc=1**（两条 `::error::`）；正式 tag 且只有一半凭据 ⇒ **rc=1**；prerelease ⇒ **该步被 `if:` 排除，根本不查凭据**（`is_prerelease != 'true'` 命中）；Portal 上已有该版本 ⇒ **rc=0**（既有幂等跳过保留）。**①②两个方向都测了**，不是只测"缺凭据变红"。
- **"跳过"与"失败"的区分是结构性的**：判据不是 `secrets.X != ''` 的 job 级 `if:`（那会让 job **skipped**，而 skipped 在 GitHub 上不等于失败），而是 **job 照常运行 + step 内显式检查空值 + `exit 1`** ⇒ 结论是 `failure` 而非 `skipped`。
- **`verify-ci-gate.py` 31 → 32 条负对照**：新增"正式 tag 静默容忍缺凭据"（把 `exit 1` 改回 `exit 0`）必须被拒绝，实测由**它自己那条断言**拒绝：`release.yml: the Plugin Portal step does not exit 1 when its credentials are missing`。
- **变异 2/2 KILLED，但第一次尝试要如实记账**：trial 1 把 `notice+exit 0` 放回去 ⇒ `CI GATE FAILED`；trial 2 第一次用错误的改写把断言改成 `v.check(True, msg, extra)` ⇒ 报 **TypeError**，那是**偶然红**（改坏了 Python 语法，不是判据起作用），**不证明任何区分力**；因此**重做**了一次干净改写（把整条断言删成 `pass`）⇒ `CI GATE FAILED (1 violation(s))`。两次都按原字节恢复。
- **本批没有新增 tag，没有创建正式发布。** 正式 `v0.3.0` 仍需单独审批。
- **一处流程修正要交代**：这批的改动先落在了集成分支 `feat/release-portal-guard` 上（commit `76d4609`），若照原样拉起批次分支会得到**空 diff**（AGENTS.md §10.8 明令禁止的 NOOP_BRANCH 形态）。处理：把 commit 重写到批次分支（`2f61e5f`），并把战役基线从 `feat/release-portal-guard@76d4609` 改为 `main@480e2ed` ⇒ 批次分支相对基线有真实提交。
- **`battle_merge` 的 integration 模式在基线未 checkout 时用 CAS `update-ref` 更新本地 `main`**（结果是本地 `main` 前进了 1 个提交）。已把合并提交挂到特性分支 `feat/release-portal-guard@06dd159` 并把本地 `main` 退回 `origin/main@480e2ed` ⇒ **仍走 PR 进 main**，不直接推 main。
- **未验证**：该硬失败只在本地用抽出的 shell 验证过，**尚未在真实 tag 事件中触发过**（要触发需要"正式 tag + 缺凭据"，而两个 secret 都存在）——本轮不制造这种事故。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
