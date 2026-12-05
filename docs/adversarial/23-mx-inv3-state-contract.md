# MX-INV-3 状态契约（V1 审计）· 捕获列表、拒绝链与现有载体

> **文档类型**：实测记录（只登记读数与契约；机制状态以 [`docs/status.md`](../status.md) 为准）
>
> 本批**只读**：未改 `plugin-mixin/src`、`core/src` 与任何测试。所有者/生命周期的完整取证见
> [`10-mx-inv3-capture-contract.md`](10-mx-inv3-capture-contract.md)（下称 §10），本文只补**载体侧**审计
> 与状态契约的现状核对。

## 1. 捕获列表所有者与生命周期（承 §10，未变）

| 状态 | 位置 | 层 |
|:--|:--|:--|
| `PENDING` / `PENDING_INNER` | `MixinHotSwap.java:74` / `:84`，同受 `PENDING_LOCK:71` | **JVM（类加载器级）** |
| `BLOCKED`（宿主目标类） | `MixinInnerClassHotSwap.java:83` | JVM |
| `SyntheticAbortLedger`（候选签名） | `MixinInnerClassHotSwap.java:567/574/592/599` | JVM（进程内） |

追加在 reload **成功之后**（`MixinHotSwap.java:357-358`），消费点是 `flushPendingTargets` **取走并清空**
（`:714-720`），执行在单线程 `WORKER`（`:97`）上异步 ⇒ **被拒的条目不会回到队列**。

**本批未重新取证**：以上行号取自 §10 落笔时的 `d1b8b2d`；基线已推进到 `fdf21e1`，行号未复核。
这是本批的已知局限，不是"已确认未变"。

## 2. 现有载体审计（`tests/adversarial/mixin-capture/`）

| 项 | 实测 | 判定 |
|:--|:--|:--|
| 真 transformer（非 fake） | `run.sh` 走产品重织入路径；`MODES="legal-baseline reject-only reject-then-legal capture-lifecycle"`（`run.sh:129`） | 满足"不用 fake transformer" |
| 真 session（不重建 Mixin 会话） | 四行各自在同一行 JVM 内跑完序列；无"重启/重建"步骤 | 满足 K1（**未逐行复跑确认**） |
| stamp 门接入 | `run.sh:113` 预检"加载产物能否命名"，`:127` 打印 `agent.jar sha256=… stamp=… via=…`；`:54` 明确"判 agent jar 用的是它**自己**的 build stamp，读自该行 JVM 实际加载的产物，不是磁盘 jar" | **已接入**，与本战役的可信度要求一致 |
| 拒绝路径可观测 | 有 `reject-only` 与 `reject-then-legal` 两组，能区分"拒绝正确"与"恢复能力正确" | 满足三组对照要求 |

**未取到**：本批没有执行 `run.sh`（无预算跑完整四行 + 读数），因此上表是**对载体实现与注释的核对**，
不是运行读数。谁要引用"载体通过"，必须附自己那轮的 `run.sh --strict` 退出码。

## 3. 状态契约（当前口径）

每条写成可断言句，并标注来源与违反时的可见现象。**不预设"拒绝即删除"或"拒绝即清空"**。

| id | 契约 | 来源 | 违反时可见 |
|:--|:--|:--|:--|
| C1 | 被拒轮结束后 `PENDING`/`PENDING_INNER` 为空，被拒目标不在队列等待自动重试 | `MixinHotSwap:714-720` 取走即清空 | 若回填，同候选被立刻重试，日志出现重复 `stays aborted` |
| C2 | 被拒轮结束后 `BLOCKED(T)` 为真，且**不在本轮清除**（清除发生在该目标下一轮 flush 入口 `:773-775`） | `:741` 置位 / `:773-775` 清 | 若立刻变假，`reweave:55` 不再中止，宿主可能被洗成无钩子版本 |
| C3 | 同一候选签名在会话内**不重新评估**，重试被 `stays aborted` 抑制且计数不增 | `:567-578`、`:591-594` | 同签名重试使 `GATE_REJECTED` 增长 |
| C4 | 换成**不同候选**后同会话内该目标必须成功 redefine，无需重启 | `:592-594` + `:773-775` | 失败且无 `Abort` ⇒ 候选签名其实没变（测试没真改捕获列表） |
| C5 | 被拒轮**零部分应用**：宿主与合成类都保持上一版 | `:790-796` "nothing was half-applied" | 被拒轮宿主已带新钩子 ⇒ `Abort` 未正确抛出 |
| C6 | 列表内容 = 该轮受影响目标点分名，**去重**、按首次出现顺序 | `LinkedHashSet(:74)` + `:332-335` 并集 | 顺序漂移 ⇒ "第 N 个目标"类断言假红/假绿 |
| C7 | 捕获发生在 reload **成功之后**，失败/被拒模板不进列表、不推进快照 | `:347-357` | 被拒模板进列表 ⇒ 下轮拿错误基线算增量 |
| C8 | 闸 4（无基线字节）拒绝后**要求重启**，不得静默降级为返回入参 | `redefineSyntheticSafely` 规则 4 + `reweave` washout 论证 | 静默返回原字节 ⇒ 宿主被重定义成无钩子版本且无告警 |

## 4. 与 §10 的差异（本批新增）

1. **载体已接入 stamp 门**（`:113`、`:127`）：§10 落笔时载体还没有产物身份判定，这一条是新增能力。
2. **§10 记录的实现缺陷已修**：`MixinHotSwap:798-799` 的重复 `else if` 已删除
   （见 [`13-mixin-dead-branch-fix.md`](13-mixin-dead-branch-fix.md)）。因此 §10 §7 关于"JVM 级失败归因错误"
   的描述**只对旧版本成立**，引用时请注意版本。
3. 读取器扫描的覆盖面问题（风险 42）与捕获列表**无关**：前者在 `RemovedMemberScanner`，后者在
   `MixinHotSwap`，两条线的结论不可互相援引。

## 5. 本批未做（明确边界）

- 未执行 `run.sh`（无运行读数）。
- 未复核 §1 表格里的行号在当前基线（`fdf21e1`）上是否仍然成立。
- 未改任何生产代码与测试。
