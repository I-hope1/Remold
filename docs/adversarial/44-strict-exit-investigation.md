# `--strict` 退出码 1→0：根因调查

> **文档类型**：审计记录（实现状态与风险登记见 [`docs/status.md`](../../status.md)）

VERDICT NOT-REPRODUCED

## 1. 现象与历史取证

`docs/adversarial/43-mxin3-ledger-review.md:158` 登记：某对抗载体 `--strict` 此前 `exit 1`、后续变为 `exit 0`，成因未定位，
列为「验证基础设施异常」。**该行没有点名载体**，因此先做载体筛选，不假定是哪一个。

带 `--strict` 的载体（`grep -l strict tests/adversarial/*/run.sh`）：`agent-freshness`、`anon-ambiguity`、`anon-bulk`、
`initfix-batch`、`initfix-cas`、`initfix-heap`、`mixin-at`、`mixin-capture`、`pending-lifecycle`、`plugin-stamp`。

本轮**只审计了 `pending-lifecycle/run.sh`**（首选嫌疑），其余九个**未审计**。`git log --oneline -- tests/adversarial/pending-lifecycle/run.sh`：

| commit | 说明 |
|:--|:--|
| `4f7a03b` | `test(plugin-stamp): acceptance matrix …, and one gate for every carrier` |
| `9b2c19a` | `test(pending-lifecycle): judge the loaded product by its build stamp, not by mtimes` |
| `114fb38` | `fix(initfix): keep the debt of a replaced pending patch` |
| `475fea7` | `test(adversarial): add IF-X11 pending-lifecycle probe` |

**未做** `git log -p` 的逐行 diff 对账，因此「1→0 发生在哪个 commit」**未定位**。

## 2. 六问逐项读数（范围：`pending-lifecycle`）

| # | 问题 | 读数 |
|:--|:--|:--|
| 1 | `--strict` 实际参数与被选 ROWS | `--strict` 只置 `STRICT=1`（`:33`）；行由 `SCRIPT_MODES` 决定（`:137`，16 行固定的 mode 表）；`--only` 用于单行。**本轮未实际执行**任何 row |
| 2 | 每条 ROW 是否真的执行 | **未执行**（本轮未跑该载体）。静态读码：`for mode in $SCRIPT_MODES`（`:185`）逐行独立子 JVM，`rows` 计数在 `:212` |
| 3 | 子进程退出码与聚合 | `rc=$?`（`:192`）紧接 `timeout … java …`；映射为 `OK/MISMATCH/INCONCLUSIVE/TIMEOUT/HARNESS/CRASH`（`:198-206`）；`worst` 聚合（`:214-218`）；末行 `exit "$worst"`（`:230`）。**读码未见 `$?` 被中间命令覆盖** |
| 4 | `NOT_CONSTRUCTED`/`INCONCLUSIVE` 是否被当成 0 | 该载体用 `INCONCLUSIVE` ⇒ `worst=3`（`:216`），`--strict` 下 `exit 3`。**未被折成 0** |
| 5 | **静默跳过**（row 未执行而聚合仍打印结论） | **该载体有三道守卫**：`:126` 探针没列出行 ⇒ `PENDING-FAIL`；`:139-140` 探针行与脚本行不一致 ⇒ `PENDING-FAIL`；`:145-152` 未知 `--only` ⇒ 列出已知行并 `exit 2`。**未发现本载体存在静默跳过** |
| 6 | 管道/子脚本/错误处理吞码 | 未发现 `| tee`、`|| true`、`local x=$(...)` 后取 `$?` 的写法；`set -u` 无 `set -e`，但每条关键路径显式 `exit 3/1/2` |

## 3. 聚合器逻辑复述（`pending-lifecycle/run.sh`）

1. `SCRIPT_MODES` 是**脚本侧**声明的行表（`:137`）；探针侧的行表在 `:139` 与脚本比对，不等即 `PENDING-FAIL`；
2. 每行起独立子 JVM（`:190`），`rc=$?`（`:192`），`rc` → `verdict` 映射（`:198-206`）；
3. `OK` 不进 `worst`；`INCONCLUSIVE` ⇒ `worst=min(worst,3)`；其它 ⇒ `worst=1`（`:214-218`）；
4. `--strict` 分支与常规分支**都** `exit "$worst"`（`:228-230`）——在本载体里 `--strict` **不改变退出码语义**。

结论：**在本载体的阅读层面，没有「1 变 0」的通路**。所以若历史现象发生在它身上，成因只能是「被测行为变了」（第 1 类）
或「载体被改过」（第 2 类），**不是**判定松弛（第 3 类）。

## 4. 根因判断

**未能给出根因。** 已确认的范围是：`pending-lifecycle` 的聚合器在退出码、`INCONCLUSIVE` 传播、未知行、空行表四点上
**都没有**把失败折成 pass 的路径。**未确认**的是：历史现象究竟发生在哪个载体、哪个 commit，以及当时的实际退出码。
在唯一候选被读码排除的情况下，把结论写成「某类机制导致」会是猜测。

## 5. 非零保证与破坏对照

NONZERO-GUARANTEE 对 `pending-lifecycle`：当任一行子进程退出码不是 0（`MISMATCH`/`TIMEOUT`/`HARNESS`/`CRASH`），或任一行给出 `INCONCLUSIVE`，或探针行表与脚本行表不一致，或 `--only` 指向未知行时，`--strict` 必然返回非零（分别为 1、3、1、2）。

**破坏对照：未执行。** 计划做法（下一轮）：复制载体到 `tests/adversarial/strict-probe/`，把某一行声明值改成与观测相反（**只改副本**），
断言 `--strict` 返回非零；再保留该红证据、不合并。**未执行的原因**：每个 row 是独立 JBR 子 JVM 且需先构建 agent 产物，
本会话剩余预算不足以完成构建 + 跑全套；**在未跑之前，上面这行保证只是读码结论，不是实测结论**。

## 6. 未覆盖与残留不确定

| # | 未覆盖 | 缺什么 |
|:--|:--|:--|
| 1 | 其余九个带 `--strict` 的载体 | 逐个读码 + 逐个跑 |
| 2 | 「1→0」发生在哪个 commit | `git log -p --follow` 对账 + 在独立 worktree checkout 旧版脚本实跑 |
| 3 | 破坏对照实测 | 一次完整构建 + 一轮 JBR 子进程 |
| 4 | **跨轮可比性** | 若该现象前后跨了 build-stamp/产物身份改动，两轮的 stamp 指纹不同则「1→0」**不可跨轮比较**，只能各自成立；本轮**未记录当轮 stamp 指纹**（未构建产物） |
| 5 | 第 1/2/3 三类原因的判别 | 需要「变异前基线仍红」的反证与载体历史 diff；本轮只有第 3 类的读码排除 |

## 7. 结论

VERDICT NOT_REPRODUCED

缺口集中在两处：历史现象未锁定到具体载体/commit（`43-…md:158` 本身没有点名），以及破坏对照未实测。
**已排除**的只有一点，且只对 `pending-lifecycle` 成立：该载体的聚合器没有把非零折成 0 的通路。

## 8. 复现

```
git log --oneline -- tests/adversarial/pending-lifecycle/run.sh
grep -n "SCRIPT_MODES\|ONLY\|worst\|exit" tests/adversarial/pending-lifecycle/run.sh
bash tests/adversarial/pending-lifecycle/run.sh --strict    # 需要 JBR_HOME=/opt/idea/jbr 与已构建的 agent 产物
```
