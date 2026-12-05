# RISK-41 第三批：字节链到底怎么走的（实测）

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批不预设 `LaunchClassLoader.findClass` 有缺陷。先用固定 JAR 的实例字节码读出链的形状，再在运行期给三个字节来源、
> transformer 链的每次调用与最终的类定义各打独立读数。**结论：`getClassBytes` 回退这条假设被实测否证**；
> 链确实进入、也真的产出了与原始字节不同的字节，但最终被 JVM 定义的类里没有 Mixin 的 handler。
>
> `VERDICT INCONCLUSIVE`

## 1. 固定 JAR 身份

| 项 | 值 |
|:--|:--|
| 文件 | `launchwrapper-1.12.jar`（`${R41B_DIR:-/tmp}` 下，**不入库**） |
| 大小 | 32 999 B |
| sha256 | `57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f` |
| 来源 | `https://libraries.minecraft.net/net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar`（本批未重新下载，复用 R41B 已校验副本，sha256 一致） |
| 运行时 | JBR 21.0.8（`/opt/idea/jbr`）；JBR 17 未覆盖 |

## 2. 字节码路径（`javap -c -p` on the fixed jar）

| 位置 | 事实 |
|:--|:--|
| `LaunchClassLoader.getClassBytes(String)`（`public`） | 先查 `negativeResourceCache`（命中即返回 null）→ 再查 `resourceCache`（命中即返回**缓存字节**）→ 否则从 sources 读取并 `resourceCache.put`。**缓存与"原始磁盘字节"是两个来源**，读缓存时会话内可能已被改写 |
| `LaunchClassLoader.findClass` | ①`invalidClasses` 含该名 → 直接 `ClassNotFoundException`；②`classLoaderExceptions` 前缀匹配 → `parent.loadClass`（**父委派，不跑链**）；③`cachedClasses` 已含该名 → 直接返回（**不跑链**）；④`transformerExceptions` 前缀匹配 → `URLClassLoader.findClass`（**原样定义，不跑链**）；⑤其余 → `getClassBytes(name)` → `runTransformers(name, transformedName, bytes)` → `defineClass` |
| `runTransformers`（`private`） | 遍历 `transformers` 列表逐个调用；列表由 `registerTransformer(String)` 追加 |
| 关于「`getClassBytes` 返回 null ⇒ 回退 ⇒ 绕过 Mixin」 | **待确认**（本节只是字节码阅读；§3 的实测把它否证了：`getClassBytes` 非 null 且与磁盘字节逐字节相同） |

## 3. 运行期路径观测（`run.sh --only path`）

三条独立字节来源（**分列，不合并**）：

| 读数 | 值 | 说明 |
|:--|:--|:--|
| `source.raw.sha256` | `419e687ad89296038024852ea5034df8d5f3e325da5827e2691cd7574f8a3ba6` | 直接读 fixture jar 里 `mxat/r41/app/AnonTarget.class`（未经任何 transformer） |
| `source.cache.sha256` | `419e687a…`（**与 raw 相同**） | `LaunchClassLoader.getClassBytes` 返回的字节 |
| `source.cache.null` | `false` | **假设否证点**：不是 null |
| `jvm.held.sha256` | `absent` | 生产台账 `MixinClassBaseline.appliedOf` 无记录（该类从未被生产侧登记） |
| `host.loadedBeforeRequest` | `null` | 请求前该类不在 `getAllLoadedClasses()` 里（用 `getAllLoadedClasses` 过滤，而非反射 `findLoadedClass`——后者在 21+ 不可达，R41B 曾因此得到假读数） |
| `host.cachedClasses` | `[]` | 走 `findClass` 前 `cachedClasses` 为空 |
| `host.request` / `host.behaviour` | `mxat.r41.app.AnonTarget` / **`target-body`** | 业务终局：**未织入** |
| `host.definedBy.sha` | `65ae6ba4` | 定义者 identity = 平台 `LaunchClassLoader`（非系统加载器） |
| `chain.transformers.before` | `3` | 2 个 Mixin `Proxy` + 本批的观测 transformer |
| `chain.entered` / `chain.calls` | `true` / `3` | 链**确实被调用**（不是"没进"） |
| `chain.input.sha256` | `71d2fb77d0e05e3982fb4596` | 最后一次调用的入参（**≠ raw**） |
| `chain.input.equals.raw` | `false` | 末尾 transformer 看到的已是被改写的字节 |
| `chain.output.changed` | `false` | 观测 transformer 原样返回（它只观测） |

