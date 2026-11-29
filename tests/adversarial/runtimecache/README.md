# 运行时缓存与旧调用路径对抗探针（runtimecache · T04/T06 · 战役批次 D）

本探针回答一个问题：**一次真实的 `Instrumentation.redefineClasses` 之后，哪些运行时缓存与旧调用路径
仍指向旧实现（静默旧值），哪些会自动跟随新字节码？** 它不验证 Remold 的安全门逻辑本身，而是把
Remold 的门禁/补丁策略所依赖的**运行时缓存语义**变成可复现、可归因的读数与断言。

覆盖台账缺口 #5（`getDeclaredFields()` 口径）、#6（类级泛型签名检测缺位）、#7（`CallSite` 三族）、
#8（`Proxy` + 接口演化），并补齐批次标题里的 `ReflectionData` / `enumConstants` / `MethodHandle` /
`VarHandle` / `Lambda` 行为矩阵。根因背景见 [`docs/offset/01-offset-and-reflection-cache.md`](../../../docs/offset/01-offset-and-reflection-cache.md)、
[`docs/runtime/04-enum-constant-append-infeasibility.md`](../../../docs/runtime/04-enum-constant-append-infeasibility.md)；
实现状态唯一真相源是 [`docs/status.md`](../../../docs/status.md)。

## 1. 形态

- 纯 `javac` + `java`，**不注册 Gradle 任务**（`tests/build.gradle` 属批次 B 独占），不依赖 Remold agent jar。
- 探针自带最小 `premain` agent（只暴露 `Instrumentation`），逐场景真实调用 `redefineClasses`。
- **一个场景一个 JVM**：redefine 进程内不可回滚，崩溃/污染不得串场景（战役不变量 A3）。
- 固定输入、无随机数：`SEED = 0`；`run.sh` 会打印该行。同一输入重复执行必须得到同一判定。

## 2. 判定词汇与判定纪律

| 判定 | 含义 | 处置 |
|:--|:--|:--|
| `PASS` | 全部断言落在业务终局（值 / 引用身份 / 行为返回 / 运行时一致性），且符合期望 | 通过 |
| `PASS:<reading>` | 断言通过，但附一条**具名上游读数**（如陈旧调用路径、缓存类复用） | 通过（读数要进战报） |
| `REJECT` | JVM 拒绝该 redefine；断言证明旧版本仍可用 | 通过（拒绝 ≠ 失败） |
| `EXPECTED-VICTIM` | 已登记的**上游受害者**（本批次为漂移槽位上的 `VarHandle`）仍指向旧物理槽位 | 通过（读数即门禁依据） |
| `KNOWN-GAP` | 探针断言"产品侧检测当前为静默"，即缺口本身被钉死 | 通过（缺陷候选进战报，不自己改 core） |
| `FAIL` | 断言不成立 / 场景抛异常 / 无 `VERDICT` 行 | 阻断（`run.sh` 退出 1） |

纪律：`assertDoesNotThrow`、"调用成功"、日志行、计数器、`PatchReport` 状态**一律不作为通过依据**；
每处断言都写出期望值与实际值。缺断言处只报 `OBS` 读数并在下文标注"仅读数、不设断言"。

## 3. 环境与运行

```bash
JBR_HOME=/opt/idea/jbr bash tests/adversarial/runtimecache/run.sh   # 验收命令（缺产物会自动 build）
bash tests/adversarial/runtimecache/build.sh                        # 只编译
```

| 变量 | 用途 | 默认 |
|:--|:--|:--|
| `JBR_HOME` | 具备增强重定义能力的 JBR/JDK（需 `bin/javac`；run 时加 `-XX:+AllowEnhancedClassRedefinition`） | `/opt/idea/jbr` |
| `JAR_TOOL` | 可选：打包 premain agent 的 `jar`（JBR SDK 无 `bin/jar`，脚本依次回退到本机 JDK 的 `jar`、`python3`） | — |

