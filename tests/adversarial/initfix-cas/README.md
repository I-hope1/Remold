# IF-X10：同字段条件 CAS 竞争（批次 ICAS · 战役 battle-20261130125836-603c）

> 入口：`bash tests/adversarial/initfix-cas/run.sh --strict`
> 只加测试与观测：本载体不改 `core/` 任何生产语义。

## 1. 它回答什么问题

当 InitFix 的条件写（`KIND_CONDITIONAL`）在同一字段上与另一个写入者竞争时：

1. 两个竞争者**同一旧值、不同新值**时，是否最多一个成功、失败者绝不覆盖获胜者？
2. 业务线程**先写入**非默认值时，补丁是否仍然不覆盖它？
3. 这些性质是否只在"直接调 CAS"时成立，而在**真实两阶段热更的补丁代码**里也成立？

## 2. 真实写入路径（为什么不模拟）

| 环节 | 生产实现 | 载体如何触达 |
|:--|:--|:--|
| 条件写调用点 | `core/src/remold/ref/InitFixPatchEmitter.java#rewriteFieldPuts` 把补丁里的 `PUTFIELD`/`PUTSTATIC` 改写成 `invokedynamic` | 不改写：载体通过 `HotswapBridge.bootstrap(...)` 链接**同一个** `ConstantCallSite`，也就是 JVM 会给该 indy 链接到的那个 `MethodHandle` |
| 条件 CAS 本体 | `core/src/remold/ref/HotswapBridge.java#conditionalFieldCallSite` → `conditionalPutter(valType)`（`compareAndSetInt/Long/...`；`float/double` 走 raw bits；子字类型走整字 CAS 循环） | 同一模板、同一 offset 绑定，无替身 |
| 补丁执行 | `core/src/remold/ref/InitFixRuntimeDriver.java#applyPatch`（外部入口 `InitFix.afterRedefine`） | 真实两阶段热更：`InitFix.transform` → `redefineClasses(Stage A 骨架)` → 竞争窗口 → `InitFix.afterRedefine` → `redefineClasses(v2)` |
| 存活实例枚举 | `collectRawInstancesForPatch`：优先 JVMTI 批扫描，否则 `LibTool.getInstances`，再否则 `InstanceTracker` | 探针进程没有原生库，走 `InstanceTracker.register(...)`（与其他载体同一 test-only 注册口） |
| 跳过计数 | `HotswapBridge#RECORD_CONDITIONAL` → `drainConditionalStats()` 的 `owner#field` → `[written, skipped]` | 只作**前置证据**（写入确实发生并被跳过），判定不依赖它 |

`KIND_CONDITIONAL` 的 indy 描述符返回 `void`，所以**竞争腿**用同一模板的批量形态
`KIND_CONDITIONAL_BATCH`（生产里 indy 描述符以 `Z` 结尾，见 `InitFixPatchEmitter#emitBatchSliceBody`）来读回
每个竞争者的 CAS 结果；写入路径、模板、offset 完全一致，只有"能不能读到返回值"不同。

## 3. 场景表

| 场景 / 对照 | 变形 | 业务终局断言 |
|:--|:--|:--|
| `cas-race` / `main` | 6 个字段槽（`int`、`long`、`float`、`double`、引用、`static int`）× 200 轮，两线程 `CyclicBarrier` 同起跑，A 写 100、B 写 200，旧值都是类型默认 | 每轮 `both_succeeded=0`、`neither_succeeded=0`（恰好一个赢）；存活值 == **获胜者**的值；失败者从不覆盖；两种胜序都出现（不是"总是 A 赢"） |
| `cas-race` / `plain-write` | 对照组：把条件写换成 `KIND_FORCE` 无条件写，判定不变 | 必须红：两个写入者都"成功"，"最多一个成功"被打破 |
| `cas-race` / `loser-overwrite` | 对照组：失败者忽略自己的 CAS 结果、照样写入（仍如实上报 CAS 结果） | 必须红：存活值不再等于获胜者的值（`round 0: winner=A final=200`） |
| `cas-business-first` / `main` | 业务线程先把字段写成非默认值（42 / 42L / true / 42.5f / 42.5d / "biz"），随后补丁按类型默认值条件写 | 200 轮里业务值 200/200 保留；补丁不覆盖 |
| `cas-business-first` / `force-write` | 对照组：补丁侧换成无条件写，判定不变 | 必须红：业务值被覆盖 200/200 |
| `cas-business-first` 附加读数 | 业务写入 `-0.0f` | raw bits 非零 → 条件写必须跳过（`negative_zero_kept=true`） |
| `two-phase-race` / `main` | 真实两阶段热更：v1 无 `added*`，v2 加 6 个带初值的字段；Stage A 之后、补丁之前，业务线程持续往 20 个已发布实例中的 10 个写入 42/false/"biz" | 未触碰实例 == 初值（补丁没被静默丢弃）；触碰实例 ∈ {初值, 业务值}；**没有任何第三值** |
| `two-phase-race` / `no-business` | 对照组：窗口内不写 | 20/20 全部落到初值 |
| `two-phase-race` / `no-patch` | 去触发对照：跳过补丁步骤 | 必须红：0/20 落到初值，证明"初值落地"由补丁引起，而不是 redefine 本身 |

