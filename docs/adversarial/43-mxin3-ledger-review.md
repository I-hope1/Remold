# MX-INV-3 总账评审：已验证能力、机制边界与未关闭风险

> **文档类型**：审计记录（只登记证据与分层结论；实现状态唯一真相源见 [`docs/status.md`](../status.md)）
>
> **评审基线**：`main` = `15ec907`（以实际 checkout SHA 为准）
> **评审性质**：历史证据归档与状态审计。**不新增测试场景、不改产品代码、不改既有验收预期**。
> **口径**：本文把 MX-INV-3 的全部条目按**证据形态**分成五类账目，而不是按"还有多少测试没跑"排序。
> 五类是：**已验证关闭 / 机制不存在或结构性约束 / 测试环境与夹具缺失 / 已修复的真实缺陷 / 尚未归因的工程异常**。
> 后四类不得向上合并成"已关闭"，前三类也不得互相替代。

---

## 一、已验证关闭

| 契约 | 验证范围（严格限定） | 证据 |
|:--|:--|:--|
| **C1** 被拒轮队列排空 | 被拒轮结束后 `PENDING`/`PENDING_INNER` 为空，被拒目标不在队列等待自动重试 | `23-mx-inv3-state-contract.md:41`；reject-only 载体 `pending.after` 空；`30-plan.tsv` C1 行 |
| **C4** 换候选后同会话自愈 | **仅具名布局门层**：换成不同候选后同会话内该目标成功 redefine，无需重启。**不**扩大到合成内部类真实拒绝 | `23-…:44`；`reject-then-legal` GREEN；`30-plan.tsv` C4 行（注明 BLOCKED 清除分支未执行） |
| **C5** 被拒轮零部分应用 | 宿主与合成类都保持上一版 | `23-…:45`；`redefinitions 1/1` + 追踪未变 |
| **C6** 捕获列表去重保序 | **捕获列表去重 / 首次出现顺序 / flush 快照处理顺序** | 见 §1.1（本轮关闭） |
| 风险 41 **子能力**：`live` 查找 | 生产查找路径能拿到平台定义的那**一个** `Class` 对象 | 见 §1.2 |

### 1.1 C6：捕获列表去重保序 —— 关闭范围的准确表述

**状态**：`PROVEN`。`bash tests/adversarial/mxin3-r3/run.sh --only c6` → **exit 0**（`ROW c6: PROVEN` / `RESULT PASS`），在 `main` 上真实运行。

**证据链**（`42-mxin3-c6-flush-order.md` §10/§11/§12，PR #151 + #152）：

| 项 | 读数 |
|:--|:--|
| 入队方式 | 产品自有外部入口 `scheduleTargets(List)` —— **一次** `PENDING.addAll([A,B,Q])` |
| flush 次数 | **一次**真实 flush（`WORKER.execute(flushPendingTargets)` 一次） |
| 目标数 | **三个**不同 host 在同一次 flush 内被处理 |
| 四场景 | `A,B,Q` / `Q,B,A` / `B,A,Q` / `A,B,A,Q` —— DECLARED 与 processed 全等 |
| 重复目标 | `A,B,A,Q` ⇒ 处理 `A,B,Q`：**去重且保留首次出现位置** |
| 反向对照 | 声明与处理一起随输入改变 ⇒ 测的是**顺序**，不是固定集合 |
| M1 | `MixinHotSwap.java:74` `LinkedHashSet`→`HashSet` ⇒ **KILLED**（`mut-20261209154438-1fe8`） |
| M2 | `:755` 快照反序迭代 ⇒ **KILLED**（`mut-20261209154739-0dc8`） |
| `transformer callback` | **0** |

**DECLARED 的独立性**：夹具在触发前写死常量，**不读 `PENDING`**、**不从 redefine 日志反推**。
**OBSERVED 的口径**：来自 flush 快照的**实际执行顺序**，**不冒充**"直接读取 `PENDING` 内部顺序"。

