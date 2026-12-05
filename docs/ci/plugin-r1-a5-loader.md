# PLUGIN-X01-R1 · A5 / A3：JBR 17/21/25 的 classes-vs-JAR 加载优先级与自定义 loader 夹具

> **文档类型**：实测记录（只登记读数与证据；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 39 / 41）
>
> 本批**只读**仓库：不改实现 / Gradle / CI / 测试，`git diff --stat` 只有 `docs/`。
> 全部实验在 `/tmp` 副本上做（夹具 `/tmp/r1a5`，未提交）。
>
> **两条线分开记账，不得互相代替**：
> - **§2～§4 = A5（真类加载器路径 = 系统类加载器）**：`-cp` 上的 classes 目录 vs 由
>   `Instrumentation.appendToSystemClassLoaderSearch` 追加的插件 JAR，**两者字节不同**，读三个独立读数；
> - **§5 = A3（自定义 loader 夹具）**：只证明"某些输入可被构造且可观测"，**不是**加载优先级结论，
>   也**不能**代替 §6 的真宿主（本机没有 Fabric/NeoForge/Sponge 宿主，见 §6）。
>
> 与 [`plugin-x01-artifact-identity.md`](plugin-x01-artifact-identity.md) §2 的区别：那份是**同一份字节**在两个位置上
> （只能证明"位置"）；本批让两个位置的**字节不同**（各有 SHA-256），因此"谁赢"必须靠**来源 + 字节 + 行为**
> 三者同时指向同一变体才算成立。

## 1. 可用的 JBR 版本清单（实测：路径 + `java -version` 原文）

本机 `jbr`/`JBR` 目录枚举命令与结果（`find / -maxdepth 5 -name "jbr*" -type d`、`find … -name release` 逐个读
`IMPLEMENTOR_VERSION`）：

| 运行时 | 路径 | `java -version` 首行（原文） | `IMPLEMENTOR_VERSION`（`release` 原文） | 用途 |
|:--|:--|:--|:--|:--|
| **JBR 21** | `/opt/idea/jbr` | `openjdk version "21.0.8" 2025-07-15` | `JBR-21.0.8+9-1163.69-jcef` | A5/A3 主 |
| JBR 21（第二构建） | `/home/ubuntu/deopt-study/jbr/ext` | `openjdk version "21.0.11" 2026-04-21` | `JBR-21.0.11+10-1163.125-nomod` | A5/A3 |
| **JBR 25** | `/home/ubuntu/deopt-study/jbr/ext25` | `openjdk version "25.0.4.1" 2026-08-18` | `JBR-25.0.4.1+1-635.79-nomod` | A5/A3 主 |
| JBR 25（JRE 子集） | `/opt/jetbrains-toolbox/bin/jre` | `openjdk version "25.0.4.1" 2026-08-18` | `JBR-25.0.4.1+1-635.79-lb` | 仅 `-cp` 顺序（见 §3.2 注） |
| **JBR 17** | **不存在** | — | — | **未验证**（§4） |

VM 行原文（同一命令的其余两行）：

- `/opt/idea/jbr`：`OpenJDK Runtime Environment JBR-21.0.8+9-1163.69-jcef (build 21.0.8+9-b1163.69)` /
  `OpenJDK 64-Bit Server VM JBR-21.0.8+9-1163.69-jcef (build 21.0.8+9-b1163.69, mixed mode, sharing)`
- `deopt-study/jbr/ext`：`JBR-21.0.11+10-1163.125-nomod`（同上格式）/ `mixed mode, sharing`
- `deopt-study/jbr/ext25`：`JBR-25.0.4.1+1-635.79-nomod` / `mixed mode, sharing`
- `jetbrains-toolbox/bin/jre`：`JBR-25.0.4.1+1-635.79-lb` / `mixed mode`（无 `sharing`）

