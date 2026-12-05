# PLUGIN-X01-R1 · A4：`plugin-mixin` 完整产物清点（classes / resources / JAR 条目 / compileOnly 泄漏 / stampedClasses 范围）

> **文档类型**：实测记录（只登记读数与判定依据；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 战役 battle-20261205050210-abe2 的 A4 批次。**不改任何生产代码与构建配置**，仓库内只提交本报告。
> 结论全部由条目清点给出，凡未取到者写在 §9，不推断。

## 1. 采集方式

| 项 | 值 |
|:--|:--|
| 基线 | `feat/plugin-r1` @ `632a2a0174ca`（worktree `r1a4`） |
| 构建命令 | `./gradlew :plugin-mixin:jar --console=plain`（exit 0，未改任何配置） |
| JDK | `openjdk version "21.0.8"`（`JBR-21.0.8+9-b1163.69-jcef`） |
| Gradle | `9.7.1` |
| 采集时刻（UTC） | `2026-12-05T05:03:06Z` |
| 产物 | `plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar`（72 329 B，sha256 `16e9e6d02ed1d3a080d2f5b7187e9da804348c0016956396108c46b730a76e7b`） |
| 编译产物根 | `plugin-mixin/build/classes/java/main/` |

## 2. classes 目录全清单（24 个 class：16 顶层 + 8 内部/匿名；资源 0 个）

`find plugin-mixin/build/classes -name '*.class' | wc -l` = **24**；`plugin-mixin/build/resources` 内文件数 = **0**；
`find plugin-mixin/src -type f ! -name '*.java'` = **空**（源码树里没有非 java 资源）。

### 2.1 顶层生产类（16）