**关闭范围不得扩大**：
- `transformer callback = 0` 的原因是目标字节未变、产品判定 `runtime bytecode equals the baseline` ⇒ **no-op**，JVM 不发出重定义事件。
- 因此本轮**没有**验证"真实 JVM redefine 事件顺序"，也**没有**验证 JVMTI 行为。**"处理了" ≠ "重定义了"。**
- M1 的区分力是在**把夹具类名 `HostC` 改为 `HostQ`** 之后才取得的：原名组合下 `HashSet` 序恰好等于插入序，该变异**等价**。这条修正记录在案，不隐藏。

### 1.2 风险 41 的 `live` 查找与 Class identity —— 只是子能力

**状态**：子能力 `PROVEN`。依据（`32-risk41-platform-reachable.md`、`35-risk41-injector.md`）：

1. Mixin 真实生成合成类（`…$Anonymous$<uuid>`、`…$NestedHandler$<uuid>`，两次运行 UUID 不同）；
2. 由平台 ClassLoader 定义（`IMixinService` 无 define 入口，定义方是平台）；
3. 可在 `Instrumentation.getAllLoadedClasses()` 观察到；
4. 生产查找（`ClassCopySelector.pickNamed` + `LayoutPredictor` 过滤）拿到**相同 `Class` 对象**；
5. `==` 与 ClassLoader identity **双重**证明。

**风险 41 整体仍未关闭**：真实拒绝事件、`blockHost` 写入 `BLOCKED`、`BLOCKED` 生命周期、`GATE_REJECTED` 计数**均无运行期证据**。不得把 §1.2 读成"风险 41 已解决"。

---

## 二、机制不存在或结构性约束

| 项 | 状态 | 依据 |
|:--|:--|:--|
| **M7** 跨进程会话身份 | `NOT_APPLICABLE_PENDING_REQUIREMENT_DECISION` | 见 §2.1 |
| **同名异字节生成**（Mixin 0.8.5 命名机制） | 结构性约束，LaunchWrapper 匿名与具名路线**终止** | 见 §2.2 |

### 2.1 M7：产品当前不存在可违反的跨进程会话身份机制

证据（`41-mxin3-r3-m7-process.md` §1，逐项点名）：

| 检索项 | 读数 |
|:--|:--|
| `bootCount` / `boot_count` / `boot.count`（`core/src` + `plugin-mixin/src`） | **0 处** |
| 会话状态 | 全部进程内静态：`MixinHotSwap.java:74`–`:100`、`SyntheticAbortLedger.java:27` |
| mixin 源跨进程持久化 / IPC | **0 处**（`Files.write`/`FileOutputStream`/`RandomAccessFile`/`MappedByteBuffer`/`ServerSocket`；core 的 11 处属看门狗/JAR 解包，均不被 mixin 判据读取） |
| "同会话"判定函数 | **不存在**；`session` 仅出现 2 次，**均在告警字符串内**（`MixinHotSwap.java:797`、`MixinInnerClassHotSwap.java:593`） |

**结论**：**"进程 B 不被误识别为进程 A 的同一会话"在本产品上不可能被违反，因为机制不存在。** 这是"不存在"，**不是"通过"**。

**后续是产品需求决策，不是测试工作**：
- 若不需要跨进程恢复 ⇒ 把该契约明确标为**不适用**；
- 若确实需要 ⇒ 独立立项，先设计"身份记录 + 跨进程传递通道"，再谈验证。
- **不得为了测 M7 而给产品增加没有需求支持的 IPC 或持久化。**

### 2.2 同名异字节生成：结构性约束（不是"没测出来"）

证据（`36-risk41-gate.md`、`37-risk41-dual-mixin.md`、`38-risk41-named-inner.md`）：

| 事实 | 读数 |
|:--|:--|
| 命名出口 | `InnerClassGenerator.getUniqueReference(String, ClassInfo)` 是**唯一**命名出口，由 `InnerClassInfo.getName()` 调用 |
| 命名形态 | `String.format("%s$%s$%s", target, suffix, UUID.randomUUID().toString().replace("-",""))` |
| 唯一分支 | `^[0-9]+$` ⇒ 后缀 `"Anonymous"`，其余原样 —— **不影响 UUID** |
| 具名类 | 同样是 `…$NestedHandler$929fe4d5…` / `…$02a07c98…`：**两次运行不同名** |
| LaunchWrapper 具名路线 | `VERDICT INFEASIBLE` + `ROUTE TERMINATE`（`38-…`） |

