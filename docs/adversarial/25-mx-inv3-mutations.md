# MX-INV-3 第三批：七类针对性变异 + M1/M3 重跑

> **文档类型**：实测记录（只登记读数与判据；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 41 / 42）

真 JBR 21.0.8（`/opt/idea/jbr`）。oracle 一律是**基线为绿**的行：`run.sh --only capture-lifecycle`（exit 0）
与 `session-recovery.sh`（exit 0）。基线 `run.sh --strict` 仍是 exit 1（三行 RED），故不作 oracle。

## 1. 七类变异

| # | 变异 | 变异位置 | 预期失败行 | 实际结果 | 判定 |
|:--|:--|:--|:--|:--|:--|
| 1 | flush 不排空 | `flushPendingTargets` 去掉 `PENDING.clear()` | 「恢复轮恰好一次 redefine」/「一个候选一次 redefine」 | `run.sh --only capture-lifecycle` → exit 1（`MIXIN-CAPTURE FAILED`）；`session-recovery.sh` 单独用 → **exit 0 存活** | **KILLED**（oracle 相关，见 §2.1） |
| 2 | 拒绝后错误清除后续请求所需条目 | 拒绝分支 | 「恢复轮目标仍在队列」 | **未执行** | **未测**（见 §2.2） |
| 3 | 拒绝后保留不该保留的旧状态 | `clearBlocked` 调用被 `&& false` 短路 | 「恢复轮须重新评估」(C2/C4) | `session-recovery.sh` → **exit 0 存活** | **SURVIVED（结构性不可达）** |
| 4 | 重复追加导致重复捕获 | ①捕获点 `PENDING.addAll` 写两遍 → **存活**；②`batch` 自身翻倍 → 击杀 | 「一个候选恰好一次 redefine」 | ①exit 0（**no-op**：队列是 `LinkedHashSet`，天然去重）；②exit 1（`MIXIN-CAPTURE FAILED`） | **①SURVIVED（≡no-op）／②KILLED** |
| 5 | 拒绝后复用陈旧捕获列表 | 拒绝分支回填 `batch` | 「被拒轮零应用」「恢复轮用新候选」 | **未执行** | **未测**（见 §2.2） |
| 6 | 后续合法请求被遗漏 | 恢复轮目标丢失 | 「恢复轮须一次 redefine」 | **未执行** | **未测**（见 §2.2） |
| 7 | 用新会话/测试侧重置伪造恢复 | 载体侧（非产品） | 「同会话」断言须变红 | **未执行** | **未测**（见 §4） |

每轮的产物身份：`plugin-mixin` 的 `MixinHotSwap.class` sha256 前 16 位在 M1 变异前后由 `85579cc08709f7f2`
变为 `f1f23f8acc1b18fc`，证明重建后量到的确实是新产物。`agent.jar` 的 `stamp.sources.fingerprint`
**不随 `plugin-mixin` 变化**（stamp 覆盖 `api/src` 与 `core/src`），所以对这些变异它**不能**充当新鲜度证据——
这正是必须直接比对 `MixinHotSwap.class` 的原因。变异后源码均已按原字节恢复（`git diff` 为空）。

## 2. 存活项如实说明

### 2.1 第 1 类：存活与否取决于 oracle，不是取决于变异
`flushPendingTargets` 不排空后，被拒目标留在队列里，恢复轮会把它和新候选一起处理；但**第二次处理同一份字节
在 JVM 层面是 no-op**（`[DYNAMIC-REDEFINE] no-op: … equals the baseline`），所以按「redefineClasses 计数」
观测不到，`session-recovery.sh` 于是放行。`capture-lifecycle` 行断言的是**载体自己记的每个候选一次 redefine**，
那里 delta=2 可见，因此击杀。**结论**：这不是测试覆盖漏洞，而是「同一属性在不同层的可观测性差异」；
本批已把恢复轮改成「恰好一次」计数（见 commit A），但**JVM 计数对 no-op 免疫**这一点仍成立。

### 2.2 第 2/5/6 类：本载体构造不出来的原因
这三类都要在**同一批次里**同时存在「被拒目标」与「合法目标」，而当前载体的三类轮次是**串行**的：拒绝轮在
`flushPendingTargets` 里一次只处理一个受影响目标，没有「一个被拒、另一个合法还在队列里」的窗口。
要观察到它们需要多目标候选夹具（一个 mixin 同时影响两个宿主类，其中一个被拒）。这是**载体的覆盖缺口**，
不是"测试太弱"——夹具需要重写 `mxat` 模块的宿主，本批未做。

## 3. M1/M3 重跑（旧结论不追认）

| 变异 | 旧结论（doc 11，`run.sh` 全量） | 本次结果（当前 stamp 门 + 绿行 oracle） | 是否变化 |
|:--|:--|:--|:--|
| M1 队列不排空 | KILLED | **KILLED**（`capture-lifecycle` exit 1）；同一变异在 `session-recovery.sh` 单独作 oracle 时 **SURVIVED** | **取决于 oracle**（见 §2.1） |
| M3 重复追加 | KILLED（`batch.addAll(PENDING)` 翻倍） | **KILLED**（同形变异，exit 1） | **未变** |

附带发现：把「重复追加」打在**捕获点**（`PENDING.addAll` 写两遍）是**恒等变异**——队列是 `LinkedHashSet`，
重复入队被静默去重。旧记录里若有"该处变异被击杀"的读数，应当按此重新理解：能击杀的是 `batch` 翻倍那一处。

## 4. 第 7 类「伪造恢复」的判据强度

**未执行**，如实登记。载体侧现有的同一性判据是三条读数：`pid`、`session.bootCount`（必须为 1）、
拒绝轮前后 `service` identity 不变。跨行（三个独立进程）pid 确实不同（`343316/343631/343948`），
说明 pid 读数对"换进程"敏感；`service` identity 则在**第一次捕获**时才解析（`221af3c0 → 5ffead27`），
所以基线必须取"捕获之后、被拒轮之前"。
**缺口**：没有构造"恢复组另起进程"的负对照，因此**不能**宣称"测试会拒绝伪造恢复"——只能说判据在场。
补法很直接（驱动里把恢复组放到子进程、断言 pid 必须相同），本批未做。

## 5. 剩余边界

- 第 2/5/6/7 类**未测**；其中 2/5/6 需要多目标夹具，7 需要驱动侧的进程分裂负对照。
- 第 3 类存活的原因是**结构性不可达**：`LAYOUT-REJECT` 不置 `BLOCKED`（那是合成类闸门的账），
  所以 `clearBlocked` 分支在本载体里不参与判定。要覆盖它需要合成类闸门路径（风险 41）。
- JBR 17/25、DCEVM、真机 Fabric/Forge **未覆盖**，不推导为通过。
- 产品代码零残留：七个 trial 全部 `恢复: OK`，`git status` 干净。
