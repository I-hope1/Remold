# 战报 · 战役 battle-20261204130730-dd2d

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-04T13:19:53.238Z · 阶段 reported · 基线 feat/carrier-stamp-gate@826e4ff35fe9 · 证据 14 条（已作废 1）

## 1. 目标
先做（②）把仍用 mtime 启发式的 Mixin 载体链迁移到 AF-X01 build-stamp 门：盘点是哪些载体仍在用 mtime（已知 mixin-capture），优先迁移 mixin-capture 及 MX-INV-3 实际调用的载体链；判定必须从「运行中实际加载产物」读 stamp（不读源码目录/不读预期构建目录）；stamp 缺失、产物定位不唯一、指纹不匹配一律 INCONCLUSIVE；至少加「陈旧 JAR / 缺失 stamp / 正常重建」三个反向对照；重跑原有 mutation 并逐条记录，保留旧 mtime 证据、不把旧结果追认成 stamp 已验证；不得为让 mutation 变 KILLED 改断言或预期。随后（①）只修风险 42 载体的目录权限残留（chmod 200 目录未还原导致 worktree 不可删），要求成功/失败/中断任何退出路径都还原并断言可删，不与产品代码改动混合。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| S1 | 载体 stamp 门迁移（只 Mixin 链）：mixin-capture 从 mtime 启发式改为 AF-X01 build-stamp 判定 + 三个反向对照 + 重跑原有 mutation | high | merged | 1 | 3/3 | 1 | 0/2 | ✓ |
| S2 | 风险 42 载体目录权限残留修复：任何退出路径都还原权限并确认可删，不动产品代码 | low | merged | 2 | 3/3 | 0 | 0/1 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| S1 | CHANGELOG.md | +15 / -0 |  |
| S1 | docs/adversarial/18-mixin-capture-stamp-gate.md | +100 / -0 |  |
| S1 | docs/status.md | +10 / -0 |  |
| S1 | tests/adversarial/mixin-capture/expect.sh | +8 / -6 | ⚠ 测试/构建/CI |
| S1 | tests/adversarial/mixin-capture/gate-control.sh | +122 / -0 | ⚠ 测试/构建/CI |
| S1 | tests/adversarial/mixin-capture/run.sh | +25 / -8 | ⚠ 测试/构建/CI |
| S1 | tests/adversarial/mixin-capture/src/MixinCaptureProbe.java | +51 / -0 | ⚠ 测试/构建/CI |
| S2 | docs/adversarial/17-r42-adversarial-and-coverage.md | +61 / -0 |  |
| S2 | tests/adversarial/r42-reader-coverage/run.sh | +59 / -3 | ⚠ 测试/构建/CI |
| S2 | tests/adversarial/r42-reader-coverage/src/remold/CoverageProbe.java | +145 / -5 | ⚠ 测试/构建/CI |

> ⚠ 有 6 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| G1 | 判定从运行中实际加载产物读 stamp（CodeSource 定位），不从源码目录或预期构建目录取证 | 202612041319 |
| G2 | stamp 缺失 / 产物定位不唯一 / 指纹不匹配 → INCONCLUSIVE，不得报 PASS 或 KILLED | 202612041319 |
| G3 | 保留旧 mtime 证据，不把旧结论追认成 stamp 已验证；重跑结果逐条记录 | 202612041319 |
| G4 | 三个反向对照（陈旧 JAR / 缺失 stamp / 正常重建）都必须有读数 | 202612041319 |
| G5 | 权限残留修复只动载体，任何退出路径（成功/失败/中断）都还原并确认可删 | 202612041311, 202612041312, 202612041319 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| - | 无有效击杀变异 | - | - |

