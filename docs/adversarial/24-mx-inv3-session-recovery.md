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

## 7. 第二批(b)：把拒绝面构造出来（拒绝面可达 + 同会话恢复 + 行为 Oracle）

> 接在本文件 §6 之后，而不是新起 `25-`：同一战斗、同一载体、同一个被测属性，§3/§5 里"拒绝不可达"的结论正是本节要替换的，
> 分成两个文件会让"哪一条读数被替代"变得难查。**上一轮的结论不予追认，本节逐条重测并标注是否变化。**

### 7.1 拒绝面怎么构造的（走的是哪条判据）

上一轮 `reject` 候选删掉 `tag()`，而调用 `tag()` 的是**探针自己**——探针类在载体的构建目录里，**不在宿主类根下**，
所以读者扫描根本看不到它：`roots=1 post=1`（宇宙里只有批次类本身），布局门接受候选。**只有调用点、不在根下的读者，
产品看不见**（这与风险 42 的"反射没有 Methodref"是同一类形状，只是这次的漏看原因是根的归属）。

本轮的构造：新增夹具 `mxat.app.OutsideReader`（`invokevirtual Target.tag()`），**复制进行目录本身**（行目录就是根），
并在被拒轮**之前**加载它。于是：

| 读数（产物自己的行） | 值 |
|:--|:--|
| `[LAYOUT-READERS] coverage provable=…` | `provable=true walkComplete=true roots=1 removedClasses=1 unmappedWithRemovals=[] missingFromUniverse=[]` |
| `[LAYOUT-READERS] coverage stage=completed …` | `roots=1 post=2 mapped=1 unmapped=0 scanned=2 batch=1 … targets=[mxat.app.Target]` |
| 读者扫描 | `dangling=1, abstract-gaps=0, dispatch-shifts=0` |
| 拒绝点名 | `(mxat.app.OutsideReader) still resolve to them` |
| 判决 | `LAYOUT-REJECT`，`redefineDynamic=false`，被拒轮 redefinitions `1 -> 1` |

- **走的是"有读者"那条判据，不是"不可证"那条**：`provable=true`、`walkComplete=true` 两行即为区分依据；
  若走的是不可证路径，这两行会给出 `provable=false` 与具体集合差理由。
- **可指认**：拒绝由产物自己的 `LAYOUT-REJECT` 与点名 `mxat.app.OutsideReader` 的消息给出，**没有用后续失败反推**。

### 7.2 三组对照

`bash tests/adversarial/mixin-capture/session-recovery.sh` → **exit 0**（`VERDICT PASS`，`groups.judged=0 groups.contradicted=0`）。

| 组 | 读到的关键值 | 终局 |
|:--|:--|:--|
| 仅合法 | `trace.legal = v1 \| v1-tag \| enter;body;exit;handler@RETURN;`（捕获真的织入宿主） | **PASS** |
| 仅拒绝 | `redefineDynamic=false`；`redefinitions 1 -> 1`；`trace.afterReject = v1 \| v1-tag \| …`（与上一版逐字相同） | **PASS** |
| 拒绝后合法 | `recovery.redefineDynamic=true`；`trace.recovered = v3 \| v1-tag \| …`；`handler@` 计数 **1**；会话服务同一对象 | **PASS** |

会话读数：`session.bootCount=1`（Mixin 只初始化一次）；被拒轮前后的服务 identity 相同（`5ffead27 -> 5ffead27`），
环境 identity `62bd765@PREINIT` 全程不变。**一处需要如实说明**：服务 identity 在**第一次捕获**时会变一次
（`221af3c0 -> 5ffead27`，`getService()` 在此时才真正解析），所以"同会话"的基线取自**捕获之后、被拒轮之前**，
而不是行首——行首读数会把会话与它自己的构造过程相比，上一轮的这条断言在有拒绝面之后就是因为这个才红。

### 7.3 行为 Oracle 三条实测值（不以捕获列表为 Oracle）

| 断言 | 实测值 |
|:--|:--|
| 被拒变更**未生效** | `trace.afterReject = v1 \| v1-tag \| enter;body;exit;handler@RETURN;`，与 `trace.legal` 逐字相同；且 `redefinitions 1 -> 1`（连"改了再回滚"都没有发生） |
| 后续合法变更**生效** | `trace.recovered = v3 \| v1-tag \| enter;body;exit;handler@RETURN;`（`v1 -> v3` 是宿主自己的返回值） |
| **无重复执行** | `trace.recovered` 中 `handler@` 出现 **1** 次（同一轮每次调用只跑一次 handler，行为读数而非日志行数） |

### 7.4 C1~C8 逐条对账

| id | 契约 | 本轮结论 |
|:--|:--|:--|
| C1 | 被拒轮结束后队列为空 | **被证实**：`pending.after = []/{}` |
| C2 | `BLOCKED(T)` 在拒绝轮置位、下一轮清除 | **仍未测**：缺"被拒轮当下 BLOCKED 已置位"的独立读数（产品侧没有暴露该状态的观测点，日志里只有拒绝结论），不做推断 |
| C3 | 同候选签名不重新评估 | **被证实（等价面）**：`capture-lifecycle` 行同字节再次捕获 `redefinitions` 不变，随后换候选恰好 +1 |
| C4 | 换成不同候选后同会话成功 redefine | **被证实**（上一轮已证实，本轮在有真实拒绝的前提下重测仍成立） |
| C5 | 被拒轮零部分应用 | **被证实**：行为逐字相同 + `redefinitions 1 -> 1` |
| C6 | 列表内容 = 受影响目标去重、按首次出现顺序 | **仍未测**：内部状态不作唯一 Oracle，本轮没有能替代它的独立行为读数（`pending.after` 只证"排空"，不证"顺序"） |
| C7 | 捕获发生在 reload 成功之后 | **仍未测**：缺 reload 成功时刻与捕获时刻的独立观测点 |
| C8 | 闸 4 无基线拒绝后要求重启 | **仍未测**：该闸未被触发（本轮的拒绝来自布局门） |

### 7.5 剩余边界

- **JBR 21.0.8 单一版本**；JBR 17/25、DCEVM、真机 Fabric/Forge 未跑，不推导为通过。
- **三组是同一序列的三次断言**：载体每行都跑完整序列（捕获→拒绝→恢复），`session-recovery.sh` 分别断言其中一段。
  想要"只拒绝、不恢复"的独立行，需要产品侧支持"只提交候选不回织"，本轮未做（会让拒绝面构造依赖产品改动）。
- **C2/C6/C7/C8 仍未测**，原因见上表；**未用捕获列表内部状态顶替**这些 Oracle。
- **产品代码零改动**：`git diff --stat -- core/src plugin-mixin/src` 为空（本轮只加夹具 + 载体 + 文档）。
- **产物身份**：`stamp.git.sha=fdf21e18a9a2…`、`sources.fingerprint=5dc52f9a3262…`、`stamp.git.dirty=false`、
  jar `sha256=687954a52b82f5c8…`、`via=javaagent`、`gate.verdict=FRESH`（AF-X01 build-stamp 门，非 mtime/哨兵）。
- **未发现产品缺陷**：拒绝面确认可达且拒绝正确（零部分应用），恢复正确（无重复执行）；本轮没有红基线需要上报。
