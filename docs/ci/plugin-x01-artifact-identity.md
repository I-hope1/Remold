# PLUGIN-X01：`plugin-mixin` 产物身份调研（运行时到底从哪加载 `MixinHotSwap`）

> **文档类型**：实测记录（只登记读数与证据；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 39 / 41）
>
> 本批**只读**：不改实现 / Gradle / workflow / 测试，`git diff --stat` 只有 `docs/`。临时探针在 `/tmp/x1probe`
> 且未提交。
>
> **本报告分两栏，不许合并成一句结论**：
> - **§1 构建与打包路径 = 推断**（依据 build script + zip 条目内容，能证明"包里有什么"，不能证明"JVM 加载了哪份"）；
> - **§2 运行时加载来源 = 实测**（`CodeSource` / resource URL / 从该来源真读字节算 SHA-256）。
>
> 与 AF-X01 同一个起点：relocation 之后，磁盘上那份与运行中那份**本来就不是同一份字节**，所以打包声明不能代替加载来源。

## 1. 构建与打包路径（推断；证据 = build script 行号 + 产物内 zip 条目）

| 项 | 读数 | 证据 |
|:--|:--|:--|
| 源码模块 | `plugin-mixin/`（`settings.gradle:59` `include ':plugin-mixin'`） | 源码树 |
| 模块类型 | `java-library` + `maven-publish`，**独立 JAR** | `plugin-mixin/build.gradle` 顶部 |
| 与 core 的关系 | `compileOnly project(':core')` / `compileOnly project(':api')`（**单向依赖：插件的编译期依赖，core 不依赖插件**） | `plugin-mixin/build.gradle` `dependencies{}` |
| 是否进 `agent.jar` | **否**。打包只由 `core` 的 `shadowJar` 决定，而 `core` 不依赖 `plugin-mixin`；实测 `unzip -l core/build/libs/remold-agent.jar \| grep 'remold/mixin/'` → **0 条**（`remold/reflect/mixin/*` 属 core，不计） | `core/build.gradle:196 shadowJar{}` |
| relocation | `core/build.gradle:219 relocate 'org.objectweb.asm', 'remold.internal.asm'`——**只针对 core 自己 shade 进来的 ASM**，插件不在该归档内，故插件字节**未被重写**（§2 的三个 SHA-256 相同即反证） | 同上 |
| 嵌套 JAR | `agent.jar` 内 `libs/` 共 8 条，**全是原生 `libtool*` 动态库**（`.so`/`.dylib`），**没有嵌套 jar** | `unzip -l` 计数 8 + 条目名 |
| 发行产物 | `plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar`（72 329 B，sha256 `16e9e6d02ed1d3a080d2f5b7187e9da804348c0016956396108c46b730a76e7b`），manifest 带 `Remold-Plugin-Class: remold.mixin.MixinHotswapPlugin`、`Remold-Plugin-Name: mixin` | `unzip -p … META-INF/MANIFEST.MF` |
| 插件自身 stamp | **无**：jar 内既无 `META-INF/remold-build-stamp`，也无 `META-INF/services/remold.HotswapPlugin`（发现只靠 manifest 属性） | `unzip -l \| grep -iE 'build-stamp\|services'` → 空 |

**加载机制（推断，代码依据）**：`RemoldAgentBootstrap.loadConfiguredPlugins`（`core/src/remold/RemoldAgentBootstrap.java:502-604`）
读取系统属性 `remold.plugin.jars`，对每个存在的 jar 调 `Instrumentation.appendToSystemClassLoaderSearch(jf)`（`:532`），
再从 manifest 的 `Remold-Plugin-Class` 取候选类名，用 `Class.forName(className, true, ClassLoader.getSystemClassLoader())`（`:588`）
实例化。**未设置该属性时不加载任何插件**——agent.jar 自身不含插件类（§1 第一行），因此没有"内建插件"这条路。

## 2. 运行时加载来源（实测；探针在 `/tmp`，未提交）

探针 `/tmp/x1probe/LoadSource`：`Class.forName("remold.mixin.MixinHotSwap", false, systemClassLoader)` →
打印 ClassLoader / `getProtectionDomain().getCodeSource()` / `getResource(...)` / 从该 resource **真读字节算 SHA-256**。
JBR：`/opt/idea/jbr`（21.0.8）。四种场景各跑一个进程：

