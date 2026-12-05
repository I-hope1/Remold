# RISK-41 第一批：合成内部类的 `live` 调用链、平台归属与最小真实环境选型

> **文档类型**：设计规格（本批只读 + 结论与 R41B 验收口径；实现与实测读数见 [`docs/status.md`](../status.md) 风险 41）
>
> 本批**不改产品代码、不改构建、不建载体**：写域只有本文件。文中每条平台断言都标了取证来源
> （仓库源码行号 / `mixin-0.8.5.jar` 字节码 / `launchwrapper-1.12.jar` 字节码 / 实测 `ls`·HTTP 码），
> 没有"凭经验"的句子；取不到的写「未取到」。

## 0. 结论摘要（给 R41B 的三句话）

1. **`live` = JVM 里那个类对象本身**，生产代码用 `Instrumentation.getAllLoadedClasses()` + 按点分名挑选
   （`ClassCopySelector.pickNamed`）拿到它——**不是** `Class.forName`，**不是** Mixin 的注册表。
   `live == null` 的唯一现实成因是：**该类在 JVM 里根本还没被定义**。
2. **合成内部类的字节由 Mixin 产生，类由平台加载器定义**：Mixin 0.8.5 的核心包里**没有** `defineClass`
   （全 jar 只有 `org.spongepowered.tools.agent.MixinAgent*` 有），`IMixinService` 也没有定义类的方法；
   定义发生在 `LaunchClassLoader` / `KnotClassLoader` / ModLauncher 的 `TransformingClassLoader` 里。
3. **因此「真实平台」= 一个真实的平台加载器 + 一个真实的解析触发点**；仓库现有的 `mixin-at` /
   `mixin-capture` 的 `TestMixinService` shim 只补「字节读取 / 类查找 / transformer 注册」，**不提供定义**
   ⇒ 它可以让 Mixin 跑起来并**产生**合成类字节，但**不会**让 `live != null`（详见 §4 候选 A）。

## 1. 调用链（源码行号，`plugin-mixin/src/remold/mixin/`）

```
热更触发
  └─ MixinHotSwap.reportInnerClassHotUpdate(:512-518)          // 只在 reload 报告出内部类名时进入
       └─ MixinInnerClassHotSwap.apply(transformer, mixinDotName, innerNames)   (:194)
            ├─ 循环：conformedDotted = Mixin 侧改写后的点分名
            ├─ :247  Class<?> live = findLoadedClass(inst, conformedDotted)
            ├─ :248  if (live == null) { result.notLoaded.add(...); continue; }   // ← 裸 JVM 的出口
            ├─ :259  MixinSyntheticSchema.loadedFields(live)                      // 反射读 live 字段表
            ├─ :265  isUnchanged(live.getClassLoader(), conformedDotted, bytes)   // 基线比对
            ├─ :269  describeSchemaChange(live, fresh)
            └─ :287  redefineSyntheticSafely(inst, live, conformedDotted, bytes, hostDotNameOf(...))
                        ├─ :564  if (inst == null || live == null || bytes == null) return false;
                        ├─ :592  闸 0：宿主已 BLOCKED 且同签名 → 拒绝（不重复计数）
                        ├─ :580-606  闸 1：成员 schema 变化（fieldTableChanged）→ 记 FIELD_CHANGED/GATE_REJECTED
                        ├─ :627-630  闸 2：已加载 `<init>` 必须是新字节的子集
                        ├─ :636-638  闸 3：字段表不得缩容
                        ├─ :643-646  闸 4：基线字节必须存在（premain 录口 / 已生效字节）
                        ├─ :652  inst.redefineClasses(new ClassDefinition(live, bytes))
                        └─ :661  recordLoaded(live, name, bytes)                     // 写入基线台账

另一条入口（目标类 redefine 之前先关窗口）
  └─ :480-523  live = findLoadedClass(...)（同函数）
       └─ :755 redefineSyntheticBeforeTarget(...) → 同一个唯一出口 :562
```

