# R41I：Fabric / ModLauncher 生成协议的只读审计

> **文档类型**：审计记录（只登记读数与判定；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批只回答一个问题：**Fabric / ModLauncher 是否改变了合成类的「命名与身份生成」机制，还是只改变了「字节转换与
> 类定义」路径？** 严格只读：未搭载体、未改代码、未下载 Minecraft/Loom/Loader。

## 0. 结论摘要

**生成与命名在 Mixin 自己的 artifact 里，不在平台里。** 本机可检查的那份 `org.spongepowered:mixin:0.8.5` 中，
`InnerClassGenerator` **从不引用 `IClassProvider`**（字节码统计：引用次数 0），命名完全由
`InnerClassInfo.getName()` + `getUniqueReference()` 决定；平台侧的接口缝是 `IClassProvider`（定义类）与
`IMixinService`（服务装配），**不参与命名**。

**但 Fabric 用的是它自己的 fork（`net.fabricmc:sponge-mixin`），本机没有该 artifact ⇒ fork 是否改过
`InnerClassGenerator` 无法检查 ⇒ 记 `UNKNOWN`**，按 BRIEF 不把它推导成可行或不可行。

## 1. 实际依赖身份与 SHA-256

| 项 | 读数 |
|:--|:--|
| 仓库声明（`plugin-mixin/build.gradle:49`） | `compileOnly 'org.spongepowered:mixin:0.8.5'` —— **Sponge 上游坐标**，不是 Fabric fork |
| 实际解析到的 artifact | `org.spongepowered:mixin:0.8.5`，文件 `mixin-0.8.5.jar`，**1 089 277 B** |
| **SHA-256（本批自算）** | `ca15a907e4d1f6b38cefed51d7df96a83347dcfb0bc8ced53111519e991d887d` |
| Manifest 版本串 | `Implementation-Version: 0.8.5+Jenkins-b310.git-155314e6e91465dad727e621a569906a410cd6f4`（Jenkins 构建号 + git 前缀，Sponge 上游风格） |
| 是否 Fabric fork | **否**（坐标与 manifest 都指向 Sponge 上游 0.8.5） |
| Fabric `sponge-mixin` | **UNKNOWN** —— 本机 Gradle 缓存中无 `*fabric-loader*` / `*modlauncher*` / `*knot*` 产物（实测检索为空） |
| `.sources/` 外部源码镜像 | **不可用**：本 worktree 下 `.sources/` 不存在（AGENTS §3 要求先查它，已查，空） |
| Minecraft / Loom 环境 | 未下载（BRIEF 禁止） |

## 2. Fabric 生成命名调用链

**可检查部分（Mixin 本体，与平台无关）**：

```
InnerClassGenerator.registerInnerClass(MixinInfo, ClassInfo, String)     // 登记，key = 原始名
  └─ InnerClassInfo 构造（name 字段尚未计算）
InnerClassInfo.getName()                                                  // :0 getfield name / :4 areturn（缓存字段）
  └─ 首次调用时 → getUniqueReference(String originalName, ClassInfo owner)
        ├─ 取 originalName 最后一个 '$' 之后的段
        ├─ 若 ^[0-9]+$ → 换成 "Anonymous"（唯一分支）
        └─ String.format("%s$%s$%s", target, suffix, UUID.randomUUID().toString().replace("-",""))
InnerClassGenerator.generate(String, ClassNode)                            // 已带生成名后生成字节
```

**Fabric 侧（不可检查）**：`sponge-mixin` fork 的 `InnerClassGenerator` 是否与上游一致 —— **UNKNOWN**。
可确定的是：Fabric 的差异点在 **MixinService / IClassProvider 的实现**（Knot 定义类、`IClassProvider.defineClass`），
那是 §6 的「定义」职责，不是 §2 的「命名」职责。

## 3. ModLauncher 生成命名调用链

ModLauncher 自身（`cpw.mods:modlauncher`）**不含 Mixin**；它提供 `ITransformationService` 与 `ITransformer`
（`ClassTransformer.transform(ClassTransformer.TransformTarget, …)`）这套**加载期转换协议**，Mixin 的
`MixinServiceModLauncher` 把 Mixin 挂进该协议。

⇒ 命名仍由 Mixin 的 `InnerClassGenerator` 决定；ModLauncher 的贡献是**何时/如何把 transform 结果交给定义方**。
本机无 `modlauncher` artifact ⇒ **实现细节 UNKNOWN**。

## 4. 两平台与 LaunchWrapper 的差异表

| 维度 | LaunchWrapper（本仓库实测，R41B–R41H） | Fabric（Loom/Knot） | ModLauncher |
|:--|:--|:--|:--|
| **生成** | Mixin `InnerClassGenerator.generate` 产字节 | 同（Mixin 自己的生成器；fork 是否改动 **UNKNOWN**） | 同（**UNKNOWN**） |
| **命名** | `getUniqueReference` → `…$<suffix>$<UUID>`（**实测**：匿名 `$Anonymous$…`、具名 `$NestedHandler$…` 均带 32 位 hex） | **规范承诺**：由 Mixin 决定；**实现现状**：fork 未检查 ⇒ **UNKNOWN** | 同左 |
| **身份** | `Class` identity 由平台 loader 定义决定（R41F 实测 `==` 成立） | 规范：由 Knot 的 `KnotClassLoader` 定义；实现未检查 | 规范：由 `TransformingClassLoader` 定义；未检查 |
| **缓存** | `innerClasses` 以**原始名**为 key；`InnerClassInfo.name` 首次计算后缓存（字节码 `getfield name`） | 同结构（同一生成器）；fork 差异未检查 | 同左 |
| **定义** | `LaunchClassLoader.findClass` → `defineClass`（本仓库有完整实测） | `IClassProvider.defineClass`（Knot 实现） | `ITransformer` 返回字节 → 平台 `defineClass` |

