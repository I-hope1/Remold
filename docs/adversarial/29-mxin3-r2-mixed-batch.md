# MX-INV-3-R2：多目标混合批次与进程分裂负对照

> **文档类型**：实测记录（读数与判定见 [`docs/status.md`](../../status.md)；机制状态只在 status 登记）

本批在读源码与实跑载体之后**没有**构造出「一拒一合」夹具，原因是 Rejected 目标所属的闸门在裸 JVM 里不可达，
而不是断言缺失。下面把审计结论、缺口与已验证的部分分开写。

## 1. 生产契约审计

| # | 契约 | 位置 | 结论 |
|:--|:--|:--|:--|
| 1 | **批次逐目标处理，不是整批原子拒绝** | `plugin-mixin/src/remold/mixin/MixinHotSwap.java:755` `for (String name : batch)`，`:777` 每目标独立 `RemoldAgent.redefineDynamic(targetClass, originalBytes)` | 「一拒一合」是产品**合法语义**，不需要伪造部分成功 |
| 2 | 每轮重新评估被按住的宿主 | `MixinHotSwap.java:773-774` `if (MixinInnerClassHotSwap.isBlocked(name)) { MixinInnerClassHotSwap.clearBlocked(name); }` | 「恢复轮重新评估」是既有契约，不是本批新增 |
| 3 | 重复追加在同一捕获点是 no-op | `MixinHotSwap.java:74` `PENDING = new LinkedHashSet<>()`、`:84` `PENDING_INNER = new LinkedHashMap<>()` | 容器级去重；「重复追加」应判 `EQUIVALENT`（N3 正式登记） |
| 4 | `BLOCKED` 的所有者 | `MixinInnerClassHotSwap.java:83` `ConcurrentHashMap.newKeySet()`，`:739` `blockHost(hostDotName, syntheticName, why)` | 只有合成内部类中止路径会写 `BLOCKED`；`LAYOUT-REJECT` 在 core，不碰它 |

## 2. Rejected 目标的闸门与前提（这是本批的阻断点）

拒绝发生在 `MixinInnerClassHotSwap.redefineSyntheticSafely(Instrumentation inst, Class<?> live, String name,
byte[] bytes, String hostDotName)`（`MixinInnerClassHotSwap.java:562`，调用点 `:287`）：

- 第一件事就是前提检查 `if (inst == null || live == null || bytes == null) return false;`（`:565`）——**必须有 `live`**，
  即那个合成内部类**已经被平台定义并加载**；
- 闸 1 是成员 schema 变化：`loadedFields` 取自 `live` 的字段表，与 `fresh` 字节的字段表比较（`:582` 起），变化则
  `BLOCKED` 落账并 `return false`（`blockHost`，`:739`）；
- 调用点所在循环把**未加载**的合成类分到 `result.notLoaded`（`:295` 附近的 `notLoaded` 分支），也就是说
  **只有已加载的合成类会走到闸门**。

裸 JVM 里没有平台为 Mixin 生成并 `defineClass` 的合成内部类，因此 `live` 取不到 —— 这与 `docs/status.md`
风险 41（「裸 JVM 里构造不出 Mixin 拒绝面」，测试基础设施边界）登记的是同一件事。

**唯一在裸 JVM 可达的拒绝是 core 的 `LAYOUT-REJECT`**（`BatchLayoutCoordinator` / `LayoutDecisionEngine` /
`DynamicRedefineExecutor`），它的所有者、判据与落点都与合成类闸门不同，**不写 `BLOCKED`**。用它冒充 A 会让
M2/M5/M6 变成对另一条机制的变异，所以本批**不采用**。

## 3. 已执行的契约检查（`tests/adversarial/mx-inv3-r2/run.sh`）

| 行 | 读什么 | 读数 |
|:--|:--|:--|
| `contract-per-target` | 逐目标循环 + 每目标 `redefineDynamic` 两条 grep | PASS |
| `contract-round-reset` | 每轮 `isBlocked`/`clearBlocked` + `PENDING` 是 `LinkedHashSet` | PASS |
| `gate-needs-loaded-synthetic` | 闸门签名含 `Class<?> live`、前提检查、`blockHost` 归属 | PASS |

三行都是对**源码契约**的机械检查，不是行为证据；它们的作用是把「第 1 节的结论凭什么成立」固定在可复跑的命令上。

## 4. M2 / M5 / M6 判定

| 变异 | 判定 | 原因 |
|:--|:--|:--|
| M2 拒绝后错误清除后续请求所需条目 | `NOT_CONSTRUCTED` | 需要 A 真实被拒；见 §2 |
| M5 拒绝后复用陈旧捕获列表 | `NOT_CONSTRUCTED` | 同上 |
| M6 后续合法请求被遗漏 | `NOT_CONSTRUCTED` | 同上 |

三行**不是** `SURVIVED`：没有执行过，不能与「执行了但没杀死」混为一谈。`run.sh` 对它们输出
`NOT_CONSTRUCTED` 并以退出码 **3**（INCONCLUSIVE）结束——永远不会以 0 收尾。

## 5. M7 进程分裂负对照

判定 `NOT_CONSTRUCTED`，理由与 §4 同源但其自身设计也不成立：M7 的第一步是「进程 A 触发拒绝」，而这正是 §2
构造不出的那一步。若跳过它、只起两个裸进程比较 PID，得到的差异与「会话身份」无关——两个进程本来就必然是不同
进程，那样的对照**证明不了**恢复判据会不会把跨进程误判为同会话。因此本批不提交一个只有 PID 差异的假对照。

同会话主场景**本批未重跑**：`tests/adversarial/mixin-capture/session-recovery.sh` 的既有读数未被本批触碰（对该目录零改动），但「仍然通过」属于未取到的读数，不计入本批结论。

## 6. 缺口：需要什么才能构造

| # | 缺什么 | 说明 |
|:--|:--|:--|
| 1 | 一个由平台定义并加载的合成内部类 | 有它，`redefineSyntheticSafely` 才能拿到 `live`；在真宿主（Fabric/Forge）或能在裸 JVM 里真正 drive Mixin 定义合成类的夹具里可达 |
| 2 | 同批次第二个合法目标 | 有了 (1) 之后才有意义；本批未构造 |
| 3 | 跨进程身份读取 | 若要重做 M7，拒绝面必须先可达，否则五项读数只反映「两个进程」，不反映会话身份 |

## 7. 复现

```
bash tests/adversarial/mx-inv3-r2/run.sh            # 期望退出码 3：三行 PASS + 四行 NOT_CONSTRUCTED
bash tests/adversarial/mx-inv3-r2/run.sh --list     # 行名
bash tests/adversarial/mx-inv3-r2/run.sh --only m2-kill
```