## 4. 实证台账（压缩）
- [ev-20261204131138-dee1] probe 批次 S2 · exit 0 · PASS · stdout 3a62e7cded18
- [mut-20261204131145-7f4c] mutation 批次 S2 · error · 基线 0 → 变异 - · 不变量 G5
- [mut-20261204131221-1162] mutation 批次 S1 · inconclusive · 基线 1 → 变异 - · 不变量 C7,C8
- [ev-20261204131233-045c] probe 批次 S2 · exit 0 · PASS · stdout e3b0c44298fc
- [mut-20261204131254-dc36] mutation 批次 S1 · survived · 基线 0 → 变异 1 · 不变量 C7,C8
- [ev-20261204131452-99da] probe 批次 S1 · exit 0 · PASS · stdout 2f30d7df2687
- [ev-20261204131513-5dad] probe 批次 S1 · exit 0 · PASS · stdout 355ab362e015
- [ev-20261204131535-5afe] probe 批次 S1 · exit 0 · BASELINE · stdout c38977089ef2 · **已作废**（My own command appended a trailing `echo` and `git diff`, so the recorded exit code was the trailing command's 0 rather than the carrier's 1 — exactly the "trailing echo decides the exit code" pattern this batch is required to avoid. The readings in the log are still informative, but as an exit-code evidence record it is worthless; replaced by two clean records (carrier alone with expect_exit=1, and a separate product-diff probe).） · BASELINE（expect_exit=1，不计终态分母）
- [ev-20261204131600-f424] probe 批次 S1 · exit 1 · BASELINE · stdout 7bc6e235d71b · BASELINE（expect_exit=1，不计终态分母）
- [mrg-20261204131637-2408] merge 批次 S1 · OK · a0ea1ef
- [mrg-20261204131638-2206] merge 批次 S2 · OK · 7785cab
- [ev-20261204131704-2a80] probe 批次 S1 · exit 0 · PASS · stdout 355ab362e015
- [ev-20261204131714-d486] probe 批次 S2 · exit 0 · PASS · stdout 771f4a4153dd
- [ev-20261204131929-3495] probe 批次 - · exit 0 · PASS · stdout b2722777a2c3

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (11)
- **② 载体 stamp 门迁移：`mixin-capture` 现在判「运行中实际加载的产物」，判据只有一处实现**（复用 `tests/src/AgentFreshness`：`CodeSource` 定位 → 唯一 `-javaagent` 候选兜底 → 从**同一产物**读 `META-INF/remold-build-stamp` → 三条轴）。接入三处：探针内 `gate()`（行 JVM 内判自己加载的产物）、`run.sh` pre-flight（`--gate-only`，产出 `artefacts: … stamp=FRESH via=javaagent`）、行循环每行再判一次（行 JVM 的 classpath 多一段，判据必须跟着加载方走）。`gate()` **只返回 0/2、没有 1**——「产物判不了」不是行结论；`STALE`/`INCONCLUSIVE` 一律 `INV3B-INCONCLUSIVE` + `exit 3`。
- **mtime 盘点比派发时多一台（这是本批的意外收获）**：判「产品可信」的其实有**三台** —— `mixin-capture`（已迁）、**`pending-lifecycle:50`**（同形态，派发时漏了它）、`r42-reader-coverage:25`（归 S2）。只决定「何时重建自己探针」的不算：`anon-ambiguity`/`concurrency`/`initfix-cas`/`serialization-triage`（`src` vs `$B/.built`）、`mixin-at`（自建 agent.jar + 类哨兵）、`agent-freshness`（门本体）。**剩余两台是明确债务，未迁移。**
- **三个反向对照各自打到不同的轴（reason 互不相同，这是关键）**：`fresh`→`FRESH`/0/`match`；①陈旧指纹→`STALE`/2/**`sources`**；②剥掉 stamp→`INCONCLUSIVE`/2/**`stamp-missing`**（「没有 stamp」≠「默认最新」）；③**坏副本作 `-javaagent`、好 jar 原地不动留在期望路径**→`STALE`/2/**`product`**。**只有第三条能排除「门信任期望路径」**——若门读的是期望路径，这行必是 FRESH。
- **一条必须留档的覆盖边界（本批最重要的诚实点）**：三个变异 trial 的 `artefacts:` 全是 `stamp=FRESH`，而 jar sha 三轮**恒为 `4c66eeff…`** —— **变异在 `plugin-mixin` 里，stamp 根本看不见它**。所以这三条的新鲜度实际由 mtime 哨兵 + 构建触发保证，**不能表述为「已被 stamp 验证」**。stamp 覆盖面目前只有 `api/src`+`core/src`；要把 `plugin-mixin`/`tests` 的 class 目录纳入，需要同时改 `build.gradle` 与 `AgentFreshness`，**本批未做**。
- **旧结论的两处更正（不是变红，是「归因作废」）**：旧记的 `MX-INV-3 M1/M3 killed（exit 1）` 在 `mixin-capture` 上**不可归因** —— 裸 JVM 下三行本来就 RED、`--strict` 基线退出码本身就是 1，**在红上判红不算击杀**。改用**绿行** `capture-lifecycle`（基线 exit 0）作 oracle 重跑：**M1 队列不排空 KILLED**（行 RED/MISMATCH）、**M2 同字节重试 SURVIVED**（与旧一致，旧文档已诚实登记为弱测试）、**M3 重复追加 KILLED**，但**变红点是 `check.7`「capture list is drained after the rounds」，不是旧文档写的 `delta=2`**（`check.3` 那次仍 PASS）。需要降级的是旧 M1/M3 的**归因**，不是「新测成立」。
- **`expect.sh` 语义收紧**：从旧的 `grep 'INCONCLUSIVE: .*newer than'` 换成「`artefacts: … stamp=FRESH via=` 存在」+「全日志**无任何** `INV3B-INCONCLUSIVE`」——**任何拒判理由都算不合格**，比旧版严格。行期望不变（3 RED + `capture-lifecycle` GREEN）。
- **① 权限残留修复（S2）：真事故，已修**。残留形态：`results/work/unreadable-root/broken-root/r42cov`（`d-w-------`），`rm -rf` 直接被拒，**我合流风险 42 时因此手工 chmod 才清**。修法四层：①探针每次 chmod 前 `harden(path)` 登记；②**shutdown hook** 还原登记路径并删 work 树 → 正常/非零/未捕获异常/信号同一出口；③还原**必须先直接 chmod 登记路径再 walk**（不可读目录本身 walk 不进去，只靠 walk 会静默失败——这是第一版不生效的原因）；④`run.sh` 三重保险：开跑前先修复（补 SIGKILL 洞）+ `trap EXIT/INT/TERM` + 每场景后断言 work 目录已消失，残留即 `RESIDUE` 且 exit 非 0；且**不触碰 work 树之上的祖先目录**（第一版曾误打 `/home`、`/tmp`，已去掉）。
- **S2 的红基线是真实复现**：把基线 `826e4ff` 的载体抽到 `/tmp` 跑 → **exit 0 却留下非可写 `broken-root/r42cov`、`rm -rf` 失败**（`ev-20261204131233-045c`）。修复后：`run.sh --strict` → 0、七场景 GREEN、无残留；退出路径实测 —— 未知 mode → exit 1 + `cleanup=ok removal=absent`；**SIGTERM** → 权限还原、目录消失；**SIGKILL**（hook 不可能运行）→ 残留 1 个目录，由下一次 `run.sh` 开跑前的修复清掉。
- **S2 的两个残余风险**：①**SIGKILL 只能靠「下一次运行修复」**——POSIX 下无可行的 hook，已用红基线+实测覆盖；②`chmod` 物理兜底假定 POSIX shell（载体本就依赖 JBR + bash）。③该载体仍未接入 CI（沿用既有记录）。
- **两处自我更正（都是我这条线的老毛病）**：①S2 的 `battle_mutation` **被工具拒绝**（不许对 `tests/` 做变异）→ `mut-…131145-7f4c` 0/0 未执行，本批 `require_mutation:false` 成立，负向对照由**红基线**承担；②S1 执行者自己踩了「尾部 `echo` 吞退出码」，已作废该证据并拆成「载体单跑 `expect_exit:1`」+「产品 diff 独立核对」两条干净记录。
- **未做（明确列出，不许当成已完成）**：①`pending-lifecycle` 与 `r42-reader-coverage` 两台仍用 mtime；②stamp 不覆盖 `plugin-mixin`/`tests` 的 class 目录，因此**本批没有「变异在 stamp 门下被击杀」的读数**，只有「载体的判据在 stamp 门下工作」的读数；③载体裸 JVM 的已知红（风险 41/42）未变；④`MX-X02`/`MX-INV-3` 仍挂 `[未真机验证]`。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