- `BLOCKED` 定义在 `:83`，唯一写入 `blockHost(:739)`，写入者只有 `redefineSyntheticSafely` 内的六处拒绝分支
  `:592 / :606 / :630 / :638 / :646 / :655`（我按 `grep -n "blockHost("` 核过行号）。
- 分母计数：`EXECUTED / FIELD_CHANGED / GATE_REJECTED`（`:88-90`），汇总在 `metricsSummary()`。
- **`live == null` 时闸门根本不执行**：`:248` 先把它塞进 `result.notLoaded` 并 `continue`，`:564` 的空判只是
  兜底。这正是 `docs/adversarial/28-mxin3-r2-baseline.md` 里 M2/M5/M6/M7 与 C2/C3/C8 在裸 JVM 全是
  `NOT_CONSTRUCTED` / `INCONCLUSIVE` 的**唯一**成因。

## 2. `live` 的来源与查找机制

### 2.1 三层来源必须分开（本批要求，逐层取证）

| 层次 | 谁负责 | 本批证据 |
|:--|:--|:--|
| **编造方**（谁写的字节） | Mixin 自己的生成器：`InnerClassGenerator.generate(...)` / `InnerClassInfo.accept(ClassVisitor)`（`mixin-0.8.5.jar`） | `javap`：`Implements IClassGenerator`；`MixinTransformer.generateClass(env,name)`、`transformClassBytes(...)` 是产出字节的公开面 |
| **定义方**（谁 `defineClass`） | **平台加载器**，不是 Mixin 核心、不是 `IMixinService` | `grep -rl defineClass` 在整个 jar 只命中 `org/spongepowered/tools/agent/MixinAgent{,$Transformer,ClassLoader}.class`；`javap org.spongepowered.asm.service.IMixinService` 的方法表**没有任何**定义类的入口 |
| **加载方**（谁触发解析） | 目标代码自己（`new Target$1()` / 引用匿名类类型）→ 该名字在该 loader 上第一次解析 | 见 §3 的 ModLauncher `generatesClass/generateClass` 协议与 `LaunchClassLoader.findClass` 字节码 |

### 2.2 生产代码用什么手段找它（关键）

```java
// MixinInnerClassHotSwap.java:875-878
private static Class<?> findLoadedClass(Instrumentation inst, String dotClassName) {
    // 同名多副本时选宿主加载器权威副本，拒绝 AppClassLoader 裸副本（见 ClassCopySelector）
    return remold.ClassCopySelector.pickNamed(inst.getAllLoadedClasses(), dotClassName);
}
```

- 手段 = **`Instrumentation.getAllLoadedClasses()` 全量枚举 + 按 `Class.getName()` 点分名过滤 + 权威副本挑选**。
  不是 `Class.forName`，不是按 loader 递归查找，不是 Mixin 的 `ISyntheticClassRegistry`。
- 挑选规则（`core/src/remold/ClassCopySelector.java`）：`pickNamed(:87-95)` 遍历同名候选 → `prefer(:49)` →
  `isBetter(:61-74)`：
  1. `LayoutPredictor.isEphemeralLoader(loader)`（`core/src/remold/offset/LayoutPredictor.java:376`）为真的候选
     **一律不选**（预测副本）；
  2. `loaderRank(:37-42)`：`null`(bootstrap)=0、系统类加载器/Agent 自带=1、**其它=2**；rank 大者优先；
  3. 同 rank 时 `MountManager.isChildClassLoader(candidate, existing)`（子加载器优先）。
- **对 R41B 的直接含义**：平台加载器（Knot/Launch/Transforming）落在 rank 2，AppClassLoader 副本 rank 1，
  ⇒ 只要平台上真的定义了该类，`pickNamed` 就会选中平台副本；反之若只有 AppClassLoader 裸副本，
  选中它等于 redefine 一个死副本（注释里点名的形态）。

### 2.3 `live == null` 与 `live != null` 两条分支各做什么

