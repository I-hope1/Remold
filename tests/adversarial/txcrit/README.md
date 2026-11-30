# TX-CRIT：Stage C 失败后的运行时可信度

> **文档类型**：实测记录（本文件只记录读法与读数口径；机制状态与残余风险以 [`docs/status.md`](../../../docs/status.md) 为准）

```
bash tests/adversarial/txcrit/run.sh              # 全部场景，逐场景一个真实 JBR 子进程
bash tests/adversarial/txcrit/run.sh --strict      # CI 口径：状态与两轴必须符合声明，硬判据不得破
bash tests/adversarial/txcrit/run.sh --strict --only real-jvm-reject
```

## 0. 两个产物：发行 jar 与 testseam jar

| 产物 | 内容 | 谁用 |
|:--|:--|:--|
| `core/build/libs/remold-agent.jar`（`:core:shadowJar`） | 发行 agent。**不含任何 Stage C 注入入口**：`TwoPhaseCoordinator` 里只有一个默认 `null` 的**包可见**槽 `STAGE_C_OPERATION`，既不读系统属性、也不反射加载任何类 | 生产、其余探针、CI |
| `core/build/libs/remold-agent-testseam.jar`（`:core:testSeamJar`） | 发行 jar + `core/testseam/remold/StageCSeam.java`（武装逻辑、调用计数、拒绝记录器） | 仅 `txcrit` |

`bash tests/adversarial/txcrit/run.sh` 用的就是 testseam jar；**发行 jar 无法被武装**（这是要求，不是缺陷）。
机器校验：`:core:verifyReleaseAgentHasNoTestSeam`（挂在 `check`）解开两个 jar，断言

1. 发行 jar 里没有 `remold/StageCSeam*.class`；
2. 发行 jar 任一 entry 的字节里都不含 `remold.test.stageCInjectedFailure` / `...Calls` / `...ArmFile` / `...SinglePhase`；
3. 发行 jar 的 `remold/TwoPhaseCoordinator.class` 不含 `getProperty` 常量；
4. **testseam jar 确实有** `remold/StageCSeam.class`（否则这条验收会恒真）。

## 1. 判据

四态，必须二选一写死，**不允许"没报错就算好"**：

| 状态 | 含义 | 处置 |
|:--|:--|:--|
| `RECOVERABLE` | 全部行为判据通过，且之后一次合法热更落地 | 可继续热更 |
| `POISONED` | 进程还活着，但一致性不可证（见下方 hazard） | 需要重启 |
| `VM_FATAL` | JVM/子进程已死（保留 `hs_err`） | 重启 + 上报缺陷 |
| `INCONCLUSIVE` | 载体无法判断（含**未知模式**） | **永远不算绿** |

判据分三类，写进 `results/criteria/<场景>.tsv`（`<名字>\t<true|false>\t<hard|hazard|info>`）：

- **hard**：不变量，无论期望状态都必须成立；破一条 `--strict` 非零退出。
- **hazard**：记录即判 `POISONED`，但**它正是该场景要暴露的现象**（例：宿主与匿名类各跑一套体）。
- **info**：只记录不影响判决。

**每条场景有两个轴**（报在 `TXCRIT-VERDICT` 与汇总表里）：

- `stateAtFailure`：**失败当刻**的状态（历史轴）。`POISONED` 是对那一刻的判断。
- `state` / `finalState`：**一次合法热更落地之后**的状态（最终轴）。历史轴 POISONED 不等于运行时永远不可用。

## 2. 场景（8 个 + 1 条自检）

| 场景 | 故障源 | stateAtFailure | finalState | 说明 |
|:--|:--|:--|:--|:--|
| `control` | 无 | RECOVERABLE | RECOVERABLE | 真实两阶段路径仍能热更 |
| `injected` | 边界注入，1 轮 | RECOVERABLE | RECOVERABLE | 仅事务记账：失败轮的 requeue 在同窗口内收敛 |
| `injected-persistent` | 边界注入，持续多轮 | RECOVERABLE | RECOVERABLE | 停在 Stage-A-consistent 态，解除后一次合法热更落地 |
| `group` | 无（对照） | RECOVERABLE | RECOVERABLE | 宿主 + 被重编号匿名类整组真能生效 |
| `group-inject` | 边界注入，持续多轮 | **POISONED** | RECOVERABLE | 失败当刻：宿主旧体 + 匿名类新体（组半生效）；解除注入后合法热更落地 |
| `group-stuck` | 组 + 注入不解除 | **POISONED** | RECOVERABLE | 武装期间合法热更**不得**推进；解除后必须推进（真对照） |
| `injected-stuck` | 注入永不解除（负控） | **POISONED** | **POISONED** | 两轴都是"没有安全续跑" |
| `real-jvm-reject` | **真实 JVM 拒绝** | RECOVERABLE | RECOVERABLE | 见 §3；拒绝类被会话级熔断（需重启），恢复证明落在另一个类 |
| `selfcheck-unknown-mode` | 未知模式 | none | **INCONCLUSIVE** | 未知模式必须 exit 2，禁止回落成任何真实场景 |