**结论**：**当前机制下无法通过更换具名内部类获得同名异字节**，LaunchWrapper 匿名/具名两条路线都不成立。
**不得泛化**：本条只针对 Mixin 0.8.5 的 `getUniqueReference`，**不**推广为所有 Mixin 版本、所有平台或整个 JVM 的限制。Fabric/ModLauncher 的实际生成与查找协议**仍未验证**。

---

## 三、测试环境与夹具缺失

| 项 | 状态 | 缺的装置 |
|:--|:--|:--|
| **C7** 拒绝后不推进快照 | `NOT_CONSTRUCTED` | 真实**活的 Mixin transformer** 与 `Reloaded` 状态 |
| **M2/M3/M5/M6** | 保持各自现有分类（`NOT_CONSTRUCTED` / `SURVIVED-STRUCTURAL-UNREACHABLE` 等原档） | **真实合成类闸门拒绝事件** |
| **C2/C3/C8** | 保持原始 `INCONCLUSIVE` | 真实拒绝事件 + 对应生产路径 |
| JVMTI redefine 观测 | 未验证 | 真实字节变化 + redefine 条件成立 |

### 3.1 C7

快照身份已定死：**`MixinHotSwap.LAST_RELOADED_BYTES`**（`:87` 声明；唯一写入 `:352`，位于 `:351 recordMixinReport` 之后、`:358 PENDING.addAll` 之前；消费者 `alreadyReloaded()` `:90-93`）。
**不是** `HeapFieldWatch.last`（那是堆实例哨兵）——首轮的误认已记录在 `40-mxin3-r3-c7-snapshot.md` 第 5 行。

**Oracle 设计已完成但未执行**：拒绝后**再提交同一份被拒候选** —— 未推进 ⇒ `alreadyReloaded=false` ⇒ 候选**再次进入判定**；错误推进 ⇒ `alreadyReloaded=true` ⇒ **完全静默**。
**测试设计完成 ≠ 测试通过**，本项保持 `NOT_CONSTRUCTED`。

### 3.2 M2/M3/M5/M6、C2/C3/C8 的共同阻塞

共同前置：**真实合成类闸门拒绝事件尚未构造**。禁止用普通布局拒绝替代合成类拒绝（粒度不同 = 换了契约），禁止伪造 `live` / `BLOCKED` / `GATE_REJECTED`，禁止手写生产内部状态。

C2/C3/C8 **不能**用 `reject-then-legal` 的行为层恢复结果代替：那只证到行为层，未证到拒绝链本身。

### 3.3 JVMTI redefine 观测

C6 中三个目标字节未变 ⇒ 产品走 no-op ⇒ **没有发出重定义事件**，`classBeingRedefined` 回调计数为 0。
**必须在真实字节变化且 redefine 条件成立时重新验证**，本轮不作任何 JVMTI 结论。

---

## 四、已修复的真实缺陷

### 4.1 目录形态 stamp 生命周期（FIXED）

- **原问题**：`compileJava --rerun` 清掉目录 stamp，载体最终 `INCONCLUSIVE`（红基线 exit 3）。
- **修复**：`classes.dependsOn writePluginDirStamp`（不声明 output，理由见 `20-pending-lifecycle-stamp-gate.md` §6）。
- **保留**：红基线、修复提交、负对照证据。
- **状态**：`FIXED`（`30-plan.tsv` `DIRSTAMP` 行）。

### 4.2 C6 载体的产物选择缺陷（FIXED，本轮新增）

- **现象**：合流到 `main` 后 `--only c6` **由绿转红**，`ClassNotFoundException: remold.mixin.MixinHotSwap`。
- **成因**：`ls …remold-plugin-mixin-*.jar | head -1` 在 `check` 产出 sources jar 后会**选中 `-sources.jar`**（`-` 0x2d < `.` 0x2e）⇒ classpath 上是源码包。批次 worktree 只构建 `:plugin-mixin:jar`，所以当时是绿的。
- **修复**（PR #152）：①选产物排除 `-sources`；②选中的 jar 不含目标类时 **exit 5**（装置问题不记成断言失败）。
- **状态**：`FIXED`，`42-mxin3-c6-flush-order.md` §12 记录红→绿全过程。

---