| | `live == null`（`:248`） | `live != null`（继续往下） |
|:--|:--|:--|
| 记录 | `result.notLoaded.add(conformedDotted)`，DEBUG 下打一行"inner class(es) not loaded yet, new bytes apply on first load" | 反射读 live 的字段表/构造器/`getName()` |
| 语义 | "下次首次加载会用新模板字节生成，无需热更" | "JVM 里已有一份旧形态，需要就地重定义" |
| 闸门 | **不执行**：不计数、不 BLOCKED、不 redefine | 四道闸顺序执行；任一处拒绝 → `blockHost(:739)` 把**宿主目标类**按入 `BLOCKED` 并 warn |
| 读数 | 只有 `notLoaded` 列表 | `syntheticLive(live)` → `live{raw=N}` 行（`:601` 或 `:617`）、`fieldTableChanged`、`loaded=/fresh=` |

`syntheticLive(live)`（`:123-128`）的计数含义：`live == null → -1`（不可用）；否则
`INSTANCE_PROBE.instancesOf(live)`（`:131-141`）= `remold.util.LibTool.getInstances` 的 **JVMTI 堆遍历**，
口径**含不可达但尚未被 GC 物理回收的对象**；探针抛错返回 `-1` 且 fail-closed。该计数**纯诊断、不参与判决**
（真机已裁定 `raw=0` 时仍出现 `newlyNull=230`）。

## 3. 平台侧：谁创建 / 谁定义 / 何时算已加载 / 谁注册

### 3.1 取证边界（先说清楚，防止"凭经验"）

- **`.sources/` 未覆盖**：本工作树与主仓库 `/home/ubuntu/remold/.sources` 均**不存在**（实测 `ls` 无此目录）。
  因此本批**没有** Mixin/Fabric 源码可引；平台断言一律来自 **jar 字节码（`javap` / 常量池）** 与 **仓库源码**，
  并在下文逐条点名 class 与方法。
- 被检查的 jar：`~/.gradle/caches/modules-2/files-2.1/org.spongepowered/mixin/0.8.5/9d1c0c3a…/mixin-0.8.5.jar`
  （仓库 `plugin-mixin/build.gradle:49` `compileOnly 'org.spongepowered:mixin:0.8.5'`）。

### 3.2 Mixin 0.8.5 里的事实（逐条可复核）

| 事实 | 证据 |
|:--|:--|
| 合成内部类由 `InnerClassGenerator` 生成，且**注册进平台注册表** | `DefaultExtensions.create(env, extensions, registry, nestHost)`：`new DefaultExtensions$1(registry)` → 其 `accept` 调 `SyntheticClassRegistry.registerSyntheticClass`；随后 `new InnerClassGenerator(that consumer, nestHost)` |
| 平台可按名查回 | `SyntheticClassRegistry implements ISyntheticClassRegistry`：`findSyntheticClass(String)`；`Extensions.getSyntheticClassRegistry()` 公开 |
| Mixin 的"已加载"**不等于** JVM 已定义 | `InnerClassGenerator$InnerClassInfo.isLoaded()` = `loadCounter > 0`；`loadCounter` 在 `accept(ClassVisitor)` 末尾自增 |
| 字节的公开产出面 | `IMixinTransformer.generateClass(MixinEnvironment,String,ClassNode)`、`generateClass(MixinEnvironment,String)`、`transformClassBytes(String,String,byte[])` |
| ModLauncher 侧协议（平台问、Mixin 填） | `service/modlauncher/MixinTransformationHandler`：`generatesClass(Type)` → `ISyntheticClassRegistry.findSyntheticClass(name)`；`generateClass(Type,ClassNode)` → `IMixinTransformer.generateClass(...)`；定义由 ModLauncher 的 `TransformingClassLoader` 完成 |
| LaunchWrapper 侧定义点 | `net.minecraft.launchwrapper.LaunchClassLoader.findClass(String)` 字节码：`getClassBytes` → `runTransformers(name,transformedName,bytes)`（offset 557/560）→ `defineClass(name,bytes,0,len,codeSource)`（offset 613） |
| Mixin 自己的 agent 工具**确实**会 `defineClass`，但只服务热更再应用 | `org.spongepowered.tools.agent.MixinAgent`（`implements IHotSwap`）+ `MixinAgent$Transformer`（`ClassFileTransformer`）+ `MixinAgentClassLoader`（`extends ClassLoader`，持有 fake mixin / 原目标字节） |