| 类（classes 目录内路径） | 字节 | sha256 |
|:--|--:|:--|
| `remold/mixin/FabricLauncherSpoof.class` | 4933 | `5ae3d95575d012dacde78fbaa3e7f40f68bc34ecc33dde2865b72d776dca8d64` || `remold/mixin/MixinBytecodeBridge.class` | 2279 | `af5e06399dbbec2e17ddf06776a80e9b57ee8e72b1322ddf137ce5d98b7378b0` || `remold/mixin/MixinBytecodeOverlay.class` | 12559 | `b170fc8b6f76e5d231e0fc84349dbac5f76c50f90821bf31ce46086f0406989b` || `remold/mixin/MixinClassBaseline.class` | 10218 | `6125528f5b52ea35dc7d1dc9f82ada1f53a60fa23562af3acbf7ed978d0b29a3` || `remold/mixin/MixinClassInfoSync.class` | 1638 | `9d0007b42a7f70382d5541594e094554b6978f01b97cb5fdd333ebfb55be4d4c` || `remold/mixin/MixinConfigDiff.class` | 6504 | `6abb37b94939f72953b36678309f62e430250ac69fe872cbf24e2861de7de103` || `remold/mixin/MixinHotSwap.class` | 33914 | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` || `remold/mixin/MixinHotswapPlugin.class` | 3243 | `efeb3f51c73a4671a85af702721c7bb358ae9a00f19998781aedf12c2c42d494` || `remold/mixin/MixinInnerClassHotSwap.class` | 28469 | `37a2e54021ab3df14c1a2c34dabe1ea92c9e40ab552131914d56a459268509a5` || `remold/mixin/MixinInnerClassSupport.class` | 3396 | `b62623dc7fe27dc6982480500544c3ec105eced0d167b2fa591d98678de27a2a` || `remold/mixin/MixinNewMixinBytes.class` | 3871 | `c0bc4b398d3aad0c0eff919bd55d2c6e649ae929d422f917529c84483f90ce99` || `remold/mixin/MixinReWeaver.class` | 7369 | `67084aa0030c7c82e9d5d11cef07b7b43b5118bebdbfba67fbc7ddd899694cbe` || `remold/mixin/MixinSyntheticSchema.class` | 5063 | `888efa02c91ea4c7b23a4020d70bcd6efd7690fc26a3ed022b068ee72e4960d7` || `remold/mixin/MixinTargetPublisher.class` | 3597 | `d30e7527564f043e0e5d246dc78c35685cc8d63e1bb08fe80f8450e827332d06` || `remold/mixin/NewMixinRegistrar.class` | 1958 | `7cfad6379572cf279610017dcd3e3c112b909e586cbd9bc55f45c0c6cc151c7e` || `remold/mixin/SyntheticAbortLedger.class` | 1565 | `ab97067536ec5eb81bcfebb1b6796b814c802c420be11df3107df6c784264f8d` |
### 2.2 内部 / 匿名类（8）

| 类（classes 目录内路径） | 字节 | sha256 |
|:--|--:|:--|
| `remold/mixin/MixinBytecodeOverlay$ProviderHandler.class` | 1799 | `676967924ec4c0ada7e78c1da2b7217f86eca1849e7f9fb9263218ca9f77e377` || `remold/mixin/MixinBytecodeOverlay$ServiceHandler.class` | 1415 | `82eb6498a0978d9862f277d3b3ef8ab7536004de39a71c6be6aa2b531e09da6e` || `remold/mixin/MixinClassBaseline$Metrics.class` | 1153 | `f97fcafc7384e0435126517b2ea98b3793d88daad7be3e058054d8d09ae63280` || `remold/mixin/MixinClassBaseline$Recorder.class` | 1783 | `8d5e179c8ae98572c1ea461d88ea3e9276f7c445f85c8ba0a6ca6eba5f98eaa4` || `remold/mixin/MixinClassInfoSync$SyncToken.class` | 1029 | `deab7d05185b3927b622dc8ab75f8e75a20a7d445af91ec24e6847cbd038ea90` || `remold/mixin/MixinHotSwap$MixinSnapshot.class` | 2714 | `2a12213f9ae481452b39313f43f5ee5697c2d661b8cf31a7080281faefe962c4` || `remold/mixin/MixinInnerClassHotSwap$InstanceProbe.class` | 423 | `19a1bf2b65e426b8ce70822bcd060037bc57394a96ef106f8b2b2a011641e81b` || `remold/mixin/MixinInnerClassHotSwap$Result.class` | 1313 | `ce855be1242e476230c1289ac5379e24139b17dbcd8a73181e73514a3e94d9ac` |
### 2.3 资源（0）

`plugin-mixin` 不产出任何资源文件；最终 JAR 里唯一的非 class 文件是 `META-INF/MANIFEST.MF`（由 `jar` 任务的 manifest 生成，
内容见 §3）。

## 3. 最终 JAR 全部条目（28 条）

`entries=28` = 24 个 class + `META-INF/MANIFEST.MF` + 3 个目录条目（`META-INF/`、`remold/`、`remold/mixin/`）。
`ct` 为 `compress_type`（0=STORED，8=DEFLATED），`size` 为未压缩大小。

| # | 条目 | ct | size | compressed | CRC32 | sha256 |
|--:|:--|--:|--:|--:|:--|:--|
| 1 | `META-INF/` | DEFLATED | 0 | 2 | `00000000` | `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855` |
| 2 | `META-INF/MANIFEST.MF` | DEFLATED | 106 | 81 | `d7b7d3e8` | `84d71ba5739269315288affc1bc9cf35104328bbf5e7255710f0d76f524316d6` |
| 3 | `remold/` | DEFLATED | 0 | 2 | `00000000` | `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855` |
| 4 | `remold/mixin/` | DEFLATED | 0 | 2 | `00000000` | `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855` |
| 5 | `remold/mixin/FabricLauncherSpoof.class` | DEFLATED | 4933 | 2243 | `0401ac48` | `5ae3d95575d012dacde78fbaa3e7f40f68bc34ecc33dde2865b72d776dca8d64` |
| 6 | `remold/mixin/MixinBytecodeBridge.class` | DEFLATED | 2279 | 1120 | `dbbb91ad` | `af5e06399dbbec2e17ddf06776a80e9b57ee8e72b1322ddf137ce5d98b7378b0` |
| 7 | `remold/mixin/MixinBytecodeOverlay$ProviderHandler.class` | DEFLATED | 1799 | 962 | `e9bedf84` | `676967924ec4c0ada7e78c1da2b7217f86eca1849e7f9fb9263218ca9f77e377` |
| 8 | `remold/mixin/MixinBytecodeOverlay$ServiceHandler.class` | DEFLATED | 1415 | 746 | `da4a2585` | `82eb6498a0978d9862f277d3b3ef8ab7536004de39a71c6be6aa2b531e09da6e` |
| 9 | `remold/mixin/MixinBytecodeOverlay.class` | DEFLATED | 12559 | 6130 | `9859110c` | `b170fc8b6f76e5d231e0fc84349dbac5f76c50f90821bf31ce46086f0406989b` |
| 10 | `remold/mixin/MixinClassBaseline$Metrics.class` | DEFLATED | 1153 | 628 | `02026edd` | `f97fcafc7384e0435126517b2ea98b3793d88daad7be3e058054d8d09ae63280` |
| 11 | `remold/mixin/MixinClassBaseline$Recorder.class` | DEFLATED | 1783 | 938 | `2d6e5a07` | `8d5e179c8ae98572c1ea461d88ea3e9276f7c445f85c8ba0a6ca6eba5f98eaa4` |
| 12 | `remold/mixin/MixinClassBaseline.class` | DEFLATED | 10218 | 4986 | `c689dd62` | `6125528f5b52ea35dc7d1dc9f82ada1f53a60fa23562af3acbf7ed978d0b29a3` |
| 13 | `remold/mixin/MixinClassInfoSync$SyncToken.class` | DEFLATED | 1029 | 549 | `39c17332` | `deab7d05185b3927b622dc8ab75f8e75a20a7d445af91ec24e6847cbd038ea90` |
| 14 | `remold/mixin/MixinClassInfoSync.class` | DEFLATED | 1638 | 774 | `1a9c0061` | `9d0007b42a7f70382d5541594e094554b6978f01b97cb5fdd333ebfb55be4d4c` |
| 15 | `remold/mixin/MixinConfigDiff.class` | DEFLATED | 6504 | 2813 | `2f90db5e` | `6abb37b94939f72953b36678309f62e430250ac69fe872cbf24e2861de7de103` |
| 16 | `remold/mixin/MixinHotSwap$MixinSnapshot.class` | DEFLATED | 2714 | 1308 | `72af5232` | `2a12213f9ae481452b39313f43f5ee5697c2d661b8cf31a7080281faefe962c4` |
| 17 | `remold/mixin/MixinHotSwap.class` | DEFLATED | 33914 | 15789 | `75ffb5c8` | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` |
| 18 | `remold/mixin/MixinHotswapPlugin.class` | DEFLATED | 3243 | 1659 | `d2fb12c3` | `efeb3f51c73a4671a85af702721c7bb358ae9a00f19998781aedf12c2c42d494` |
| 19 | `remold/mixin/MixinInnerClassHotSwap$InstanceProbe.class` | DEFLATED | 423 | 254 | `1e9ab8bf` | `19a1bf2b65e426b8ce70822bcd060037bc57394a96ef106f8b2b2a011641e81b` |
| 20 | `remold/mixin/MixinInnerClassHotSwap$Result.class` | DEFLATED | 1313 | 668 | `0175f3da` | `ce855be1242e476230c1289ac5379e24139b17dbcd8a73181e73514a3e94d9ac` |
| 21 | `remold/mixin/MixinInnerClassHotSwap.class` | DEFLATED | 28469 | 13176 | `c287cc79` | `37a2e54021ab3df14c1a2c34dabe1ea92c9e40ab552131914d56a459268509a5` |
| 22 | `remold/mixin/MixinInnerClassSupport.class` | DEFLATED | 3396 | 1723 | `69be0250` | `b62623dc7fe27dc6982480500544c3ec105eced0d167b2fa591d98678de27a2a` |
| 23 | `remold/mixin/MixinNewMixinBytes.class` | DEFLATED | 3871 | 1979 | `bf605fe8` | `c0bc4b398d3aad0c0eff919bd55d2c6e649ae929d422f917529c84483f90ce99` |
| 24 | `remold/mixin/MixinReWeaver.class` | DEFLATED | 7369 | 3758 | `9f68bae0` | `67084aa0030c7c82e9d5d11cef07b7b43b5118bebdbfba67fbc7ddd899694cbe` |
| 25 | `remold/mixin/MixinSyntheticSchema.class` | DEFLATED | 5063 | 2329 | `906bbce1` | `888efa02c91ea4c7b23a4020d70bcd6efd7690fc26a3ed022b068ee72e4960d7` |
| 26 | `remold/mixin/MixinTargetPublisher.class` | DEFLATED | 3597 | 1820 | `0cd27344` | `d30e7527564f043e0e5d246dc78c35685cc8d63e1bb08fe80f8450e827332d06` |
| 27 | `remold/mixin/NewMixinRegistrar.class` | DEFLATED | 1958 | 824 | `cba0cd48` | `7cfad6379572cf279610017dcd3e3c112b909e586cbd9bc55f45c0c6cc151c7e` |
| 28 | `remold/mixin/SyntheticAbortLedger.class` | DEFLATED | 1565 | 838 | `231a5d0d` | `ab97067536ec5eb81bcfebb1b6796b814c802c420be11df3107df6c784264f8d` |