Toolbox 那个是**运行时子集**：`release` 的 `MODULES` 不含 `java.instrument`，因此任何 `-javaagent`/`Instrumentation`
路径在该构建上**起不来**（§3.2 注有其真实报错），只能贡献"纯 classpath 顺序"读数。

## 2. 场景 D 夹具构造（两个变体，字节不同）

同一 FQCN `remold.mixin.MixinHotSwap`（生产插件里就这个类名），两处交付**不同内容**：

| 变体 | 交付形态 | 源码要点 | class 文件大小 | SHA-256 |
|:--|:--|:--|--:|:--|
| **A** | `classes/` 目录 `/tmp/r1a5/fx/a` | `source()` → `"dir"`，`marker()` → `111`（`bipush 111`） | 349 B | `2ef652b911517c62b58c1b6f3367140a4f83c641f61414ae13b9dd7a82b509fd` |
| **B** | 插件 JAR `/tmp/r1a5/fxB.jar` | `source()` → `"jar"`，`marker()` → `999`（`sipush 999`） | 350 B | `b9663cf96ad6723668392f6131fcb8ee5d038a653c1059897f066d636e818405` |

- 两个变体**不是同一份字节**：SHA 不同、大小不同、`javap -c` 立刻可见
  `ldc // String dir` + `bipush 111` 与 `ldc // String jar` + `sipush 999`（行为列因此可区分）。
- jar 侧条目 SHA（`unzip -p` 后）与 jar 文件 SHA 分别是 `b9663cf9…`、`2539feb3…`——**类条目**才是与
  "加载字节"可比的那一栏。

**探针**（`/tmp/r1a5/probe/probe/LoadSource.java`，未提交）对同名类做四件事，全部打印：

```java
Class<?> c = Class.forName("remold.mixin.MixinHotSwap", true, ClassLoader.getSystemClassLoader());
// ① 定义来源：ClassLoader 类名 + getProtectionDomain().getCodeSource().getLocation()（含 protocol）
// ② 该类自身资源：c.getResource("/remold/mixin/MixinHotSwap.class") 与 ClassLoader.getSystemResource(...)
// ③ 真读字节：c.getResourceAsStream(同上) → readAllBytes → SHA-256 + size
// ④ 行为：c.getDeclaredMethod("source").invoke(null)
// 另加 ⑤ 虚拟机自己记录的来源：启动参数 -Xlog:class+load=info 里该类的 "source: …" 行
```

⑤ 是刻意加的独立通道：①～③ 都走反射/资源 API（可能被同一条 loader 逻辑"自洽地"影响），而
`-Xlog:class+load` 是 JVM 在 **define 时**打的原生记录。

## 3. A5 读数（真系统类加载器）

### 3.1 优先级主场景 D（每个可用 JBR 一行）

启动方式（生产路径的形状）：`-javaagent:core/build/libs/remold-agent.jar -Dremold.plugin.jars=/tmp/r1a5/fxB.jar
-cp /tmp/r1a5/probe:/tmp/r1a5/fx/a probe.LoadSource`——`-cp` 上是**变体 A 的目录**，`remold.plugin.jars` 指向
**变体 B 的 JAR**（由 agent 的 `RemoldAgentBootstrap.loadConfiguredPlugins` → `appendToSystemClassLoaderSearch` 追加）。