判定只看已发布实例的字段值；`arrivals_both`、`both_succeeded`、`engine_skipped`、`business.writes` 都只是
"竞争确实发生过"的前置证据（C1：不得用计数或日志代理终局）。

## 4. 实测读数（Linux aarch64 / 2 核 / JBR 21.0.8，`--strict`，200 轮）

| 行 | 结果 |
|:--|:--|
| 胜序分布 `int` | A 67 / B 133 |
| 胜序分布 `long` | A 101 / B 99 |
| 胜序分布 `float` | A 37 / B 163 |
| `double` / 引用 / `static int` | 两种胜序都出现（见 `results/cas-race-main.log` 的 `race.*.a_wins/b_wins`） |
| 双成功 / 零成功 / 错终值 / 失败者覆盖 | 0 / 0 / 0 / 0（全部槽位，各 200 轮） |
| 业务先写 | 6 个槽位各 200/200 保留；`engine_skipped` 逐字段 200（补丁确实尝试过并被跳过） |
| `-0.0f` | 保留为 `-0.0f`，raw bits 非零 |
| 两阶段热更 | `patched_clean=10`、`carried_business=10`、`third_value=0`、窗口内业务写入 ≈2.7 万次 |
| 进程退出码 | 0（`pass=7 fail=0 control_bad=0 crash=0 inconclusive=0`） |

对照行（必须红，均按预期红）：`cas-race/plain-write`（双成功）、`cas-race/loser-overwrite`（存活值是失败者的）、
`cas-business-first/force-write`（业务值被覆盖）、`two-phase-race/no-patch`（初值不落地）。

## 5. 变异与反空转

- 变异检查由本载体的四条对照承担（`battle_mutation` 只打产品实现，`tests/` 会被拒改）：把条件 CAS 换成无条件写
  （`cas-business-first/force-write`）→ 业务值被覆盖 → 断言红；**让失败者覆盖获胜者**（`cas-race/loser-overwrite`）
  → 存活值变成失败者的值 → 断言红；把条件写换成"都写入"（`cas-race/plain-write`）→ 双成功 → 断言红；
  去掉补丁步骤（`two-phase-race/no-patch`）→ 初值不落地 → 断言红。每条对照只打红一个失败原因。
- 去触发 / 换无关输入两种对照齐备：`no-patch`（去触发）、`force-write` / `plain-write` / `loser-overwrite`（换写入实现）。
- 同一 seed 语义：本载体不用随机数，竞争由 `CyclicBarrier` 固定起跑，胜负分布来自真实调度。

## 6. 边界（本载体能说什么、不能说什么）

- 能说：在所测运行时与字段槽位上，条件写与业务写竞争时的**终局**符合"最多一个写入者成功、失败者不覆盖、
  业务先写不被覆盖"；真实两阶段补丁也满足同一条。
- 不能说：`PENDING` 弱键生命周期缺口（`synchronizedMap(WeakHashMap)` 的弱键清理与会话存活）已被覆盖——那条缺口
  在本战役里**独立登记为 IF-X11**，需要专门的弱键/TTL 夹具，本载体不涉及。
- 不能说：字段描述符变更、字段删除、方法签名变更（AGENTS.md §1 明确不在 InitFix 范围）。
- 不能说：`@RemoldReinit(OVERWRITE)` 的语义被破坏——本载体只把无条件写当作**对照**（它本来就应当覆盖）。
- 不能说：非增强 JDK 上的行为；`run.sh` 缺 JBR 时打印 `INITFIX-CAS-SKIP` 并以非零退出（`--strict` 下不假绿）。

## 7. 复现

```bash
bash tests/adversarial/initfix-cas/run.sh --strict          # 全部行（约 1–2 分钟）
bash tests/adversarial/initfix-cas/run.sh --only cas-race   # 单场景
IC_ROUNDS=50 bash tests/adversarial/initfix-cas/run.sh      # 快速迭代
JBR_HOME=… bash tests/adversarial/initfix-cas/build.sh      # 只编译（api+core 源码 + 夹具 + 探针）
```

现场：`results/<scenario>-<control>.log`（每次运行覆盖）、`b/logs/engine-compile.log`、`b/logs/hs_err_*.log`。
可调：`IC_ROUNDS`（默认 200）、`IC_INSTANCES`（20）、`IC_BIZ_WINDOW_MS`（80，窗口内至少写 20×触碰实例次）、
`IC_TIMEOUT`（600s）。`build.sh` 需要 `JBR_HOME` 的 `javac`、ASM jar 与一个 `jar` 工具。