**链的三次调用逐次定位**（观测 transformer 打印调用栈，三个字节来源因此可以互相对齐）：

| # | 被处理的类 | 入参 sha256 | 调用方链 |
|:--|:--|:--|:--|
| 1 | `mxat.r41.mixin.AnonTargetMixin`（Mixin 自身） | `85cde268…` | `MixinInfo.loadMixinClass` → `MixinServiceLaunchWrapper.getClassBytes` → `applyTransformers` |
| 2 | `mxat.r41.app.AnonTarget`（**目标**） | `419e687a…`（= raw） | `ClassInfo.forName` → `MixinServiceLaunchWrapper.getClassBytes` → `applyTransformers`（**这是一次"读"，不是定义**） |
| 3 | `mxat.r41.app.AnonTarget` | `71d2fb77…`（**已改写**） | `LaunchClassLoader.runTransformers` ← `findClass` ← `PlatformProbe.runPath`（**这才是定义路径**） |

**读法**：定义路径（第 3 次）拿到的**已经是改写后的字节**，因此「链被绕过」也不成立；问题在更后面——
被定义的类里没有 Mixin 的 handler（方法表只有 `poke`）。

## 4. 载体修复（改了什么、为什么不算绕过）

本批**没有**改动任何产品代码（`core/src`、`plugin-mixin/src` 零 diff），载体的改动只有观测能力：

| 改动 | 性质 | 为什么不算绕过 |
|:--|:--|:--|
| 追加一个只观测、原样返回的 `IClassTransformer` | 旁路观测 | 不改字节、不定义类、不触碰生产判定；它返回的永远是入参 |
| 走平台私有 `transformers` 列表插入该观测器 | 观测 | 平台的 `registerTransformer(String)` 在本环境**没有把观测器加进列表**（实测列表停在 2），因此退到私有列表；这是唯一的非公开手段，已在读数里显式打印（`observer.installed.via`） |
| 打印调用栈定位每次链调用 | 观测 | 只读 `Thread.currentThread().getStackTrace()` |

**被明令禁止的手段一件都没用**：没有测试侧 `defineClass`、没有手动定义目标类、没有注入/伪造 `live`、没有 fake
transformer（观测器不是 transformer 替身：Mixin 的两个 `Proxy` 仍在链上原位）、没有改 `MixinInnerClassHotSwap` 的拒绝判据。

## 5. 九条证据（同时成立才算"合成类真正进入 JVM"）

| # | 判据 | 结果 | 读数 |
|:--|:--|:--|:--|
| 1 | `InnerClassGenerator` 实际产出 | **不成立** | `synthetic.names = []`；`getAllLoadedClasses()` 里没有任何 `mxat.r41.app.AnonTarget$*` |
| 2 | transformer 输出 ≠ 输入 | **成立** | `chain.input.sha256 = 71d2fb77…` ≠ `source.raw.sha256 = 419e687a…`（第 3 次调用） |
| 3 | 目标类经平台 loader 定义 | **成立** | `host.definedBy.sha = 65ae6ba4`（`LaunchClassLoader` 的 identity）；`classLoaderIsPlatform = true` |
| 4 | 合成类经正常加载过程进入 JVM | **不成立** | 没有生成物可加载 |
| 5 | `getAllLoadedClasses()` 能找到 | **不成立** | 同上 |
| 6 | 生产侧与独立侧 `Class` 对象 `==` | **不成立** | 无合成类 |
| 7 | `ClassLoader` identity 一致 | **不成立** | 同上 |
| 8 | `CodeSource` 与产物来源一致 | **不成立** | 同上 |
| 9 | 匿名类 handler 的运行时行为真的执行 | **不成立** | `host.behaviour = target-body`（期望 `hook-anon`），且目标类方法表只有 `poke` |

