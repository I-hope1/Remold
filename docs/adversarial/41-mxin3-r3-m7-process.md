# MX-INV-3-R3 · M7：跨进程会话身份

> **文档类型**：实测记录（读数与判定见 [`docs/status.md`](../../status.md)；机制状态只在那里登记）

VERDICT NOT_CONSTRUCTED

## 1. 可行性审计（先审再跑，结论：机制不存在）

| 问题 | 读数 | 位置 |
|:--|:--|:--|
| 产品里有 `bootCount` 吗？ | **没有**。`core/src` + `plugin-mixin/src` 全量检索 `bootCount`/`boot_count`/`boot.count` ⇒ **0 处** | 无 |
| 「会话状态」存在哪？ | **全部是进程内静态**：`MixinHotSwap` 的 `SNAPSHOTS`/`PENDING`/`PENDING_INNER`/`LAST_RELOADED_BYTES`/`REPORTED`（`MixinHotSwap.java:74`–`:100` 一带）、`SyntheticAbortLedger.ABORTED`（`SyntheticAbortLedger.java:27`） | 静态字段 |
| 有 session id / token 的持久化或跨进程传递吗？ | **没有**。`plugin-mixin/src/remold/mixin` 下 `Files.write`/`FileOutputStream`/`RandomAccessFile`/`MappedByteBuffer`/`ServerSocket` ⇒ **0 处**（core 里的 11 处属看门狗/JAR 解包/字节码包等其它子系统，均不被 mixin 会话判据读取） | 无 |
| 「同会话」判定在哪一行执行、输入是什么？ | **不存在这样一行**。mixin 里 `session` 只出现 **2 次，且两次都在告警消息字符串内**：`MixinHotSwap.java:797`（"same session, no restart"）、`MixinInnerClassHotSwap.java:593`（"already refused in this session"）。它们是措辞，不是判据，也没有任何函数读身份去比会话 | 字符串 |
| 进程 B 能否进入 A 的恢复判据？ | **不能**：没有任何通道把 A 的状态交给 B | 无 |

**结论**：产品既没有跨进程状态传递，也没有「同会话」恢复判据。按战役口径，M7 **`NOT_CONSTRUCTED`**，缺的生产机制是：
**①一个由产品自己记录并暴露的会话/引导身份（`bootCount` 或等价物）；②一个能把该身份跨进程传递、并被恢复判据读取的通道。** 两者都不存在。

## 2. 正对照（同一 JVM）

**未执行**。正对照要求同一 `MixinService` 实例、同一 `Mixin Environment` 实例、恢复路径正常执行——`plugin-mixin` 在本仓库是
`compileOnly`，裸 JVM 里没有活的 `MixinService`/`Environment` 可持有；先要 §1 的机制存在，才谈得上「同一实例」。

## 3. 负对照（两个独立 JVM）

**未执行，且不可构造**。若强行只起两个 JVM 比较 PID，差异与「会话身份」无关（两个进程本来就是两个进程），那种对照
**证明不了**任何事。战役明令禁止用测试侧自写 session 判断器冒充产品恢复判据，本批不采用。

## 4. 六项身份观察表

| 项 | 读数 | 说明 |
|:--|:--|:--|
| PID | NOT_MEASURED | 不得单独作 Oracle；单独测量无意义 |
| `MixinService` 对象身份（`identityHashCode`） | NOT_MEASURED | 裸 JVM 无 `MixinService` 实例 |
| `Mixin Environment` 对象身份 | NOT_MEASURED | 同上 |
| `bootCount` | **不存在（0 处）** | 产品未提供该身份 |
| 会话相关状态 | 存在，但**仅进程内静态**（§1） | 无跨进程可读形态 |
| 实际恢复判据结果 | **不存在该判据** | 无函数可比「是否同会话」 |

## 5. 恢复判据的真实结果

**无判据可读**：检索未发现任何以会话身份为输入、输出「同会话/跨会话」的函数。因此「B 不被误识别为 A 的同一会话」
在本产品上**不可能被违反**——这不是一个通过，而是一个不存在的机制（请求原文要求正是这种情形下判 `NOT_CONSTRUCTED`）。

## 6. 判定

VERDICT NOT_CONSTRUCTED

依据：§1 的四项读数（`bootCount` 0 处、mixin 源零持久化/IPC、会话状态仅进程内静态、`session` 仅出现在消息字符串内），
以及 §5 的「无判据可读」。

## 7. 未覆盖

| # | 未覆盖 | 缺什么 |
|:--|:--|:--|
| 1 | 同 JVM 正对照（同一 service/environment 实例、恢复路径正常执行） | 裸 JVM 里没有 `MixinService`/`Environment` 实例 |
| 2 | 两独立 JVM 负对照 | 无跨进程通道（§1），强行跑只会测到 PID 差异 |
| 3 | 六项身份观察 | 同上：四项对象身份无从取，`bootCount` 不存在 |
| 4 | 恢复判据结果 | 判据本身不存在 |

## 8. 复现

```
bash tests/adversarial/mxin3-r3/m7/check.sh            # 期望退出码 4（NOT_CONSTRUCTED）
bash tests/adversarial/mxin3-r3/run.sh --only m7       # 经行分派器同结果（本批未改 run.sh）
```