**与 classes 目录的对账**：`JAR − classes 目录` = `META-INF/`、`META-INF/MANIFEST.MF`、`remold/`、`remold/mixin/`
（都是目录条目或 manifest）；`classes 目录 − JAR` = **空**。**每个 class 条目在 JAR 内的 sha256 与 classes 目录内同名文件逐条相同**
（见上两张表，无一处差异）——也就是说这个 JAR 没有对插件字节做任何重写（与 X1 的 relocation 结论一致）。

**`META-INF/MANIFEST.MF` 内容**（106 B）：`Manifest-Version: 1.0`、`Remold-Plugin-Class: remold.mixin.MixinHotswapPlugin`、
`Remold-Plugin-Name: mixin`。**没有** `Implementation-Version`、**没有** 任何 stamp 条目。

## 4. `compileOnly` 泄漏检查（评审点 A4 的核心）

`plugin-mixin/build.gradle` 的 `dependencies{}` 声明四组 `compileOnly`：`project(':api')`、`project(':core')`、
`org.spongepowered:mixin:0.8.5`、`org.ow2.asm:asm` + `asm-tree`。逐组对 JAR 条目做前缀检查：

| 组 | 检查的前缀 | 命中条目数 | 命中条目 |
|:--|:--|--:|:--|
| core / api（编译期宿主） | `remold/` 中**除** `remold/mixin/` 以外（**不含目录条目**，见下注） | **0** | （无） |
| Sponge Mixin | `org/spongepowered/` | **0** | （无） |
| ASM | `org/objectweb/asm/` | **0** | （无） |

