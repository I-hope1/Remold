# 战报 · 战役 battle-20261205074251-b1ac

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-05T07:57:46.778Z · 阶段 reported · 基线 feat/mxin3-r2@821d0352af7f · 证据 7 条（已作废 0）

## 1. 目标
MX-INV-3-R2 收尾批：①M3 定档——沿生产调用链确认 BLOCKED 所有者（plugin-mixin MixinInnerClassHotSwap）与写入条件，判定 N1 里 clearBlocked 短路在两 Oracle 下均存活是弱测试还是结构上不可达，给源码位置级证据，定档 SURVIVED-OBSERVABLE 或 SURVIVED-STRUCTURAL-UNREACHABLE，不得为击杀改产品语义；②重复追加定档 EQUIVALENT，用容器语义（PENDING=LinkedHashSet）+ 独立行为 Oracle（同一捕获点重复 addAll 后队列大小/批次次数不变）证明去重，保留 batch 翻倍变异的既有 KILLED；③C1–C8 契约矩阵：C1/C3/C4/C5 复核现有证据不追认，C2/C6/C7/C8 逐条识别缺失路径/Oracle/环境，新增测试独立映射一条契约且有独立行为 Oracle、在真实 Mixin 会话与真实 JVM 路径上跑，未覆盖即 INCONCLUSIVE；④修复 writePluginDirStamp 无 declared output 且只被 jar 依赖导致 compileJava 重跑时目录 stamp 被清、载体 exit 3 的构建缺陷，需红基线→修复→绿且不削弱 verifyPluginStamp；⑤产出统一矩阵文档（mutation 七档 KILLED / SURVIVED-OBSERVABLE / SURVIVED-STRUCTURAL-UNREACHABLE / EQUIVALENT / NOT_CONSTRUCTED / NOT_EXECUTED / INCONCLUSIVE 严格区分，禁止后四档合并成 KILLED/PASS）+ C1–C8 契约矩阵 + 产物 stamp/class SHA + 风险与剩余边界 + plan.tsv。JBR 21.0.8 上执行，JBR 17 阻塞不算失败也不得用 21 冒充 17；不得把 NOT_CONSTRUCTED 写成 KILLED；agent jar 字节不可复现（同 HEAD 两次 --rerun 得不同 sha256）须定位成因或明确未取到。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| N3 | N3 M3 定档 + 重复追加 EQUIVALENT + C1–C8 契约矩阵 + dir stamp 构建保障修复 + 统一矩阵/plan.tsv | high | merged | 3 | 5/5 | 0 | 0/0 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| N3 | docs/adversarial/30-mxin3-r2-contracts.md | +192 / -0 |  |
| N3 | docs/adversarial/30-plan.tsv | +21 / -0 |  |
| N3 | plugin-mixin/build.gradle | +13 / -0 | ⚠ 测试/构建/CI |
| N3 | tests/adversarial/mixin-capture/src/MixinCaptureProbe.java | +9 / -0 | ⚠ 测试/构建/CI |

> ⚠ 有 2 个测试/构建/CI 相关文件被改动：主指挥官应追问是否削弱了断言或门禁（diffStat 只陈述事实，不做裁决）。

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| C1 | M3 定档有源码级证据（BLOCKED 所有者/写入条件/载体能否到达），两类存活（可观测弱测试 vs 结构不可达）区分清楚 | 202612050757 |
| C2 | 重复追加登记 EQUIVALENT 并用独立 Oracle 证明去重；batch 翻倍变异的 KILLED 保留 | 202612050757 |
| C3 | C1–C8 每条有明确证据状态（含 INCONCLUSIVE）；dir stamp 缺陷红转绿且未削弱门；统一矩阵与 plan.tsv 落地 | 202612050757 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| - | 无有效击杀变异 | - | - |