### 3.3 判据：由 service 的 `defineClass` 还是宿主 loader 正常加载？

**是后者。** 平台 service（`IMixinService`）在 0.8.5 里的职责是：字节读取（`IClassBytecodeProvider`）、
类查找（`IClassProvider`）、transformer 注册（`ITransformerProvider`）、类追踪（`IClassTracker`）、容器/日志——
**没有**定义类的入口。合成内部类的字节由 Mixin 生成，随后交给**平台的类加载器**去定义：

```
Mixin 生成字节  →  平台 transformer 协议（LaunchWrapper: IClassTransformer / ModLauncher: ILaunchPluginService / Fabric: KnotClassDelegate）
              →  平台 loader 的 defineClass  →  JVM 里出现该 Class  →  getAllLoadedClasses 可见
```

### 3.4 平台"视为已加载"的四个不同口径（必须分开，否则会互相冒充）

| 口径 | 时刻 | 谁能看到 | 对生产的意义 |
|:--|:--|:--|:--|
| Mixin 注册表登记 | 生成时（`registerSyntheticClass`） | `findSyntheticClass(name)` | 只说明"Mixin 打算生成它"，**不说明 JVM 有它** |
| Mixin `isLoaded()` | `accept()` 自增后（`loadCounter>0`） | `ISyntheticClassInfo.isLoaded()` | 仍是"已交出字节"，**不是**已定义 |
| JVM 定义完成 | `defineClass` 返回后 | `getAllLoadedClasses()`、`Class.forName(...,loader)` | **生产要的就是这个口径** |
| 生产可见 | 同上（下一次 `apply` 时枚举） | `findLoadedClass` → `live != null` | `live` 非空 = 这一层已满足 |

## 4. 候选环境评估（三件套逐项打勾）

三件套（缺任何一件，"最小环境"跑起来都会退化成 INCONCLUSIVE）：
**① 能 `defineClass` 的平台 loader；② 能让 `live` 生效的触发点；③ 能在运行中观察 `live` 的通道。**

| 候选 | ① 平台 loader 定义 | ② 触发点 | ③ 观察通道 | 编造方 | 定义方 | 平台按名查回 | 联网/成本 | 判定 |
|:--|:--|:--|:--|:--|:--|:--|:--|:--|
| **A** 现有 `mixin-at`/`mixin-capture` 的 `TestMixinService` shim（`MixinServiceAbstract` 子类 + 真实 `MixinBootstrap.init()` + `MixinEnvironment.setActiveTransformer(real IMixinTransformer)`） | **✗** shim 的 `IClassProvider.findClass` 只做 `Class.forName`（`tests/adversarial/mixin-at/src/mxat/TestMixinService.java:158-164`），**没有**定义合成类的路径 | **✗** 没有东西去解析合成类名字 ⇒ 合成类永不定义 | ✓ registry + 反射 + `getAllLoadedClasses` | Mixin（真实） | **无人定义** | ✓ registry 有名字但 `isLoaded` 仅 `loadCounter` | 离线（依赖全在 Gradle 缓存） | **只能当"通道"候选，不能当"编造/定义"证据** |
| **A'** shim + 自建 loader 里 `defineClass` | △ 能定义，但定义方是**测试侧** | ✓ 自己 `Class.forName(name, selfLoader)` | ✓ | Mixin | **测试侧** | ✓ | 离线 | **违反硬性判据**（"不得用测试侧 defineClass 充当平台验证"）⇒ 否决 |
| **B** 真实 LaunchWrapper 最小引导：`launchwrapper-1.12.jar` 的 `LaunchClassLoader` + Mixin 自带 `org.spongepowered.asm.service.mojang.MixinServiceLaunchWrapper` + `MixinTweaker` | ✓ `LaunchClassLoader.findClass` 内 `runTransformers` → `defineClass`（字节码 offset 557/560/613） | ✓ 一枚"业务类"在方法里 `new Target$1()`，首次解析即触发 | ✓ `getAllLoadedClasses` + `MixinTransformer.getExtensions().getSyntheticClassRegistry().findSyntheticClass` | Mixin | **LaunchClassLoader（真实平台组件）** | ✓ | 需联网一次：`https://libraries.minecraft.net/.../launchwrapper-1.12.jar` → 实测 **HTTP 200**，33 KB（sha256 `57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f`）；mixin/asm/guava/log4j/gson 已在 Gradle 缓存 | **满足三件套，成本最低** |
| **C** 真实 Fabric：仓库现成 `tests/fabric-mixin-probe/anon/`（Loom 1.17.21 / MC 1.21.1 / loader 0.16.9，`KnotServer`，9 个阶段，S1/S2/S4/S6 就是匿名类夹具） | ✓ `KnotClassLoader` 定义 | ✓ 真实业务类 `new AnonTarget()` + handler 内匿名类实例化 | ✓ 同上 + `[ANON]` 业务读数 | Mixin（Fabric 的 `sponge-mixin` 0.8.7） | **KnotClassLoader（真实平台）** | ✓ | 需联网做**首次 Loom 准备**（本机实测**无** `~/.gradle/caches/fabric-loom`、无 `fabric-loader-*.jar`、无 `minecraft-1.21*.jar`；`maven.fabricmc.net` 与 `libraries.minecraft.net` 实测 **200**）；驱动默认 Windows/Git-Bash 路径（`pwd -W`、`C:/Users/ASUS/.jdks/...`），需小改 | **最真实，成本最高**（但夹具已现成） |
| **D** 真实 NeoForge 21.1.x `runServer`（仓库 `tests/neoforge-mixin-probe/`） | ✓ | ✓ | ✓ | Mixin | ModLauncher `TransformingClassLoader` | ✓ | 需 ModDevGradle MDK（`NP_OFFLINE=0` 首次下载）+ 驱动面向 Windows | 真实但比 C 更重，**本批不推荐** |