> **口径说明（一处差点写成假阳性）**：首轮脚本用"`remold/` 前缀且不以 `remold/mixin/` 开头"做检查，命中了 **1** 条 ——
> 但那是**目录条目 `remold/` 本身**（size=0、CRC=00000000），不是类。目录条目由 `jar` 任务自动生成，不含字节，
> 不构成"core/api 类被打包"。**排除目录条目后的真实结果是 0 条泄漏**。这条写在这里而不是悄悄改数，
> 因为"检查脚本自己产生的假阳性"与"真的泄漏"必须能区分开；§3 的全条目表已经列出 `remold/` 是目录条目（`ct=8, size=0`）。

**结论：0 条泄漏 / 0 条泄漏 / 0 条泄漏。** 三组 `compileOnly` 依赖**一个字节都没有被打进插件 JAR**：
JAR 内 `remold/` 前缀下的条目只有 `remold/mixin/*`（16 顶层 + 8 内部）与目录条目，`org/spongepowered/`、
`org/objectweb/asm/` 前缀**条目数为 0**。这与 Gradle 的 `compileOnly` 语义以及 `plugin-mixin` 只有 `jar` 任务
（无 `shadowJar`、无 `from(zipTree(...))`）一致——但上面的条目清点才是判据。

## 5. 四组 `compileOnly` 实际解析到的坐标、版本与 artifact sha256

`./gradlew :plugin-mixin:dependencies --configuration compileClasspath --console=plain`（exit 0）的解析结果：

```
+--- project ':api'
+--- project ':core'
+--- org.spongepowered:mixin:0.8.5
+--- org.ow2.asm:asm:9.11.1
\--- org.ow2.asm:asm-tree:9.11.1 (*)
```