读数是 JBR **21.0.8** + 默认分层编译（`-XX:+AllowEnhancedClassRedefinition`）下的一次完整运行；
原始输出落 `build/logs/all.log`（`**/build/` 已 gitignore），逐场景日志 `build/logs/<scenario>.log`。

## 4. 场景表（20 场景 / 20 个 JVM）

| 场景 | 变更形态 | Oracle | 期望 | 判定落点 / 依据 |
|:--|:--|:--:|:--|:--|
| `fields-declared` | 加 `long c` + `Object d`（布局漂移），改 `run()` 体，加 `extra()` | R+V | `PASS` | `getDeclaredFields()` 的 name/type 集合 == V2 声明（缺口 #5）；预存 `Field` 句柄读到活值；偏移只报读数 |
| `fields-control-noop` | 不 redefine | 对照 | `PASS` | 同一断言在无触发时读到 V1 字段集、`run()==v1`（去触发必红） |
| `fields-control-unrelated` | 只改 `run()` 体（成员表不变） | 对照 | `PASS` | 字段集仍为 V1 而 `run()==v2body`（换无关输入：断言绑在字段变化上） |
| `methods-cache` | 同上 | R+B | `PASS` | `getDeclaredMethods()` 见 `extra`；**redefine 前取得的 `Method` 句柄调用落到新体** |
| `methods-control-noop` | 不 redefine | 对照 | `PASS` | 无触发时既无 `extra`、旧句柄仍 `v1` |
| `enum-constants` | 枚举只改 `body()` 体（常量集不变） | R+I+B | `PASS` | `getEnumConstants()` 内容/常量身份保持；`valueOf` 同一对象；旧 `Method` 与 `EnumMap`/`EnumSet` 一致 |
| `enum-control-noop` | 不 redefine | 对照 | `PASS` | 无触发时 `body()==1`、常量集 `[RED, GREEN]` |
| `enum-append` | 追加常量 `BLUE` | R+B | `PASS:stale-enum-cache` / `REJECT` | 断言"追加常量**永不**一致可见"（无静默成功）；§7 读数给出具体形态 |
| `methodhandle` | 布局漂移 + 改体 | B+I | `PASS` | redefine 前的 getter/setter/unreflectGetter/findVirtual 句柄：读值正确、**写入不污染相邻引用槽**、调用落新体 |
| `mh-control-noop` | 不 redefine | 对照 | `PASS` | 无触发时句柄读 7、`run()==v1` |
| `varhandle` | 布局漂移 | I+B | `EXPECTED-VICTIM` / `PASS:self-healed` | 目标字段选**真漂移**的 `b`（16→24）；先业务写 `sentinel` 再用句柄读，排除"旧槽恰好同值"的假阳性 |
| `callsite` | 改静态方法体 | B | `PASS` | 三族 `ConstantCallSite`/`MutableCallSite`/`VolatileCallSite` 的 `target` 与 `dynamicInvoker` 都落**新体**；`ConstantCallSite.setTarget` 被拒绝（契约） |
| `callsite-control-noop` | 不 redefine | 对照 | `PASS` | 无触发时仍是 `v1` |
| `proxy-dispatch` | 改被代理实现类方法体 | B+I | `PASS` | **真** `Proxy.newProxyInstance` 实例的分派与缓存接口 `Method` 都落新体；代理类仍实现同一接口对象 |
| `proxy-control-noop` | 不 redefine | 对照 | `PASS` | 无触发时分派仍 `v1` |
| `proxy-evolve` | 接口加抽象方法 `two()` | B | `PASS:proxy-class-cache-stale` / `REJECT` | 旧代理实例调 `two()` 抛 `AbstractMethodError`；重建实例复用缓存代理类 → 仍 `AME`；旧方法仍正常分派 |
| `lambda` | 改 lambda 体（合成方法在宿主内） | B+I | `PASS:lambda-body-refreshed` / `PASS:STALE-LAMBDA-BODY` | redefine 前创建的实例与新建实例**判定一致**（不得出现每实例不同的陈旧分支），`direct()` 落新体 |
| `lambda-control-noop` | 不 redefine | 对照 | `PASS` | 无触发时仍是 `v1-const` / `v1-direct` |
| `classsig-detect` | 只改类级泛型签名（`extends ArrayList<String>`→`<Integer>`） | 纯字节 | `KNOWN-GAP` | 复刻"成员级比较"的字节口径：成员级报 `<none>`、类级签名确有差异；换成员级签名变化时可报出（灵敏度对照）→ **检测静默**（缺陷候选 D-GAP-1） |
| `classsig-runtime` | 同上 | R | `PASS:refreshed` / `PASS:STALE-CLASS-SIGNATURE` | redefine 后 `getGenericSuperclass()` 读数（仅读数语义：不抛异常；刷新与否按实测写死判定后缀） |