**两条禁令的执行情况**：本表**没有**把「平台改了 ClassLoader/`defineClass` 路径」写成「改了命名机制」（§2 与 §6 分列）；
也**没有**把「平台能生成 Class」写成「平台可构造同名异字节」（§7 专列该项，结论是未证）。

## 5. UUID 使用证据

在本机解析到的那份 jar 上（`javap -p -c`）：

```
private static java.lang.String getUniqueReference(java.lang.String, ClassInfo);
   ...
   41: invokestatic  #53   // Method java/util/UUID.randomUUID:()Ljava/util/UUID;
   44: invokevirtual #54   // Method java/util/UUID.toString:()Ljava/lang/String;
   ...
```

统计：该 jar 的 `InnerClassGenerator.class` 中 `UUID.randomUUID` 出现 **1 次**，位于 `getUniqueReference`；
`InnerClassGenerator` 全类对 `IClassProvider` 的引用 **0 次**（即命名不经过平台提供的接口）。
`InnerClassInfo.getName()` 的字节码是 `getfield name; areturn` —— **纯读缓存字段**，没有分支、没有重新命名。

## 6. 类生成与类定义的职责边界

| 职责 | 归属 | 证据 |
|:--|:--|:--|
| 决定合成类的 binary name | **Mixin**（`InnerClassGenerator`） | §5：`getUniqueReference` + `getName` 缓存字段；对 `IClassProvider` 引用 0 |
| 产出合成类字节 | **Mixin** | `generate(String, ClassNode)` 在 `InnerClassGenerator` 内 |
| 把字节变成 `Class` | **平台** | LaunchWrapper: `findClass`→`defineClass`；Fabric: `IClassProvider`；ModLauncher: `ITransformer`→平台定义 |
| 候选字节缓存/重织识别 | **Mixin**（`innerClasses` 按原始名） | `registerInnerClass` 的 key 是原始名 |

⇒ 平台的改动面在**第三行**（定义）与**何时转换**，不在第一行（命名）。这与 BRIEF 的核心问题对应：
**只改「字节转换与类定义」路径，没有改「命名与身份生成」机制。**

## 7. 同一 `InnerClassInfo` 复用审查

- `InnerClassInfo.name` 是**构造后首次 `getName()` 计算并缓存**的字段（§5 字节码）。
- `innerClasses` 以**原始名**为 key（`registerInnerClass`）。
- ⇒ 若同一会话里同一原始名只被登记一次，则**同一 `InnerClassInfo` 实例的名字稳定**；
  要让它产出**不同字节**，必须替换 **mixin 自身**的字节（`redefineClasses`，且不得改字段/方法签名），
  或新建一条登记（⇒ 新 UUID ⇒ 名字变）。
- **本批不为此修改或替换 Mixin 字节**（BRIEF 明令）。该路径在 LaunchWrapper 上**未验证**，在 Fabric/ModLauncher 上
  **无法检查**（无 artifact）⇒ 记 `UNKNOWN`。

## 8. 建议

**规范承诺 vs 实现现状分开说**：
- 规范承诺：Mixin 的生成与命名是 Mixin 内部职责，平台只提供 `IClassProvider` 等定义/服务接口。这一点在**上游 0.8.5 的字节码**上成立。
- 实现现状：**Fabric fork 与 ModLauncher 两侧的实现本机都没有**，因此「它们是否仍用随机 UUID」**无法检查**。

⇒ 按 BRIEF 的 A/B/C/D 口径，两侧都只能给 **D（UNKNOWN）**；**不把 D 推导成"值得投入"或"不值得投入"的结论**。

FABRIC-VERDICT D 本机无 `net.fabricmc:sponge-mixin` artifact，生成器实现未检查；可检查的上游 Mixin 0.8.5 中命名与定义分属 Mixin/平台两层

MODLAUNCHER-VERDICT D 本机无 `modlauncher` artifact；其协议只负责转换与定义，命名仍归 Mixin，但实现未检查

RECOMMENDATION 保留 UNKNOWN 不投入

**理由**：本批能确证的只有「上游 Mixin 的命名不经过平台接口」这一层；再往前一步（fork/ModLauncher 是否改了生成器）
没有任何本机证据。按 BRIEF「查不到就记 D，不为凑 A/B 推断」，此时**投入平台载体无法得到新证据的比例未知**，
而最小实验本身需要联网拉 Fabric Loader + MC jar（R41H §6 已评估过成本）。**在拿到 fork 的实际字节码之前不建议启动平台实现批次**；
若日后要解 UNKNOWN，最便宜的一步是**只取 `net.fabricmc:sponge-mixin` 的 jar**（几 MB，不需要 MC 本体），
对它的 `InnerClassGenerator` 做与 §5 完全相同的 `javap` 比对——那一步不构成"搭平台载体"。

## 9. 未覆盖

- Fabric `sponge-mixin` fork 的 `InnerClassGenerator` 实现：**未检查**（无 artifact、未下载）。
- ModLauncher / Knot 的实际类定义路径：**未检查**。
- 「同一 `InnerClassInfo` + 替换 mixin 字节」这条剩余门：**未验证**（本批禁止改 Mixin 字节）。
- R41C–R41H 的历史结论全部保留、未被本批覆盖：R41G 的 UUID 命名、R41H 的具名类同样带 UUID、R41F 的真实 live 查找与合法请求读数。
- MC 版本行为、Windows、JBR 17：未覆盖。