## 3. real-jvm-reject：真实 JVM 拒绝是怎么拿到的（本机实测结论）

上一版把"删方法"当成 JVM 会拒绝的重定义，实测是错的，这一条必须写清楚：

- **删方法**：JBR 21 + `-XX:+AllowEnhancedClassRedefinition` **接受**（`changed=1 applied=1`，无异常）；
- **父类/接口变更**：Remold 自己的门禁先拒（`HIERARCHY-CHANGED`），到不了 JVM；
- **返回类型不匹配的方法体**：`ireturn` 改成 `areturn`（合法操作码、合法 class 文件）也被 JBR **接受**；
- **去掉具体方法的 `Code` 属性**：JVM 解析阶段拒绝——内部异常缓冲区记录
  `ClassFormatError: Absent Code attribute in method that is not native or abstract`，对上层抛
  `java.lang.InternalError`。这是目前唯一稳定可得、且发生在 Stage C 的真实 JVM 拒绝。

因此夹具是"加一个字段（Stage A 有可验证的结构效果）+ 把 `value()` 的 `Code` 属性去掉（Stage C 被 JVM 拒）"，
硬判据缺一不可：Stage A 结构生效、Stage B 补丁生效、**真实 `redefineClasses` 调用计数 ≥ 1**、
**JVM 抛出的拒绝类型与因果链**、旧体仍可调用、台账未推进、**另一个类**上的后续合法热更落地且台账只 +1。

真实拒绝会触发产品自身的会话级熔断（该类本会话不再重定义、需重启），所以"后续合法热更成功"这条
**不能拿被拒类来证明**——这也是与上一版假阳性最本质的区别。

## 4. 注入缝与武装

生产 `TwoPhaseCoordinator`：

```java
interface RedefineOperation { boolean redefine(ClassDefinition[] definitions) throws Exception; }
static volatile RedefineOperation STAGE_C_OPERATION;   // 包可见、默认 null、无人赋值
```

Stage C 调用点形如 `if (op == null || !op.redefine(defs)) inst.redefineClasses(defs);` —— `null` 走真调用。
武装逻辑全在 `core/testseam/remold/StageCSeam.java`（同包同 loader，故能赋值那个包可见槽），由 probe 通过
`Class.forName("remold.StageCSeam")` 调用；`-javaagent` 的 jar 会被追加到系统类路径，因此 agent 类与 probe
共享一个运行期包，`arm()/disarm()` 无需公开 API。

| 参数 | 作用 |
|:--|:--|
| `-Dremold.test.stageCInjectedFailure=<fqcn>` | 鸭子类型 `redefine(ClassDefinition[])`；返回 `true` = 已处理 |
| `-Dremold.test.stageCInjectedCalls=N` | 让接下来 N 次 redefine 调用失败（1 个类的两阶段一轮 = bulk + 逐类重试 = 2 次） |
| `-Dremold.test.stageCInjectionArmFile=<path>` | 文件存在期间**每次** redefine 都失败，由 probe 精确控制起止（持久/负控场景用） |

## 5. 变异检查（`battle_mutation` logic，`test_cmd` = 重建 jar + `run.sh --strict`）

| 变异 | 结果 | 被哪条判据击杀 |
|:--|:--|:--|
| 未知模式回落到 `runSwap`（删掉 `default -> INCONCLUSIVE`） | KILLED | `selfcheck-unknown-mode` 必须是 INCONCLUSIVE/exit 2 |
| testseam 类被打进发行 jar | KILLED | `:core:verifyReleaseAgentHasNoTestSeam` |
| `VcsCommitGate.shouldCommit` 恒 true | KILLED | `failedStageC-ledgerNotAdvanced` |
| Stage C 逐类失败计为成功 | KILLED | 同上（台账被推进） |
| Stage C 把 rollback 组回填为成功 | **SURVIVED**（挂账） | 无——见下 |

rollback 组变异为何打不死：Stage A 已提交宿主新结构，changeset 本就点名宿主；匿名类那半走注入器路径，
不经过 Stage C 的 rollback 集合；宿主旧体由 A/C 决定、与该集合无关。手动施加同一变异后所有允许使用的
Oracle 读数**逐字相同**，要杀只能直接读 `RedefineOutcome.rolledBack`，与本批"禁用内部对象/报告文本当判据"
冲突，故按已接受缺口挂账（详见 [战役战报](../../../docs/battles/BATTLE-20261130084522-2585-ANALYSIS.md) §7）。

## 6. 产物

`results/summary.tsv`（首行表头 `mode/stateAtFailure/finalState/exit/secs/hs_err`，列序与屏幕表格一致）、`results/criteria/<场景>.tsv`、
`results/logs/<场景>.log`（`OBS txcrit.*` + `TXCRIT-VERDICT`）、`results/logs/<场景>.hs_err`（有则判 `VM_FATAL`）。
`hs_err` 搜索路径在汇总表上方显式打印。`results/` 已 gitignore。