| 组 | 坐标 | 版本 | artifact 文件 | sha256 |
|:--|:--|:--|:--|:--|
| api | `project ':api'` | 无版本（同一构建） | **未取到**：本 worktree 未构建 api 的 jar（无 `api/build/libs/`），project 依赖以 classes 参与编译 | 未取到（见 §9） |
| core | `project ':core'` | 无版本（同一构建） | 同上 | 未取到（见 §9） |
| Sponge Mixin | `org.spongepowered:mixin` | `0.8.5` | `mixin-0.8.5.jar`（Gradle cache） | `ca15a907e4d1f6b38cefed51d7df96a83347dcfb0bc8ced53111519e991d887d` |
| ASM | `org.ow2.asm:asm` | `9.11.1` | `asm-9.11.1.jar` | `ae4e6e10d59d0a1500317764b21881ad883f8550e33c66e6142f7032c6fb566c` |
| ASM tree | `org.ow2.asm:asm-tree` | `9.11.1` | `asm-tree-9.11.1.jar` | `2b15c3c1b288a9fad3bb2cd6d988ba9521554914ed1f2a2029141fa3f483154a` |

`stamp.context.deps` 若按评审建议记录"实际解析的坐标 + 版本 + artifact sha256"，上表就是可用字段集；
**它只用于诊断**（"这份插件是针对哪套宿主编译的"），不应进入源码指纹——因为 `compileOnly` 依赖**不产生字节**（§4 已证 0 泄漏），
把它们纳入指纹只会让指纹随宿主升级而抖动，却不代表插件自身变了。

## 6. `stampedClasses` 应覆盖谁：**全部 24 个 class**（16 顶层 + 8 内部）

**结论**：覆盖 `plugin-mixin` 产出的**全部 24 个 class 条目**，而不是"只覆盖 `MixinHotSwap.class`"或"只覆盖顶层类"。

理由（按判据写，不靠直觉）：

1. **内部/匿名类是行为的一部分**：8 个内部类里 `MixinBytecodeOverlay$ServiceHandler`、`$ProviderHandler`、
   `MixinInnerClassHotSwap$InstanceProbe`、`$Result`、`MixinClassBaseline$Recorder`、`$Metrics`、
   `MixinHotSwap$MixinSnapshot`、`MixinClassInfoSync$SyncToken` 都参与实际执行路径（handler / 探针 / 快照 / 记账）。
   只覆盖顶层类会让"改内部类"完全不可见。
2. **"非关键类被替换"场景在只覆盖关键类时不可检测**：设 stamp 只含 `MixinHotSwap.class`。把
   `MixinReWeaver.class`（7 369 B）换成另一个构建的同名类、`MixinHotSwap.class` 保持不变 ⇒ `judgeStamp` 逐条比对
   只会比到 `MixinHotSwap.class`，判据仍然是 **`FRESH`**。也就是说"改的不是关键类"这种替换会让产物身份判定失效。
   **这个场景不可接受**：插件是热更链路的一环，改 `MixinReWeaver` / `MixinInnerClassHotSwap` 完全可能改变行为。
3. **代价可以忽略**：24 个 class 合计约 0.14 MB（24 条 sha256），相对于构建里已有的 javac/ASM 工作量是噪声。
4. **清单必须由产物自身推导**（`jar` 里的 `*.class` 条目枚举），不能手写常量：手写清单在"新增一个类"时会漏，
   而漏掉的类正是下一轮"非关键类被替换"的入口。`stamp.classes.count` 只能保护"读者少比了几条"，保护不了"作者漏写了新类"。

## 7. 是否需要 `product.entries` manifest digest（对除 stamp 自身外的全部条目做一次摘要）：**需要**

**结论**：需要。它是唯一能覆盖"条目集合本身"的判据——除 stamp 自身外，所有条目（class + 资源 + 目录条目不参与）
按 `(name, sha256(bytes))` 排序后做一次总摘要，写进 `stamp.entries.digest`。