**关于"真实性"的硬性口径（写进 R41B 验收）**：合成类字节必须由 **平台的 transformer** 产生，且由
**平台的 service/loader** 定义，并可由平台自己按名查回。证明"平台自己查得回"的那一条读数我选：
`MixinTransformer.getExtensions().getSyntheticClassRegistry().findSyntheticClass(<点分名>)` 返回非 null
**且** `ISyntheticClassInfo.isLoaded()` 为 true，**同时**该名字在 `Instrumentation.getAllLoadedClasses()` 里
存在且 `getClassLoader()` 与 registry 所属平台 loader **同一实例**（三者互证，见 §6）。

## 5. 推荐方案

**推荐：以 B（LaunchWrapper 最小真实平台）作为 R41B 的主目标；以 C（现有 Fabric anon 夹具）作为最终确认。**

理由：

1. **B 是唯一"三件套齐全 + 成本可忽略 + 不依赖 Minecraft"的组合**：定义方是真实的
   `LaunchClassLoader`（字节码里 `defineClass` 可点名），服务方是 Mixin 自带的真实
   `MixinServiceLaunchWrapper`（不是我们写的 shim），生成方是真实 `IMixinTransformer`。一次 33 KB 下载即可，
   其余依赖本机 Gradle 缓存已有。
2. **B 跑的是同一段生产代码**（`findLoadedClass` → `ClassCopySelector` → `redefineSyntheticSafely`）：
   `live != null` 这条分支在 B 上被走通，就足以判定"闸门在真实定义环境下可用"，而这正是风险 41 的
   事实核心（`BLOCKED` 面只有在 `live != null` 时才存在）。
3. **C 补的是"平台年代"这层外推风险**：B 的 LaunchWrapper 是 MC ≤1.12 时代的平台，而 `plugin-mixin`
   现役目标包含 Fabric（`sponge-mixin` 0.8.7）。C 的夹具已经在仓库里且阶段编号就对应匿名类，
   一旦 Loom 缓存/网络与 Linux 路径适配完成，它是"零新夹具"的确认路径。
4. **不推荐 D**：与 C 同源（ModLauncher），但准备更重；C 已现成。

