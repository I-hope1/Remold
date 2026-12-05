# MX-INV-3 第二批：同会话「拒绝 → 恢复」端到端读数

> **文档类型**：实测记录（只登记读数与判据；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 41 / 42）

## 1. 行号复核（V1 取自旧 SHA `d1b8b2d` → 当前基线 `fdf21e1`）

| 位置 | V1 行号 | 当前实际 | 结论 |
|:--|:--|:--|:--|
| `PENDING_LOCK` | 71 | **71** | 未变 |
| `PENDING` | 74 | **74** | 未变 |
| `PENDING_INNER` | 84 | **84** | 未变 |
| 追加点（`PENDING.addAll`） | 347–358 | **357–358** | 区间起点漂移，追加语句本身未变 |
| 消费点 `flushPendingTargets` | 714–720 | **707**（方法定义/METHOD 入口），取走并清空在方法体内 | 漂移 7 行 |
| `BLOCKED` 判定 / 清除 | 741 / 773–775 | 判定 **773**、**788**；清除 **774** | 漂移 |
| "nothing was half-applied" 文案 | 786–796 | **794** | 漂移 |
| `MixinInnerClassHotSwap` 合成闸计数 `GATE_REJECTED` | 83 | 字段 **88**、自增 **573**、日志 **93** | 漂移 |
| `SyntheticAbortLedger`（候选签名账本） | 567–578 / 591–594 | 本批**未复核** | **未判定**（下文 §6） |

## 2. 同会话自证读数（本次运行）

驱动：`bash tests/adversarial/mixin-capture/session-recovery.sh`。三组各跑一行、每行一个**独立进程**，
行内完成"合法 → 拒绝尝试 → 恢复"整个序列。

| 组 | 行 | pid | session.identity（`MixinService`/`MixinEnvironment` identity hash） | session.bootCount |
|:--|:--|:--|:--|:--|
| 仅合法 | `legal-baseline` | 343316 | `221af3c0/62bd765` | **1** |
| 仅拒绝 | `reject-only` | 343631 | `221af3c0/62bd765` | **1** |
| 拒绝后合法 | `reject-then-legal` | 343948 | `221af3c0/62bd765` | **1** |

- **pid 不同**说明是三个进程（对照组本来就是分开跑的）；
- **行内**是同一进程：整条序列（合法捕获 → 拒绝尝试 → 恢复）在同一 JVM 内完成，没有重启；
- `session.bootCount=1` 说明该 JVM 里 Mixin 会话**只初始化了一次**，没有"重建会话再跑"；
- 三行 `session.identity` 相同是因为 identity hash 在这个 JVM 实现里稳定，**不构成"同进程"的证据**，
  真正的证据是 pid + bootCount + "行内无重启步骤"三者一起。

## 3. 三组对照读数

| 组 | 读数 | 终局 | 理由来源 |
|:--|:--|:--|:--|
| 仅合法 | `trace.loaded = v1 \| v1-tag \| enter;body;exit;` → `trace.legal = v1 \| v1-tag \| enter;body;exit;handler@RETURN;` | **PASS** | 宿主自己的返回值与 handler 标记（行为 Oracle），不是捕获列表 |
| 仅拒绝 | `redefineDynamic=true`（**拒绝没有发生**）；`trace.afterReject = v2 \| <method removed: NoSuchMethodError> \| …` | **INCONCLUSIVE** | 生产拒绝路径在此环境不可达：`[LAYOUT-READERS] coverage provable=true roots=1 removedClasses=1 unmappedWithRemovals=[] missingFromUniverse=[]` ⇒ 布局门接受候选 |
| 拒绝后合法 | `recovery.redefineDynamic=true`；`trace.recovered = v3 \| v1-tag \| enter;body;exit;handler@RETURN;`，handler 出现 **1** 次 | **PASS（仅"恢复"一半）** | 行为 Oracle；但前提"前一轮被拒"没有成立，见下 |

**结论**：`拒绝 → 恢复`这个整体属性**本批无法测量**，因为**拒绝这一半构造不出来**。
驱动脚本因此 exit **3**（INCONCLUSIVE），不是 0——三组里有一组判不了就不算通过。

## 4. 行为 Oracle 的三条断言与实测值

| 断言 | 期望 | 实测 |
|:--|:--|:--|
| 被拒变更未生效 | 宿主仍跑上一版 | **无法测量**（拒绝没发生，宿主被改成了 v2 并抛 `NoSuchMethodError`） |
| 后续合法变更生效 | 真实调用返回新行为 | `trace.recovered = v3 \| v1-tag \| …` ⇒ **成立** |
| 无重复执行 | 同一轮 handler 只出现一次 | `handler@` 计数 = **1** ⇒ **成立** |

第二条与第三条只在"恢复"这一侧成立；第一条缺读数。

## 5. 与 V1 契约 C1~C8 的对账

| id | 契约 | 本批结论 |
|:--|:--|:--|
| C1 | 被拒轮结束后队列为空 | **未测**（无被拒轮） |
| C2 | `BLOCKED(T)` 在拒绝轮置位、下一轮清除 | **未测**（无被拒轮） |
| C3 | 同候选签名不重新评估 | **未测**（无被拒轮） |
| C4 | 换成不同候选后同会话成功 redefine | **被证实**（`recovery.redefineDynamic=true` + `trace.recovered` 行为变化，同一进程、`bootCount=1`） |
| C5 | 被拒轮零部分应用 | **未测**（无被拒轮） |
| C6 | 列表内容 = 受影响目标去重、按首次出现顺序 | **未测**（内部状态不作唯一 Oracle，本批没有独立行为读数能替代） |
| C7 | 捕获发生在 reload 成功之后 | **未测** |
| C8 | 闸 4 无基线拒绝后要求重启 | **未测** |

**C4 是本批唯一被证实的契约**，也是 MX-INV-3 想要的那一半能力中的"恢复"侧。

## 6. 剩余边界（本批没有做到的）

- **拒绝不可达**：本环境的 `reject-only` 候选被布局门接受（读数见 §3）。要构造真实拒绝，需要一条**能真触发**的
  生产拒绝路径：合成内部类字段表闸（需要平台 `defineClass` 真正定义合成类，见 [`docs/status.md`](../status.md) 风险 41）
  或读者扫描作用域（风险 42）。**本批没有尝试第三条自造路径**——那会变成"替平台做事"。
- **`SyntheticAbortLedger` 行号未复核**（§1 最后一行）：本批没有读到该账本在当前的精确行号，故不引用旧行号。
- **JBR 版本**：仅 `/opt/idea/jbr`（21.0.8）。JBR 17 / 25、DCEVM、真机 Fabric/Forge **未覆盖**，不得推导为通过。
- **产品代码零改动**：本批只加载体与文档（`git diff --stat -- core/src plugin-mixin/src` 为空）。
- **基线读数**：`bash tests/adversarial/mixin-capture/run.sh --strict` → **exit 1**（三行 RED、`capture-lifecycle` GREEN），
  这是本批开始时的真实状态，V1 当时没有跑过这一步。
