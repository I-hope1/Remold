# MX-INV-3-R3 · C7：拒绝是否推进快照

> **文档类型**：实测记录（读数与判定见 [`docs/status.md`](../../status.md)；机制状态只在那里登记）

VERDICT NOT_CONSTRUCTED

本批先纠正了自己的一次误认：首轮把「快照」当成 `HeapFieldWatch.last` 去审计，那是堆实例哨兵切面，**不是** C7 讨论
的被拒模板基线。真正的对象是 `MixinHotSwap.LAST_RELOADED_BYTES`。下面的读数都基于 `f361a5d` 的实际源码。

## 1. 快照的所有者、创建/更新时机与消费者

| 项 | 读数（位置） |
|:--|:--|
| 所有者 | `MixinHotSwap.LAST_RELOADED_BYTES`（`plugin-mixin/src/remold/mixin/MixinHotSwap.java:87`），`ConcurrentHashMap<String, byte[]>`：mixin 点分名 → **最后一次成功 reload 的源码级字节** |
| 创建 | 进程首次写该 mixin 时创建（映射为空开始，无预热） |
| 更新 | **唯一写入点** `:352` `LAST_RELOADED_BYTES.put(dotClassName, newMixinBytes.clone());` |
| 更新前置条件 | 位于 reload/登记**成功之后**：`:351` `recordMixinReport(dotClassName, node);` 之后、`:358` `PENDING.addAll(targets);` 之前；`:347-349` 注释写明「失败/被拒绝的模板不能进变更列表，也不能推进快照」 |
| 消费者 | `alreadyReloaded(String, byte[])`（`:90-93`）：`last != null && Arrays.equals(last, newMixinBytes)` ⇒ 判「同一份字节的重复 reload」并跳过 |
| 可观察后果 | 快照被**错误推进** ⇒ 之后提交**同一份候选字节**会被当成「已经 reload 过」而**静默跳过**；快照**未推进** ⇒ 同一份候选会被当成新工作，重新进入 reload 判定 |

## 2. 拒绝路径与它为什么属于 C7

C7 的「被拒模板」是**具名 mixin 模板在 reload 阶段被拒**，判据来自 `LayoutGate`/`decideLayout` 那条具名类布局门
（不是合成类闸门，不需要 `live != null` 的已加载合成类，因此**不受风险 41 阻塞**）。选择它的理由是：
被拒的是一次**模板 reload**，而 `LAST_RELOADED_BYTES` 正是「reload 是否成功」的台账——两者同一粒度。

## 3. 基准状态（操作前）

| 读数 | 取值 |
|:--|:--|
| 快照键 | 目标 mixin 点分名 |
| 快照值 | reload 前的源码级字节（若从未成功 reload 则**无条目**） |
| 消费侧基线 | `alreadyReloaded(name, 旧字节)` = true（旧字节已是基线）、`alreadyReloaded(name, 新候选)` = false（新候选尚未登记） |

## 4. 拒绝后「未推进」：主证据与辅助证据

| 类别 | 内容 | 状态 |
|:--|:--|:--|
| 辅助证据（不作 Oracle） | `LAST_RELOADED_BYTES.get(name)` 仍等于旧字节 / 无条目 | **未取到**（见 §7） |
| **主证据（Oracle）** | 见 §5：**重提同一份被拒候选**，看产品把它当新工作还是当作已完成 | **未取到**（见 §7） |

## 5. 后续变更如何区分「未推进」与「错误推进」（本批设计的 Oracle）

判别动作：拒绝发生后，**再提交同一份被拒的候选字节**，然后读运行时结局。

| 快照状态 | 产品行为 | 外部可观察差异 |
|:--|:--|:--|
| **未推进**（C7 契约） | `alreadyReloaded` = false ⇒ 该候选**再次进入** reload/reweave 判定，宿主行为随之改变或被再次拒绝 | 第二次提交产生**第二次判定事件**（运行时可读到再次尝试/再次拒绝），或被拒候选在解除拒绝条件后**真的生效** |
| **错误推进** | `alreadyReloaded` = true ⇒ **静默跳过**，什么都不发生 | 第二次提交**没有任何判定事件**，宿主行为停在旧版——「提交了但世界不变」 |

这条 Oracle 不读产品内部变量：两种结局在**同一个请求的运行时后果**上分开（有二次判定 vs 完全静默）。
字节层面的独立佐证：候选字节的 sha256 与宿主类方法表（自解析 class 文件）在两种结局下不同。

## 6. 变异计划（本批未执行）

| 变异 | 位置 | 预期失败行 |
|:--|:--|:--|
| 拒绝后错误推进快照 | 把 `LAST_RELOADED_BYTES.put` 复制进拒绝分支 | §5 的「未推进」行（出现静默跳过） |
| 快照推进时机提前 | 把 put 挪到 `redefineClasses` / reload 之前 | 失败分支的「候选被当成已完成」行 |
| 合法提交时错误地不推进 | 把 put 移入 else 或删除 | §5 的「未推进」行在成功路径上坍缩（成功后再提交同字节仍被重新判定） |

三条都要求在**真实拒绝**下运行，故本批 `NOT_EXECUTED`（不是 `SURVIVED`：没有执行过）。

## 7. 为什么是 NOT_CONSTRUCTED

构造 §4/§5 需要在**裸 JVM** 里产生一次「mixin 模板 reload 被拒绝」的真实事件。该事件的产生依赖
`MixinHotSwap.handleIfMixin` 拿到活的 Mixin transformer 与 `Reloaded` 状态，随后目标类的 redefine 在 agent 里
被 `LayoutGate` 拒绝；`plugin-mixin` 在本仓库是 `compileOnly`，裸 JVM 里没有可驱动的 transformer，因此请求走不到
reload 判定。

**没有采用的三条捷径**（都会造成假状态）：
1. 手动 `LAST_RELOADED_BYTES.put(...)` 造「推进」——那是伪造快照本身；
2. 手动 `defineClass` / 伪造 `BLOCKED`、`live`、`GATE_REJECTED`——本战役明令禁止；
3. 改用「具名类布局拒绝」在**普通目标类**上跑一遍再把结论搬到 mixin 模板——粒度不同，等于把 C7 换成别的契约。

**缺少的生产机制**：一个能在裸 JVM 里装配 `MixinHotSwap` 依赖的 Mixin transformer 与 `Reloaded` 返回值的驱动
（真宿主 Fabric/ModLauncher 具备），或产品侧提供可注入的 reload 判定缝。二者都不是测试侧自造。

## 8. 未覆盖

| # | 未覆盖 | 缺什么 |
|:--|:--|:--|
| 1 | 真实拒绝后快照未推进 | 上述驱动 |
| 2 | §5 的二次判定可观察差异 | 同上 |
| 3 | 三条变异 | 同上（`NOT_EXECUTED`） |
| 4 | 具名类布局门拒绝本身在本基线的可执行性 | 本批未单独验证（R2 `reject-only` 的读数属另一战役，不追认） |

## 9. 复现

```
bash tests/adversarial/mxin3-r3/run.sh --only c7     # 期望退出码 4（NOT_CONSTRUCTED），三行 PASS + 三行 NOT_CONSTRUCTED
bash tests/adversarial/mxin3-r3/run.sh --list
```