| 运行时 | ClassLoader | CodeSource（protocol） | resource URL | 加载字节 SHA-256 | 行为 `source()` | `-Xlog:class+load` 来源 | 三者一致 |
|:--|:--|:--|:--|:--|:--|:--|:--|
| JBR 21.0.8 | `…ClassLoaders$AppClassLoader`（`app`） | `file:/tmp/r1a5/fx/a/`（`file`） | `file:/tmp/r1a5/fx/a/remold/mixin/MixinHotSwap.class` | `2ef652b91151…fd`（= **A**，349 B） | **`dir`** | `file:/tmp/r1a5/fx/a/` | 一致 → **目录 A 赢** |
| JBR 21.0.11 | 同上（`app`） | `file:/tmp/r1a5/fx/a/`（`file`） | 同上 | `2ef652b91151…fd`（= A） | **`dir`** | `file:/tmp/r1a5/fx/a/` | 一致 → **目录 A 赢** |
| JBR 25.0.4.1 | 同上（`app`） | `file:/tmp/r1a5/fx/a/`（`file`） | 同上 | `2ef652b91151…fd`（= A） | **`dir`** | `file:/tmp/r1a5/fx/a/` | 一致 → **目录 A 赢** |
| JBR 25.0.4.1（`-lb` JRE 子集） | — | — | — | — | — | — | **NOT-RUN**（无 `java.instrument`，见 §3.2 注） |

**读法**：`CodeSource` / resource URL / 加载字节 SHA / 行为 / JVM 自身 `class+load` 来源**五项全部指向变体 A**，
且 `remold.plugin.jars` 指向的变体 B 的 SHA（`b9663cf9…`）**没有出现**在任何一栏。三个可用运行时（21.0.8 /
21.0.11 / 25.0.4.1）读数**同形**，没有出现"两个版本结论相反"的情况。

### 3.2 对照组（同一台机、同一夹具，只改"谁先出现在搜索路径上"）

| 场景 | 启动形状 | 变体 A 位置 | 变体 B 位置 | 读数（CodeSource / SHA / 行为） | 该行证明了什么 |
|:--|:--|:--|:--|:--|:--|
| **D2** | `-cp probe:fx/empty` + `-Dremold.plugin.jars=fxB.jar` | 不在路径上 | 追加的 JAR | `file:/tmp/r1a5/fxB.jar` / `b9663cf9…` / `jar` | 追加**确实生效**（不是"根本没加载到"的假阴性） |
| **D3** | `-cp probe:fxB.jar` + `-Dremold.plugin.jars=fxA.jar` | 追加的 JAR | **`-cp` 上的 JAR** | `file:/tmp/r1a5/fxB.jar` / `b9663cf9…` / `jar` | 追加位置在**搜索路径末端**：`-cp` 上已有的同名 JAR 仍然赢，追加的同名 JAR 不抢 |
| **C1** | `-cp probe:fx/a:fxB.jar`（无 agent） | `-cp` 第 1 项 | `-cp` 第 2 项 | `file:/tmp/r1a5/fx/a/` / `2ef652b9…` / `dir` | 纯 `-cp` 内部**按 URL 顺序**：目录在前则目录赢 |
| **C2** | `-cp probe:fxB.jar:fx/a`（无 agent） | `-cp` 第 2 项 | `-cp` 第 1 项 | `file:/tmp/r1a5/fxB.jar` / `b9663cf9…` / `jar` | 同上反向：JAR 在前则 JAR 赢 → 赢家由**位置**决定，与"目录/归档"形态本身无关 |

- D2 + D3 合起来才排除"追加没执行"与"追加抢在 `-cp` 前面"两种误读：D2 说明追加能定义该类，D3 说明追加**排在所有
  `-cp` 条目之后**。
- C1/C2 是"换无关输入"对照：同样两种形态、只交换顺序，结论**跟着顺序翻转**，说明 §3.1 的"目录赢"是位置效应，
  不是"classes 目录天生优先"。
- `-lb` 子集构建的 C1/C2 读数与上表**完全相同**（`file:/tmp/r1a5/fx/a/` / `dir`、`file:/tmp/r1a5/fxB.jar` / `jar`），
  但 D/D2/D3/P 全部 NOT-RUN，VM 原文：
  `Error occurred during initialization of VM` / `Could not find agent library instrument on the library path, with
  error: libinstrument.so: cannot open shared object file` / `Module java.instrument may be missing from runtime image.`

### 3.3 真产物交叉核对（P：仓库里现成的 classes 目录 vs 现成的插件 JAR）