代价与风险（如实）：

- B 需要**一次联网**（launchwrapper jar）。若 R41B 所在环境完全无外网，B 退化为"不可准备"，则应改为
  **先做 C 的离线准备**（Loom 缓存需另行注入）或把该情形写进 INCONCLUSIVE。
- B 的 `LaunchClassLoader` 与 Fabric 的 `KnotClassLoader` 不是同一实现 ⇒ **B 的读数不能直接外推到 Fabric**
  （§6 的读数与 §7 的风险都按此写）。
- 两个候选都**不能**用裸 JVM、Fake transformer、测试侧 `defineClass`、最小 `Instrumentation` 桩替代。

## 6. R41B 读数清单与判定（含三个反例）

每个读数都要给"Oracle（独立可复核的事实）"，不得用"判定器返回 X"当证据。

| # | 读数 | 采集方式 | Oracle / 判据 |
|:--|:--|:--|:--|
| R1 | 目标合成类的**真实 `Class<?>` 对象** | 平台侧按名取一次，业务侧从 handler/实例取一次 | 三样同时成立：`a == b`（`==` identity）；`a.getClassLoader()` 与 `b.getClassLoader()` **同一实例**（`==` + `System.identityHashCode` 相等）；`a.getProtectionDomain().getCodeSource().getLocation()` 相同字符串 |
| R2 | **定义它的 ClassLoader** | 反射 `clazz.getClassLoader()` | 打印 `getName()` + `identityHashCode` + `getURLs()`（若 `URLClassLoader`）；并给出它与 agent/plugin 加载器的关系：`ClassCopySelector.loaderRank(clazz)` == 2 且 `LayoutPredictor.isEphemeralLoader(clazz.getClassLoader())` == false |
| R3 | **实际加载来源** | `CodeSource.getLocation()` + 容器条目 sha256 | 来源是平台加载器的 URL/目录；该容器里 `remold/…/Target$1.class` 的 sha256 == `MixinClassBaseline` 录口字节的 sha256（录口只录 `$` 名字的类，键 = (loader 身份, 类名)） |
| R4 | **平台创建/注册证据** | `registry.findSyntheticClass("<点分名>")` | 非 null，`getMixin()` 指向该 mixin，`isLoaded()` true；**另加** Mixin 侧日志行（`mixin` 的 debug 输出）作为第三方 |
| R5 | **生产 `MixinInnerClassHotSwap` 的查找结果** | 生产路径的 `Result` | `result.notLoaded` **不**包含该名；该名出现在 `result.redefined` 或 `result.unchanged` 中（`Result` 字段来自 `apply`） |
| R6 | **`live != null` 分支确实执行** | 生产日志行 | 出现 `[Mixin] synthetic inner class <name> live{raw=<数字或 unavailable>} fieldTableChanged=<true/false>`（`MixinInnerClassHotSwap:601` 或 `:617`）——该行只在 `live != null` 之后打印；同时 `metricsSummary()` 的 `gateRejected/executed` 有对应增量 |
| R7 | 业务终局 | 被 mixin 织入的方法返回值 | 与夹具期望字符串一致（不是"redefine 成功"这类代理信号） |
| R8 | 分母可点名 | `metricsSummary()` + `notLoaded/unchanged/redefined` 列表 | 每轮都要有名字，不能只有一个数字 |

**三个反例对照（缺一不可，R41B 必须都跑）**

| 反例 | 构造 | 期望读数 | 它排除了什么 |
|:--|:--|:--|:--|
| **a 同名不同 loader 的副本** | 另外造一份 AppClassLoader（或抛式 loader）里的同名类 | `getAllLoadedClasses` 里**两个**同名 `Class`；`pickNamed` 选中平台副本（R2 的 identityHashCode 与 rank 判定）；生产对平台那份操作；副本的 `identityHashCode` 不出现在任何接受 `ClassDefinition` 的路径上 | 排除"按名字认类"（同名不同 loader 是常规情形） |
| **b 类未加载** | 生产 `apply` 在平台尚未解析该类时运行 | `result.notLoaded` 含该名；**没有** `live{…}` 行；`registry.findSyntheticClass` 可能非 null 但 `getAllLoadedClasses` 无此名 | 排除"注册表有名字就叫已加载" |
| **c 平台已创建/注册但 JVM 未定义** | 只调用 `IMixinTransformer.generateClass(...)` 拿字节但不定义 | `findSyntheticClass` 非 null、`isLoaded()` 视口径可能 true；`getAllLoadedClasses` 无此名；生产 `live == null` | 排除"用 Mixin 的 `isLoaded` 冒充 JVM 已加载"；也证明 A/A' 那类 shim 环境必然落到本反例 |