负对照（不变量 B2）在表中占 6 个场景：`fields-control-noop`/`fields-control-unrelated` /
`methods-control-noop` / `enum-control-noop` / `mh-control-noop` / `callsite-control-noop` /
`proxy-control-noop` / `lambda-control-noop`——去触发与换无关输入两类都齐（`*control-noop` 为去触发，
`fields-control-unrelated` 为换无关输入；`classsig-detect` 内建成员级灵敏度对照）。

### 4.1 反空转（B2）实测

去触发与换无关输入两类对照都在 `run.sh` 的固定场景集里（不是注释里的声明）。另做一次**手工变异**证明
断言真的咬得住：在 `/tmp` 的一次性副本里删掉 V2 追加的两个字段后重跑，`fields-declared` 立刻变红并
点名唯一失败的断言——

```
CHECK FAIL getDeclaredFields() name/type set equals the V2 declaration
  [expected=[a:int, b:java.lang.Object, c:long, d:java.lang.Object] actual=[a:int, b:java.lang.Object]]
```

同时 `methods-cache` / `enum-constants` 保持绿（变异只打在被测目标上）。`battle_mutation` 会拒绝改
`tests/**` 下的路径（变异必须打在被测实现上），本批次按 BRIEF 声明 `require_mutation:false`：探针是
纯新增的测试载体，不改产品代码，故以"内建负对照 + 一次性副本手工变异"作为反空转证据。

## 5. 关键读数（JBR 21.0.8 一次完整运行，逐字取自 `build/logs/all.log`）

| 观测 | 读数 |
|:--|:--|
| `fields.before` → `fields.after` | `[a:int, b:Object]` → `[a:int, b:Object, c:long, d:Object]`（== V2 声明） |
| `offsets.before` / `offsets.after` | `a=12 b=16` / `a=12 b=24`；**`offsets.delta` = `a=0 b=8`**（引用槽真的漂移了） |
| `offset.staleFlag` | `consistent`——redefine 后**预存 `Field` 报的偏移 == 新建 `Field` 报的偏移**（无陈旧偏移） |
| `newField.c.value` | `0`（DCEVM 只加槽不跑初值；补写属 InitFix，不在本批次） |
| `methods.after` | `[a, b, extra, run, setA, setB, tag]`；`methods.declaringClassSame = true` |
| `enum.append.*` | `redefine = accepted`、`valuesLen = 2`、`enumConstants = [RED, GREEN]`、`BLUEField = null`、`valueOfBLUE = THROWN IllegalArgumentException`、`consistent = false` |
| `vh.after.read` | `viaHandle=null viaBusiness=sentinel-55`（漂移槽位上的 `VarHandle` 读旧槽 → 陈旧） |
| `callsite.constantSetTarget` | `java.lang.UnsupportedOperationException`（`CallSite` 契约；不是 `IllegalStateException`） |
| `evolve.proxyClass` | `same (jdk.proxy1.$Proxy0)`——接口加方法后重建代理实例仍复用旧代理类 |
| `lambda.oldInstance.after` / `newInstance.after` | `v2-const` / `v2-const`；`sameHiddenClass = false`（隐藏类身份变了，但两个实例都读同一新体） |
| `classsig.memberDrift.v2` / `.v2sig` | `<none>` / `field itemsLjava/util/List; Signature ...String; -> ...Integer;` |
| `classsig.runtime.after` | `java.util.ArrayList<java.lang.Integer>`（本 JBR 上类级泛型签名读数已刷新） |