**四个"已加载"口径分别登记**（本批只有第 1 个为真）：注册（Mixin 配置已注册 `configs.added=[mxat.r41.mixins.json]`）｜
`isLoaded()`（`loadCounter>0`，无对象）｜JVM `defineClass`（目标类有，合成类无）｜进入 `getAllLoadedClasses`（只有目标类）。

## 6. 闸门可达性 + 反向对照

| 读数 | 本批 | 反向对照（裸 JVM / 未加载目标，R41B） |
|:--|:--|:--|
| 生产侧找到 `live` | **无**（没有合成类） | 无 |
| `live != null` 分支执行 | **INCONCLUSIVE** | 未执行（`notLoaded` 命中） |
| 分支内可观察副作用 | 无 `live{raw=…}` 行 | 无 |

**成对证据未取到**：本批构造不出"该拒的输入 + 该放的输入"这一对——因为合成类本身不存在，`blockHost` / `BLOCKED` /
`GATE_REJECTED` 的写入路径依旧没有入口。按 BRIEF 规则，这一项记 `INCONCLUSIVE`，**不**用"最终没进 else"充当证据。

## 7. Fabric 独立交叉验证（单独记账）

**INCONCLUSIVE（未执行）**。本机没有 Loom / Minecraft 缓存（R41A 已实测），`tests/fabric-mixin-probe/anon/` 的首次准备
需要联网拉取 Fabric 工具链与 MC 元数据；本批未做该准备，因此**没有任何 Fabric 读数**，也**没有**把 LaunchWrapper 的
结果外推到 Fabric。

## 8. 六条负对照

| # | 负对照 | 本批读数 | 能否认定闸门可达 |
|:--|:--|:--|:--|
| ① | 字节源不可见 | **否证**：`source.cache.null=false`，且 `cache.sha256 == raw.sha256` | 不能——字节可见 |
| ② | transformer 链被绕过 | **否证**：`chain.entered=true`、`chain.calls=3`，定义路径那次入参已被改写 | 不能——链在跑 |
| ③ | 目标类已加载但未经过预期织入 | **成立（本批状态）**：字节经链改写后定义出来的类里**没有** handler（方法表只有 `poke`） | 不能——织入没有落到定义结果上 |
| ④ | 合成类只注册、不定义 | 未单独出现（`synthetic.names=[]`，连注册产物都没有） | 不能 |
| ⑤ | 生成类存在但生产侧无法发现 | 不适用（没有生成类） | 不能 |
| ⑥ | 同名类由不同 ClassLoader 加载 | 未出现（`copies=1`、定义者为平台 loader） | 不能 |

**注意第 ③ 条**：它比"没织上"更值得追——链产出了不同字节，但定义出来的类没有 handler。下一步的方向是
「为什么改写后的字节里没有 handler」（配置 targets/相位/`defaultRequire` 的落地），而不是字节获取与链的连通性。

## 9. VERDICT

```
VERDICT INCONCLUSIVE
```

理由：九条判据里只有第 2、3 条成立；合成类没有生成物（第 1/4/5/6/7/8/9 条不成立），因此生产闸门的
`live != null` 分支仍然没有执行过，`blockHost`/`BLOCKED`/`GATE_REJECTED` 没有任何可登记的变化。

## 10. 未覆盖

- **Fabric / NeoForge / 任意 MC 版本**：§7 未执行，读数不得外推。
- **JBR 17**：未覆盖；全部读数来自 21.0.8。
- **Windows 路径**：载体只用 POSIX 路径与 `/tmp`。
- **合成类的加载/定义/运行期行为**（九条第 1、4~9 条）。
- **闸门的成对证据**（§6）：构造不出"该拒 + 该放"的一对输入。
- **为什么改写后的字节里没有 handler**：已定位为下一步，本批未取到根因。