| 场景 | 启动方式 | present | ClassLoader | CodeSource | resource URL | 加载字节 sha256 |
|:--|:--|:--|:--|:--|:--|:--|
| **A 生产路径** | `-javaagent:remold-agent.jar -Dremold.plugin.jars=<plugin jar>` | **true** | `jdk.internal.loader.ClassLoaders$AppClassLoader`（`name=app`，非 bootstrap） | `file:…/plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar` | `jar:file:…remold-plugin-mixin-0.2.8.jar!/remold/mixin/MixinHotSwap.class` | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c`（33 914 B） |
| **B 只有 agent** | `-javaagent:remold-agent.jar`（不设 `remold.plugin.jars`） | **false** | — | — | — | —（`ClassNotFoundException`） |
| **C 普通 classpath** | `-cp …:<plugin jar>`，无 agent | true | `AppClassLoader` | 同上 jar | 同上 | 同上 `85579cc0…` |
| **D 双路径** | `-javaagent … -Dremold.plugin.jars=<plugin jar>` **且** `-cp …:plugin-mixin/build/classes/java/main`（classes 目录） | true | `AppClassLoader` | `file:…/plugin-mixin/build/classes/java/main/`（**classes 目录赢**） | — | 同上 `85579cc0…` |

- 场景 A 的产物侧日志同时给出加载路径：`[Plugin] Appended plugin JAR to system search: …remold-plugin-mixin-0.2.8.jar`。
- **三个参考指纹互等**（这是"未 relocation"的实测反证，不是声明）：加载字节 = jar 内条目 = 编译产物
  `plugin-mixin/build/classes/java/main/remold/mixin/MixinHotSwap.class`，三者同为
  `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c`。
- **B 场景是"不在 agent.jar 里"的直接证据**：agent 在场、classpath 干净时该类**根本加载不到**。
- **D 场景是"多加载路径"的直接证据**：`-cp` 上的 classes 目录会先于 `-Dremold.plugin.jars` 生效（app loader 的搜索顺序），
  同一份字节、不同**位置**。

对照：`agent.jar` 自身的身份（供说明"它的 stamp 管不到插件"用）——`sha256=5c78439169bb133a…`、
`stamp.git.sha=efb3ed361883f48ae9b2b248d06db5e1ccb3110e`、`stamp.sources.fingerprint=5dc52f9a326278f4…`、
`dirty=false`；**插件字节不在其中**（§1 第一行），故该指纹对插件无约束力。

## 3. 证据表（按两栏分列）

| 项目 | 证据 | 性质 |
|:--|:--|:--|
| plugin-mixin 源码模块 | `plugin-mixin/`（`settings.gradle:59`） | 推断/事实 |
| 编译产物 | `plugin-mixin/build/classes/java/main/remold/mixin/MixinHotSwap.class`，sha256 `85579cc0…214c`，33 914 B | 实测 |
| 最终发行产物 | 独立 JAR `remold-plugin-mixin-0.2.8.jar`（`build/libs/`），非嵌套、非 fat jar | 实测（zip 内容） |
| 是否进入 `agent.jar` | **否**：`remold/mixin/*` 条目 0 条；`libs/` 只有 8 个原生库 | 实测（zip 条目） |
| relocation | 插件**未**被重写：relocation 只作用于 core shade 的 ASM（`core/build.gradle:219`）；类名前后均为 `remold.mixin.MixinHotSwap`，sha256 前后同为 `85579cc0…` | 实测 |
| `MixinHotSwap` 实际加载来源 | loader `AppClassLoader`（非 bootstrap）；CodeSource = 插件 jar；resource `jar:file:…!/remold/mixin/MixinHotSwap.class` | **实测** |
| 实际加载字节 SHA-256 | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` | **实测** |
| 其他加载路径 | **存在两种**：①插件 JAR（`-Dremold.plugin.jars` / 普通 `-cp`）；②classes 目录（`-cp` 优先命中）。同一字节、不同位置 | **实测**（场景 C/D） |

## 4. 方案判断：唯一推荐 **A**（独立产物自带 stamp）

**理由只有一条（由 §2 决定）**：`MixinHotSwap` 的运行字节来自**插件 JAR / classes 目录**，`agent.jar` 里根本没有这些字节
（场景 B 直接加载不到）。因此：

- **不要**把 `agent.jar` 的 `sources.fingerprint` 扩成"也管插件"——它覆盖的源码集合里从来没有 `plugin-mixin/src`，
  那会变成**一个产物替另一个产物背书**（正是 AF-X01 要避免的事）；
- **也不要**为插件另造一套"独立的标记体系"：沿用 AF-X01 的既有形态（`META-INF/remold-build-stamp` +
  从**实际加载位置**读取），只是把**被盖章的产物**换成插件 JAR。读取端要按加载位置分派：
  resource 协议为 `jar` ⇒ 读 jar 条目；为 `file`（场景 D 的 classes 目录）⇒ 读目录 stamp。**同一个机制、两个载体**，
  不引入第二套语义。

**必须保留的独立证据**：无论方案如何落地，`MixinHotSwap.class` 的**实际加载字节 SHA-256**
（场景 A/D 均为 `85579cc0…214c`）都应作为每次验证的必读项——它是唯一能回答"这份字节是谁"的量。

**宿主侧不可控的残余面（即使做了 A 也消不掉，必须写进风险）**：
1. `-Dremold.plugin.jars` 由宿主/启动脚本给出：可以指向**另一个版本的插件 jar**，也可以干脆不设（插件缺席，功能退化但不报错）；
2. 场景 D 的 classes 目录形态：jar 级 stamp 对目录里的字节无约束力，只能靠目录 stamp；
3. 插件 JAR 目前**没有任何 stamp**（§1 末行），所以现阶段插件的新鲜度**完全不可判定**——这不是"暂时没问题"，是"无法回答"。

## 5. 分层结论

- **已证实（有读数）**：加载来源是插件 JAR 的 `CodeSource`（A/C），classes 目录在 `-cp` 上时优先（D）；
  loader 是 system app loader 而非 bootstrap；`agent.jar` 不含 `remold/mixin/*`（B 场景 + zip 条目）；
  插件字节未被 relocation（三处 SHA-256 相同）；插件 JAR 无 stamp。
- **推测（有机制依据但未观测）**：宿主（Fabric/Forge/NeoForge）实际给 `-Dremold.plugin.jars` 传什么路径、
  是否有多份插件 jar 并存、`appendToSystemClassLoaderSearch` 在宿主自定义 loader 环境下的可见性差异——本批未在真宿主里跑。
- **未能观察**：插件在**真宿主**（含 Mixin platform service）里的加载路径；`plugin-mixin` 的 `build-jars` 发行打包
  （本仓库无该任务名，发行由 `build/libs` 直接产出）；`MixinHotSwap` 之外的插件类是否走了不同路径（只测了这一个类）。

**结论状态**：加载来源**已确定**（非 INCONCLUSIVE），故给出方案 A。