同一台机上这两个产物的该条目**本来就不是同一份字节**（不是本批改的，只是读数）：

| 产物 | mtime | 大小 | 类条目 SHA-256 |
|:--|:--|--:|:--|
| `plugin-mixin/build/classes/java/main/remold/mixin/MixinHotSwap.class` | 2026-12-05 02:12 | 33 914 B | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` |
| `remold-plugin-mixin-0.2.8.jar` 内 `remold/mixin/MixinHotSwap.class` | jar 2026-11-27 04:54 | 33 936 B | `d82803c9fd5843832401dca17814a6b878d1a5a22587d8f6c7ff4620da10872d` |

场景 P（`-cp probe:<classes 目录>` + `-Dremold.plugin.jars=<插件 JAR>`，真 agent）在 JBR 21.0.8 / 21.0.11 /
25.0.4.1 上的读数**同形**：

| 读数 | 值 |
|:--|:--|
| CodeSource | `file:/home/ubuntu/remold/plugin-mixin/build/classes/java/main/` |
| resource URL | `file:…/classes/java/main/remold/mixin/MixinHotSwap.class` |
| 加载字节 SHA-256 / 大小 | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` / 33 914 B（= **classes 目录**那份） |
| `-Xlog:class+load` 来源 | `file:…/classes/java/main/` |
| 行为列 | 不适用（真类初始化会牵入 Mixin；本场景用 `forName(..., false, …)`，只读来源与字节） |

即：**真产物**在"内容不同"的条件下复现了 §3.1 的结论（classes 目录赢，JAR 里那份 33 936 B 的字节未被使用）。
`javap -p` 的两份成员表 `diff` 为空（私有/公有成员名与描述符一致），差异在字节层面而不在成员表上，故不能用
"成员是否可解析"来区分，只能用 SHA（这也是本批坚持三读数同源的直接原因）。

### 3.4 机器校验（不是肉眼比对）