| 问 | 答 |
|:--|:--|
| 加上它之后，"非关键类被替换"能测到吗？ | **能**。§6 场景里被替换的 `MixinReWeaver.class` 会改变 `entries.digest` ⇒ `STALE`，而不是 `FRESH`。 |
| 它比逐类清单多了什么？ | 覆盖**新增/删除条目**（新类、被删类、被打进来的资源）。逐类清单只能覆盖"清单里列出的那些"。 |
| 代价 | 每次构建多一次全量读取：本插件 28 条 / 0.14 MB；`agent.jar` 约 2.3 MB。写入端与校验端各一次。 |
| 对 relocation 的影响 | **digest 必须在重写之后计算**。`core` 的 `shadowJar` 会把 `org.objectweb.asm` 重写成 `remold.internal.asm`（`core/build.gradle:219`），
若 digest 在 relocation 之前算，产物与摘要必然不一致。这也正是 A1 那条"stamp 影响内容必须是 Gradle 明确输入、不能靠 `doLast` 在 UP-TO-DATE 时仍然执行"的落点：
digest 要么作为 `Jar` 的输入在打包时写入，要么在 `doLast` 里写但**同时把 stamp 文件声明为产物输入**，否则 UP-TO-DATE 时不会被重算。 |
| 与逐类清单的关系 | **不互相替代**：逐类清单给出"哪个类变了"（诊断），digest 给出"整个归档是否就是这份"（完整性）。两者都留。 |

## 8. 继承 / 放弃的既有保证（`AgentFreshness.judgeStamp` 现在到底保证什么）

先读清现状（`tests/src/AgentFreshness.java:253-330`）：`judgeStamp` 是**按配置的类清单**检查，**不是**对整个 JAR 做全内容哈希。

**继承的保证**（扩展 `ProductProfile` 时必须写清是哪一条）：

1. **逐类字节比对**：对 stamp 里声明的每个类，比较产物侧（`stamp.class.*.post` 对 jar / `.pre` 对目录）与实际产物字节，
   以及 stamp 的 `.pre` 与当前构建输出（`:279-300`）。⇒ 声明过的类被改动 ⇒ `STALE(product)` / `STALE(build-output)`。
2. **声明数量的下限保护**：`stamp.classes.count` 与"实际比对的条数"比较，少了就 `INCONCLUSIVE(stamp-count)`（`:312-315`）。
   ⇒ 读者不能"少比几条还算 FRESH"。
3. **源码树对账**：`stamp.sources.fingerprint` 与当前工作区指纹比较（`:318-324`）。⇒ 产物不是这棵树的输出时 `STALE(sources)`。
4. **形态与可解析性**：`stamp.form` 与产物形态不符、stamp 缺失、stamp 不可解析 ⇒ `INCONCLUSIVE`（`:259-274`）。
   ⇒ 判不了就说判不了，不猜。

**放弃的（现状**没有**的保证）**：

1. **没有全归档摘要**：清单之外的字节（本批里就是"没被列进 stamp 的类/资源"）**完全不参与判定** —— 这正是 §6/§7 要补的那条。
2. **不比对条目集合/顺序/压缩元数据/签名**：即使以后加了 `entries.digest`，`compress_type`、条目顺序、`MANIFEST` 签名也不在判据内
   （它们不影响加载语义，但"逐字节相同的归档"要比这些）。
3. **不验证依赖**：§5 的 `compileOnly` artifact 不在指纹内（正确取舍，见 §5 末段），因此"插件针对另一套宿主编译"这件事不可由 stamp 发现。

## 9. 未取到项

| 项 | 状态 | 缺什么 |
|:--|:--|:--|
| `project ':api'` 的 artifact sha256 | **未取到** | 本 worktree 未构建 api 的 jar（无 `api/build/libs/`）；project 依赖以 classes 目录参与编译，没有独立 artifact 文件。要补需先 `./gradlew :api:jar` 再对产物取哈希（本批不改配置，故未做）。 |
| `project ':core'` 的 artifact sha256 | **未取到** | 同上。 |
| 资源条目 | **不存在** | `src/` 下无非 java 文件、`build/resources` 为空，故插件没有资源可清点；最终 JAR 唯一的非 class 文件是 `META-INF/MANIFEST.MF`（§3 已给内容与 sha256）。 |
| 签名信息 | **不存在** | JAR 未签名（无 `META-INF/*.SF`/`*.RSA`/`*.DSA` 条目，见 §3 全表）。 |
