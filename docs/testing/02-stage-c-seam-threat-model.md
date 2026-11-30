# Stage C 注入槽位的威胁模型（`TwoPhaseCoordinator.STAGE_C_OPERATION`）

> **文档类型**：决策记录（本文件记录"发行包里的 Stage C 注入槽位在什么威胁模型下可接受"这项判断与其前提；机制状态、残余风险登记与验收证据一律以 [`docs/status.md`](../status.md) 为准）

## 1. 为什么要有这份文档

两阶段重定义的 Stage C 需要在测试里被"确定性地失败一次"，才能验证事务状态机（回滚 / 台账不推进 / 旧版本仍可用）。为此生产类 `core/src/remold/TwoPhaseCoordinator.java` 里保留了一个**包可见**的注入点：

```java
interface RedefineOperation { boolean redefine(ClassDefinition[] defs); }
static volatile RedefineOperation STAGE_C_OPERATION;
// 调用点：if (stageCOp == null || !stageCOp.redefine(defs)) inst.redefineClasses(defs);
```

测试端（`core/testseam/remold/StageCSeam.java` + `tests/src`）利用"同包 + 同加载器"给它赋值。这条缝是为了让**测试**能注入失败；它不是给使用者的扩展点。

PR #103 的审查阻断项是"生产可达的注入能力"：早期实现会在默认关闭的缝上再读 `-Dremold.test.stageCInjectedFailure`、用 TCCL/系统加载器 `Class.forName` 任意类并反射调用，任何插件一次 `System.setProperty(...)` 就能武装它并让真实 `Instrumentation.redefineClasses` 被跳过。那段能力已整体移出可发布产物。

**本文档要防的是另一种更省事的说法**：把"测试实现不在发行 JAR"写成"发行 JAR 完全不存在注入槽位"。后者不成立——槽位本身就在生产类里。

## 2. 能力边界（发行物里到底有什么、没有什么）

| 维度 | 事实 |
|:--|:--|
| 槽位默认值 | `static volatile RedefineOperation STAGE_C_OPERATION` 初始为 `null`，类初始化时不赋值 |
| 生产类里的武装入口 | **无**。没有系统属性读取、没有 `Class.forName`、没有反射调用、没有"按名字解析实现"的路径 |
| 武装类本体 | `remold/StageCSeam` 只编译进 `remold-agent-testseam.jar`（`:core:testSeamJar`），不在 `remold-agent.jar` |
| 机器验收 | `:core:verifyReleaseAgentHasNoTestSeam`（挂 `check`）解开两个 jar 断言：发行 jar 里 `remold/StageCSeam*` 条目为 0、含武装属性名的条目为 0、`TwoPhaseCoordinator.class` 无 `getProperty`；同时断言 testseam jar **确有**该类（防验收恒真） |
| 默认关闭的回归 | `tests/src/remold/StageCSeamDefaultOffTest`：槽位包可见且为 `null`；设了 `-Dremold.test.stageCInjectedFailure` 之后仍真调 `redefineClasses` |
| 槽位可见性 | **包可见**（`interface`/字段都没有 `public`）。跨包无法直接引用，但不阻止同包代码，也不阻止反射 |

## 3. 残余风险：谁能给槽位赋值

`STAGE_C_OPERATION` 是 JVM 内存里的一个静态字段，**JVMTI/agent 或任意同包代码都能写它**。能给这个槽位赋值的现实条件：

1. 代码与 Remold 共用**同一个定义类加载器**（agent jar 的加载器），并且能进入 `remold` 运行时包（同包名 + 同加载器 = 运行时包相同）；
2. 或者能拿到 `Instrumentation`/反射能力去写该字段（反射写需要 `setAccessible` 跨包通过，且同样受模块封装约束）；
3. 或者用另一个 agent 在同一个 JVM 里做字节码替换（这层完全等价于"JVM 已被同权限代码接管"，不属于 Remold 的信任边界）。

在条件 1 成立时，**仍可**把槽位设成一个返回 `true` 的实现，从而让 Stage C 的 `redefineClasses` 被跳过，而 Remold 继续推进缓存与 changeset 台账——这正是 PR #103 阻断项的可观测后果。

发行 jar 里没有武装代码，降低了"无意中被启用"的概率；它不构成对条件 1 的防护。

## 4. 威胁模型判定

| 威胁模型 | 结论 |
|:--|:--|
| 不含"同加载器 / 同运行时包的恶意代码"（即：信任 JVM 内已加载的第三方代码不主动篡改 agent 内部字段） | **可接受**。槽位作为内部测试扩展点保留：默认 `null`、无武装入口、武装类不在发行物，配合 `verifyReleaseAgentHasNoTestSeam` 与 `StageCSeamDefaultOffTest` 两道机器验收。 |
| 要求发行包**彻底不存在** Stage C 注入能力（连"能被赋值的字段"都不允许留在生产类里） | **当前实现不满足**。消解路径是把 Stage C 调用点抽成可替换构建变体：生产构建里直接调 `inst.redefineClasses(defs)`、测试构建里换成带槽位的实现（例如 `testseam` 源码集提供 `StageCCall` 的替身类，生产源码集只保留无条件调用），再用"生产类里不存在该字段"的字节码断言锁死。这项改动需要动 `core/` 生产代码与构建变体，**不在本轮范围**。 |

**本轮采信的判定是第一种**：威胁模型不含"同加载器恶意代码"。理由与前提一并写明：Remold 运行在用户自己的 JVM 里、与用户的 Mod/插件同权限，任何能在同运行时包里写字段的代码，本来就能直接调 `Instrumentation` 做任意字节码替换——在这个前提下"槽位可写"不额外扩大攻击面；真正要防的是"**无需任何权限、任何插件一行 `System.setProperty` 就能启用的注入通道**"，而那条通道已经随 PR #103 的修改消失。

## 5. 明确禁止的表述

- **禁止**："发行 JAR 完全不存在注入槽位" / "生产类不可能注入 Stage C 失败"
- **禁止**："`STAGE_C_OPERATION` 无法被赋值"
- **准确**："发行 JAR 里没有武装实现与属性入口；槽位本身（包可见、默认 `null`）仍在生产类中，同加载器同包代码可赋值"
- **准确**："默认关闭 + 无武装入口 + 发行物无武装类；`STAGE_C_OPERATION == null` 只证明默认关闭，不证明生产无法启用"

最后一条是 PR #103 审查里原话保留的边界：**"默认关闭"永远不等于"不可启用"**，把两者混为一谈就是上一轮阻断项的措辞根源。

## 6. 与其它文档的关系

- 机制状态、残余风险编号与验收证据：[`docs/status.md`](../status.md)（风险 35）。
- Gate 侧与本槽位无关的一条合并规则：改 `core/**` 的 PR 必须让对抗探针真跑且成功，见 [`ci-merge-gate.md`](ci-merge-gate.md)。
- 战报与现场复盘：[`docs/battles/`](../battles/README.md) 中 `BATTLE-20261130110629-2757-ANALYSIS.md`（P0-1 的原始处置记录）。