## 7. 已知风险与做不到的部分

1. **`.sources/` 未覆盖**：本批平台断言全部来自 `mixin-0.8.5.jar` 字节码（javap / 常量池）与仓库源码；
   没有上游 Mixin/Fabric 源码行号可引。字节码结论与 0.8.5 这一版本绑定，换版本需重核。
2. **本批不执行任何平台载体**（只读）：§6 的 R1～R8 只是**设计**，没有任何一条已被采集。R41B 才会产生读数。
3. **B 与 C 不同平台**：`MixinServiceLaunchWrapper`（LaunchWrapper）与 Fabric 的 `MixinService` 是不同实现，
   B 的读数**不得**外推为 Fabric 结论；反之亦然。两平台共用的是 `IMixinTransformer` 生成面与生产代码路径。
4. **LaunchWrapper 是 MC ≤1.12 时代平台**：它能满足"字节 Mixin 产生 / 定义由平台 loader / 平台按名查回"，
   但"年代"风险要在 R41B 的结论文本里写明，不得用"真实平台"掩盖。
5. **`live{raw=N}` 不是"有实例"的判据**：`LibTool.getInstances` 是堆遍历，含不可达未回收对象，探针失败为 `-1`；
   生产已裁定它不参与判决。R41B 只能用它做**存在性/可读性**读数，不能据此改判。
6. **`MixinClassBaseline` 只录名字带 `$` 的类**：非 `$` 形态的合成类不会被录口，闸 4 会因"无基线"拒绝
   （`blockHost` 要求重启）。R41B 的夹具应保持 `Target$1` 形态；若将来出现非 `$` 合成类，是另一条面。
7. **本机无 JBR 17**（与本批无关但影响跨版本复跑）：若 R41B 想在 17 上复跑，需先解决运行时获取，
   否则同样只能记 INCONCLUSIVE；不得用 21/25 顶替（判据与 K1 批次一致）。
8. **§4 候选 D 未评估到底**：NeoForge 的 MDK 首次准备、Windows 路径适配都未在本机验证，
   因此"不推荐 D"是**基于成本与 C 已现成**的判断，不是"已证伪"。

## 8. 复现本批的只读取证命令

```bash
# 平台 jar 的位置与内容（只读）
MIXIN=$(find ~/.gradle/caches -name 'mixin-0.8.5.jar' | grep -v sources | head -1)
cd /tmp && mkdir -p m && cd m && unzip -oq "$MIXIN"
javap -p -cp . org.spongepowered.asm.service.IMixinService            # 服务面（无 defineClass）
grep -rl defineClass --include=*.class .                              # 仅 MixinAgent*
javap -p -cp . org.spongepowered.asm.mixin.transformer.SyntheticClassRegistry
javap -c -p -cp . org.spongepowered.asm.mixin.transformer.DefaultExtensions   # 注册表接线

# LaunchWrapper 的定义点（本批已下载到 /tmp/r41a，未提交）
curl -sI https://libraries.minecraft.net/net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar
javap -c -p -cp launchwrapper-1.12.jar net.minecraft.launchwrapper.LaunchClassLoader | grep -n defineClass

# 仓库侧事实
grep -n "getAllLoadedClasses\|pickNamed" core/src/remold/ClassCopySelector.java plugin-mixin/src/remold/mixin/MixinInnerClassHotSwap.java
ls /home/ubuntu/remold/.sources 2>/dev/null || echo "no .sources mirror on this machine"
```