## 五、尚未归因的工程异常（OPEN，不得提前定性）

| 异常 | 现象 | 状态 |
|:--|:--|:--|
| **agent JAR 不可字节复现** | 相同 HEAD、`--rerun` 两次构建得不同 SHA-256（`0e852b3f…` / `f9dddad8…`；plugin jar 可复现 `17ea7814…`） | `OPEN`，**构建可复现性异常**，根因未定位 |
| **`--strict` 退出码变化** | 此前 `exit 1`，后续变为 `exit 0` | `OPEN`，**验证基础设施异常**，根因未定位 |

**两者都不是"已确认的产品缺陷"**：
- 前者是观察到的**构建可复现性**异常，需要逐归档条目/元数据定位差异，**不能凭整体 SHA 推断成因**；
- 后者是**验证基础设施**异常，需要区分"测试遗漏 / 判定逻辑变化 / 载体执行路径变化"三者，**不得把 `exit 0` 直接当作完整性证明**。

---

## 六、风险 41 后续路线台账

| 路线 | 决定 | 依据 |
|:--|:--|:--|
| LaunchWrapper 匿名类同名异字节 | **结构性不可行** | 随机 UUID 命名（§2.2） |
| LaunchWrapper 具名类同名异字节 | **TERMINATED** | `38-risk41-named-inner.md` |
| 同一 `InnerClassInfo` 实例替换字节 | **DEFERRED** | 未验证，未声称可行 |
| Fabric/ModLauncher `generateClass` | **未验证** | 需先只读检查实际生成与查找协议 |
| 真实 `BLOCKED` 拒绝与生命周期 | **未验证** | 无运行期证据 |

**Fabric/ModLauncher 不因"现代平台"自动成为可行路线**：R41G 已证 UUID 是 Mixin 0.8.5 命名机制的一部分，必须先确认新平台**是否真的改变了生成与重新查找机制**，再决定是否投入。

---

## 七、后续建议（按性质分流，不按账面完成率排序）

1. **M7**：产品需求评审；**不先实现 IPC**。
2. **C7**：等待真实活 Mixin transformer 环境。
3. **M2/M3/M5/M6、C2/C3/C8**：等待真实合成类拒绝事件。
4. **agent JAR 可复现性**：独立调查（逐条目差异）。
5. **`--strict` 变绿成因**：独立调查（测试遗漏 / 判定逻辑 / 载体路径三选一）。
6. **Fabric/ModLauncher**：先只读检查实际生成协议，再决定是否投入。
7. **JVMTI**：等待真实字节变化场景。

---

## 八、证据与历史纪律

- 每项均引用已有 PR / commit / 报告 / 原始证据：PR #148、#149、#150、#151、#152；文档 `23`、`30-plan.tsv`、`31`~`42`。
- **保留** `NOT_CONSTRUCTED`、`INCONCLUSIVE`、`SURVIVED-*`、`EQUIVALENT`、`NOT_MEASURED`、`NOT_EXECUTED` 等原始状态，**不改写成通过**。
- **不覆盖**历史红基线（`42-…` 的 §1–§9 全部保留）。
- **不把多个不同 Oracle 合并**成一个笼统结论（C6 的顺序证据 ≠ M1/M2 的断言有效性证据）。
- **不把测试设计完成记为测试通过**（C7 即此形态）。
- 本文**不新建任何产品或测试保证**；C6 的关闭范围以 §1.1 为准。

---

## 最终结论

MX-INV-3 的部分核心行为（C1、C4-具名布局门层、C5）与 **C6 的顺序契约**已有真实运行证据支持；风险 41 的 `live` 查找子能力已证明可达。

剩余阻塞集中在两处**性质完全不同**的原因：
1. **当前 Mixin 合成类命名机制无法构造同名异字节拒绝场景**（结构性约束，路线已终止或暂缓）；
2. **缺少真实宿主环境**（C7、JVMTI、以及 M2/M3/M5/M6、C2/C3/C8 所需的真实拒绝事件）。

另有两项**尚未归因**的工程异常（agent JAR 不可复现、`--strict` 变绿）与一项**机制不存在**的能力诉求（M7）。

**项目不应为了消除账面上的未完成项，而增加没有产品需求支持的机制，或改变既有产品语义。**