## 4. 实证台账（压缩）
- [ev-20261205075143-caf2] probe 批次 N3 · exit 0 · PASS · stdout c60be85ad2ec
- [ev-20261205075317-9a62] probe 批次 N3 · exit 0 · PASS · stdout 09602c35dba4
- [ev-20261205075333-e180] probe 批次 N3 · exit 0 · PASS · stdout 04a175117747
- [mrg-20261205075410-0693] merge 批次 N3 · OK · 8aff305
- [ev-20261205075415-f554] probe 批次 N3 · exit 0 · PASS · stdout 06e8eacedbec
- [ev-20261205075415-df09] probe 批次 N3 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205075727-4c5b] probe 批次 - · exit 0 · PASS · stdout f69108565e2d

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (9)
- **M3 定档 = SURVIVED-STRUCTURAL-UNREACHABLE（不是弱测试，也不是 EQUIVALENT）**，论证是源码链 + 读数双支撑：`BLOCKED` 定义在 `MixinInnerClassHotSwap:83`，**唯一写入点 `blockHost :739` 只被 `redefineSyntheticSafely` 内部拒绝分支调用**；该函数前提 `:562` → **`:564 若 `live == null` 直接 `return false`，先返回、不写 `BLOCKED`**。载体实测（reject-only，本轮产物）：`reject.redefineDynamic=false`、**`reject.blocked.target=false`**、**`reject.gateRejected=0`** ⇒ **载体拒绝时 `BLOCKED` 从未被写入**，所以短路 `clearBlocked` 是 no-op。**不是 OBSERVABLE**：若写过，同轮 `isBlocked` 必为真且 `GATE_REJECTED≥1`，两个读数都是零；**不是 EQUIVALENT**：分支当前不可达，连「执行一次无效果」都不成立，记 EQUIVALENT 会让后人以为「这条清除逻辑已被证明多余」。
- **重复追加按两栏登记，没有笼统写 EQUIVALENT** —— 这是评审提醒直接生效的结果：**内容等价 = 已证**（`PENDING` 是 `LinkedHashSet` `:74`、`PENDING_INNER` 值域亦然 `:84/:507`，变异后 `pending.after` 未翻倍）；**执行次数等价 = 已证（实测）**（同一捕获点 `addAll` 写两遍后，`capture-lifecycle` 仍 `new.redefinitions` 差 **1**、`same=1/1`、`handler@` 每次调用一次、exit 0；锚类 sha `85579cc0…→db87f530…` 证明量到新产物，恢复后 `git diff` 0 行）。**与旧 KILLED 的区别已写清**：旧证据打的是 drain **之后**的 `batch` 翻倍，本节打在**入队前**的集合语义 —— 不同位置，不可互推。
- **dir stamp 缺陷：红 → 修复 → 绿，门未削弱。** 红：`:plugin-mixin:classes` 后目录 stamp 缺失 ⇒ 载体 **exit 3**。修复：`tasks.named('classes') { dependsOn writePluginDirStamp }`。绿：stamp 存在（`form=dir`）、载体 **exit 0**、`:plugin-mixin:check :assemble` exit 0 且都含 `verifyPluginStamp`。**负对照仍成立**：篡改 jar + `verifyPluginStamp -x jar` → **exit 1**（`entries.sha256 does not match the archive` + `.post` 不符）。
- **执行者对修复写法做了合理偏离并说明原因**：我建议「声明 `outputs.file`」，实测会让该文件成为 compileJava 输出目录里的第二个产出者，于是每个读该目录的任务都要补边（`:tests:compileJava` 第一个抛 implicit-dependency，消费者无界）。改为「**不声明 output + 显式 `classes` 依赖**」—— 无 output ⇒ 永不 up-to-date ⇒ 每次调度都重写；**无 cycle**（`classes → writePluginDirStamp → compileJava`）。**这是对的：先按实测收敛，不照抄指令。**
- **C1–C8 契约矩阵（原文摘自 `23`，不追认，每条证据挂 SHA）**：**C1 成立**（`pending.after` 空，`821d0352` 实测）｜**C2 INCONCLUSIVE**（缺合成类闸门拒绝路径；并**明确写了 `reject-then-legal` 的 GREEN 只证行为层恢复，不是 BLOCKED 置位/清除机制，不许拿它顶 C2**）｜**C3 INCONCLUSIVE**（抑制逻辑 `:589-594` 同前提）｜**C4 成立（布局门层）**｜**C5 成立**｜**C6 结构成立但无独立顺序 Oracle**｜**C7 半句 INCONCLUSIVE**（缺快照推进 Oracle）｜**C8 INCONCLUSIVE**。同源归并：**C2/C3/C8 同一个阻断（`:564 live != null`，即风险 41）**；C7 是**另一个**原因，没有并进风险 41。
- **统一矩阵七档计数（严格区分，后四档没有并进 KILLED）**：KILLED **2**（M1a、batch 翻倍旧证据）｜SURVIVED-OBSERVABLE **1**（M1b）｜SURVIVED-STRUCTURAL-UNREACHABLE **1**（M3）｜EQUIVALENT **1**（DUP，两栏）｜NOT_CONSTRUCTED **4**（M2/M5/M6/M7）｜INCONCLUSIVE **1**（`--strict` 由 exit 1 变 0 的成因）｜NOT_EXECUTED **0**。
- **plan.tsv 已落盘**（`docs/adversarial/30-plan.tsv`，20 行机器可读状态），文档 `docs/adversarial/30-mxin3-r2-contracts.md`（192 行）§1–§8 齐全。
- **本轮仍未解决（不假装）**：①**C2/C3/C8 与 M2/M5/M6/M7 同一根因** —— 需要「由平台定义并加载的合成内部类」（真宿主，或能在裸 JVM 真正 drive Mixin 合成类定义的夹具），**建议统一挂 `docs/status.md` 风险 41 排期**，不要再分头开任务；②**C7 另有一个独立缺口**（缺「不推进快照」的 Oracle）；③**`run.sh --strict` 从 exit 1 变 exit 0 的成因仍未取到**（未在修复前 commit 上重跑），登记为 INCONCLUSIVE；④**agent jar 不可字节复现**（同 HEAD 两次 `--rerun` 得不同 sha256）现象确认、成因为未定位。
- **边界**：JBR 17 未验证（本轮全 21.0.8，**未用 21 冒充 17**）；真宿主 Fabric/NeoForge/Sponge 未验证；DCEVM 不在本批；**MX-INV-3 产品代码与 mutation 预期未动**（唯一代码改动是构建脚本的 dir stamp 依赖边）。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