## 6. 归因（上游 / 产品缺口 / 无缺口）

**仍指向旧实现的旧调用路径（按严重度）**

1. **`VarHandle`（静默旧槽）**：槽位真漂移时（`b` 16→24）句柄仍读旧槽，读到 `null` 而不是业务值
   `sentinel-55`；不抛异常。与 `docs/offset/01` §2.2 的"受害者"判定一致——这类变更必须由漂移门在
   存在持有者时拒绝。反之，**槽位没漂移时句柄读值正确**，单看一个不漂移的字段会误判成"自愈"。
2. **枚举追加常量（静默旧集合）**：`values()`/`getEnumConstants()` 仍是 2 项、`BLUE` 字段存在但为
   `null`、`valueOf("BLUE")` 抛 `IllegalArgumentException`。与 `docs/runtime/04` 的不可行结论一致，
   也是布局门 `ENUM_CONSTANT_SET_CHANGED` 拒绝的理由。
3. **`Proxy` 类缓存（响亮但照样不能用）**：接口加抽象方法后，旧代理实例与"重建"的代理实例都抛
   `AbstractMethodError`——重建拿到的是同一个 `$Proxy0`（`Proxy` 缓存键是接口列表，接口对象没变）。
   两者都是显式错误而非静默错值。

**无缺口（redefine 后自动跟随新字节码）**：`getDeclaredFields()` 内容与偏移读数、预存 `Field` / `Method`
句柄的值与调用、`MethodHandle`（getter/setter/unreflect/findVirtual）、`CallSite` 三族、
lambda 实例（体在宿主合成方法内）、真代理实例的分派。

**产品缺口候选 D-GAP-1（不在本批次修）**：类级泛型签名变化（`extends ArrayList<String>` →
`<Integer>`）在成员级比较下报 `<none>`：`collectMemberMetadataDrift` 只比同 `name+descriptor` 的字段/方法，
`ClassNode.signature` 不在比较范围（`docs/offset/01` §5.6 自认）。本探针把"当前 = 静默"钉成断言
（`KNOWN-GAP`），灵敏度对照证明比较逻辑本身能报成员级变化。

## 7. 边界与未覆盖

- 只测 JBR **21.0.8** + C2 默认分层编译；`-Xint` / `-Xcomp`、JBR 25、JDK 11 未测（批次 F 的 #12/#13）。
- 已 JIT 编译的热读者、旧栈帧、并发窗口不在本批次（批次 E/F）；本探针各场景都是单线程、无热点预热。
- `classsig-detect` 只复刻成员级比较的 `Signature` 口径（夹具无注解，未比参数注解），也不调用产品 API
  （`core` 不在探针 classpath）；结论是"字节口径上静默"，不是"WARN 未发出"的接线证据。
- 偏移读数依赖 `jdk.internal.misc.Unsafe`（JDK 17+/JBR）；`newField.c.value = 0` 只说明 DCEVM 行为，
  初值补写（InitFix）由其它批次负责。
- 枚举追加的读数依赖 DCEVM 的 `<clinit>` 语义（不重跑）；换 JVM 需重测，不能跨格归纳。
- 崩溃会表现为 `NO-VERDICT`（`run.sh` 判 FAIL）；本机 2 核，**不要与 `:tests:test` 并发**跑本探针。

## 8. 证据

- 一次完整运行：`build/logs/all.log`（含 `OBS` 读数、`CHECK ok/FAIL` 逐条断言、`VERDICT`、`COUNTS`）。
- 逐场景日志：`build/logs/<scenario>.log`；`run.sh` 结尾汇总 stale / 旧调用路径读数与全量读数。