`/tmp/r1a5/check-a5.py` 对每个场景强制：`行为 → 变体`、`变体 → 参考 SHA`、`SHA == 参考 SHA`、
`CodeSource/resource/`-Xlog 来源 指向同一变体、且等于该场景的期望赢家`。实跑结果：

```
CHECK OK: 20 scenarios with agreeing readings, 4 NOT-RUN
```

20 = (D, D2, D3, C1, C2, P) × 3 个可跑 agent 的运行时 + (`-lb` 子集的 C1, C2)。4 个 NOT-RUN 全部是 `-lb` 子集上的
agent 场景，原因是 §3.2 注的模块缺失，**不是**结论分歧。

## 4. 未安装版本：**JBR 17 = 未验证**

- 全机枚举（`find / -maxdepth 5 -name "jbr*" -type d`，以及逐目录读 `release` 的 `IMPLEMENTOR_VERSION`）**没有**
  任何 `JBR-17…` 运行时；`/home/ubuntu/.jdks/temurin-17`（`Temurin-17.0.21.1+2`）是**厂商不同**的 JDK，不是 JBR。
- 本批**没有**用 JBR 21 或 JBR 25 的读数代替 JBR 17，也没有把它写成"两个来源都接受"。
- **未取得 + 缺什么**：缺一个 JBR 17 运行时（`release` 里 `IMPLEMENTOR_VERSION=JBR-17.*`）。取到后按 §3.1 的同一
  启动形状跑场景 D 即可补齐；本批不下载、不安装。

## 5. A3：自定义 loader 夹具（只证明"可构造 + 可观测"，不做判定）

夹具 `/tmp/r1a5/probe/probe/CustomLoaderCases.java`（未提交）：最小 `ClassLoader`（父加载器 = 平台加载器，
`defineClass` 由夹具直接喂字节，资源查找可另行指定），四种情况各定义一个 `remold.mixin.MixinHotSwap`。
JBR 21.0.8 与 25.0.4.1 的读数**逐行相同**（`diff` 为空），下表取 21.0.8：

| # | 构造方式 | `CodeSource` | protocol | 类自身 resource URL | 读出字节 SHA-256 | 行为 `source()` |
|:--|:--|:--|:--|:--|:--|:--|
| ① | `defineClass(name,b,0,len)`（不传 `ProtectionDomain`） | **`null`** | `null` | `jar:file:/tmp/r1a5/fxB.jar!/remold/mixin/MixinHotSwap.class` | `b9663cf9…`（**B**） | `dir`（**A** 的字节） |
| ② | `new CodeSource(new URL("jar:file:…fxB.jar!/"), (Certificate[])null)` + `defineClass(…, pd)` | `jar:file:/tmp/r1a5/fxB.jar!/` | `jar` | 同上 | `b9663cf9…`（B） | `jar` |
| ③ | 定义 **B** 的字节，但 `CodeSource` 指向**目录 A**；`getResource` 仍解析到 **jar B** | `file:/tmp/r1a5/fx/a/` | `file` | `jar:file:/tmp/r1a5/fxB.jar!/…` | `b9663cf9…`（B） | `jar` |
| ④ | `new CodeSource(new URL(null,"mem:/r1a5/plugin-copy",handler), …)`，resource 指向目录 A | `mem:/r1a5/plugin-copy` | **`mem`** | `file:/tmp/r1a5/fx/a/remold/mixin/MixinHotSwap.class` | `2ef652b9…`（**A**） | `dir` |

- 四种情况的 `getProtectionDomain()` 都**非 null**（①的 `CodeSource` 为 `null`，`ProtectionDomain` 仍存在）。
- **①本身就是一个冲突实例**：定义的是 A 的字节（行为 `dir`），但通过资源读回来的是 B 的字节（`b9663cf9…`）——
  说明"CodeSource 为 null"并不意味着"来源不可读"，两者是**不同**的观测面。
- **④的可构造性有前提**：`new URL("mem:/…")` 单独调用**抛异常**——
  `RESULT new URL(mem:) = THROWN java.net.MalformedURLException: unknown protocol: mem`；必须自带
  `URLStreamHandler` 才能构造（`RESULT new URL(mem:,handler) = constructed protocol=mem`）。所以"未知协议 "
  CodeSource 在真实框架里只可能出现在自带 handler 的场景（或直接反射塞入）。
- **不做判定**：本表不写"哪种情况应判 INCONCLUSIVE"，也不实现判定器（属实施批）。本表的交付只是
  "这四种输入都能被构造出来，且上面五栏都可观测"。

## 6. 真宿主：**未验证**

本机**没有** Fabric / NeoForge / Sponge 宿主运行时（无 `fabric-loader`、无 `neoforge`/`forge` 安装、
`.sources/` 只有源码镜像、没有可启动的宿主实例）。因此"插件在真实模组宿主里从哪加载"在本批**未验证**。

要验证缺这些成分（按缺一不可列）：

1. **宿主版本与启动方式**：具体 `fabric-loader` + `minecraft` 版本组合，或 `neoforge` 版本 + 对应 `runServer`
   任务；宿主自身的 `-cp`/模块参数（宿主 classpath 里通常还有 remapped 产物与 `-Dfabric.*` 参数）。
2. **`-Dremold.plugin.jars` 的传法**：现有生产代码只读系统属性（`RemoldAgentBootstrap.loadConfiguredPlugins`，
   `core/src/remold/RemoldAgentBootstrap.java:522` 起），宿主启动脚本/launcher 是否愿意原样透传该属性未验证；
   宿主是否自带 `-javaagent` 槽位（Fabric 走 `-javaagent:fabric-loader`，与 Remold agent 的共存顺序未验证）。
3. **`DefaultInjector` / `appendToSystemClassLoaderSearch` 的调用位置**：宿主是否把插件 JAR 追加到
   **系统**类加载器（`ClassLoader.getSystemClassLoader()`）而不是自己的 `KnotClassLoader` / `LaunchClassLoader`；
   若宿主用的是独立 loader，则 §3 的"系统加载器位置顺序"结论**不能直接搬过去**（这正是 A3 只算"能力上限"的原因）。
4. **Mixin 服务是否可用**：`.sources/` 与真宿主里的 `org.spongepowered.asm` 服务发现差异（X1 探针在无宿主时
   出现 `No mixin host service is available` / `LaunchClassLoader` 缺失告警）——宿主内是否仍出现同类告警未验证。

## 7. 结论分级

**已证实（真系统类加载器，读数三/四通道同源）**

1. `-cp` 上的 classes 目录与 `remold.plugin.jars` 追加的插件 JAR **字节不同**时，**`-cp` 那一份被定义**：
   JBR 21.0.8 / 21.0.11 / 25.0.4.1 三处读数一致（§3.1），且真产物（§3.3）在同样"内容不同"的条件下复现。
2. `appendToSystemClassLoaderSearch` 追加的 JAR 排在**所有 `-cp` 条目之后**：D2（追加能生效）与 D3（`-cp` 上
   已有同名 JAR 时追加的那份不抢）合起来定位到位置，而不只是"目录赢"。
3. 纯 `-cp` 内的赢家由 **URL 顺序**决定（C1/C2 交换即翻转），因此第 1 条是位置效应，不是形态偏好。
4. **不是"两个来源都接受"**：每种场景下只有**一个**来源被定义，另一个来源的字节 SHA 在全部通道里都不出现。

**未验证**

5. **JBR 17**：本机无该运行时（§4），未测，不以任何其它版本读数代替。
6. **真宿主**（Fabric / NeoForge / Sponge）：无宿主实例，未测；缺 §6 列的四类成分。
7. **`-lb` JRE 子集的 agent 路径**：该构建缺 `java.instrument`，`-javaagent` 场景 NOT-RUN（§3.2 注）；
   其"纯 `-cp` 顺序"读数与其它构建一致，但**不能**据此推断其 agent 路径行为。
8. **A3 的自定义 loader 结果不构成优先级结论**：§5 只是"输入可构造 + 可观测"，与 §3 的真系统加载器结论
   **分开记账**；真实框架若用独立 loader（§6 第 3 条），其优先级仍需在宿主内实测。

## 8. 复现材料（`/tmp`，未提交）

| 文件 | 作用 |
|:--|:--|
| `/tmp/r1a5/srcA`、`/tmp/r1a5/srcB` | 变体 A/B 源码（`javac --release 17`，Temurin 17 编译 + `jar cf`） |
| `/tmp/r1a5/fx/a`、`/tmp/r1a5/fxB.jar`、`/tmp/r1a5/fxA.jar`、`/tmp/r1a5/fx/empty` | 交付形态（目录 / 两个 JAR / 空目录对照） |
| `/tmp/r1a5/probe/probe/LoadSource.java` | A5 探针（§2 的 ①～④） |
| `/tmp/r1a5/probe/probe/LoadSourceNoInit.java` | 真产物交叉核对（`forName(..., false, …)`） |
| `/tmp/r1a5/probe/probe/CustomLoaderCases.java`、`MemUrlCtor.java` | A3 四情况 + `mem:` URL 可构造性 |
| `/tmp/r1a5/run-a5.sh` | 逐场景独立 JVM 的驱动（每次运行落 `out/<tag>.log`，不套管道，保留真实退出码） |
| `/tmp/r1a5/check-a5.py` | 三读数一致性机器校验（§3.4） |
| `/tmp/r1a5/out/*.log` | 每次运行的完整 stdout/stderr（含 `-Xlog:class+load` 原文） |

复跑顺序：`bash /tmp/r1a5/run-a5.sh` → `python3 /tmp/r1a5/check-a5.py`（末行为 `CHECK OK: …`）。
