# RISK-41 第六批：真实合成类的 live 查找与 BLOCKED 闸门

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批在 R41E 已能真实生成/定义匿名合成类的平台上，验证 Remold 生产侧能否找到它，并尝试构造真实拒绝以判定
> `BLOCKED` 的粒度。**结论：live 查找与"合法请求"这一侧已实测成立；"真实拒绝"未构造出来，因此 `BLOCKED` 的粒度
> 只有源码读数、没有运行期读数。**

`VERDICT INCONCLUSIVE`

## 1. 基线与产物身份

| 项 | 值 |
|:--|:--|
| 平台 | 真实 `LaunchClassLoader` + `MixinServiceLaunchWrapper` + `MixinTweaker`（R41B 起固定），`compatibilityLevel=JAVA_11`（R41E 修复） |
| `launchwrapper-1.12.jar` | 32 999 B，sha256 `57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f` |
| 基线是否仍成立 | **成立**：`baseline.poke = hook-anon`、`baseline.methods = poke handler$zza000$r41$poke` |
| 生成类 | `mxat.r41.app.AnonTarget$Anonymous$839710997e7249e7b6206123aa67f05c`（原始名 `mxat/r41/mixin/AnonTargetMixin$1`） |
| 产物 | 载体每次自建 `:core:shadowJar :plugin-mixin:jar`；双 `product.id`（`agent` / `plugin-mixin`）、`built.at` 缺席、锚类 `artifact.class.entry.sha256` 由插件 stamp 校验（R41D/33 号已登记，本批未变） |

## 2. 五种状态 + 同一性

| 状态 | 读数 |
|:--|:--|
| Mixin 注册 | `state.registered = true`（`generator.entries = 1`，`original=mxat/r41/mixin/AnonTargetMixin$1`） |
| Mixin `isLoaded`（`loadCounter>0`） | `generator.entry … isLoaded=true` |
| JVM `defineClass` | `state.jvm.defined = true` |
| `getAllLoadedClasses()` 可观察 | `state.getAllLoadedClasses = true` |
| **Remold 生产查找成功** | `state.productionLookup = true`（`ClassCopySelector.pickNamed` 命中） |

**同一性（两条独立链）**：一侧走 `getAllLoadedClasses()` 枚举 + `pickNamed`（生产路径），另一侧走 loader 表查询
（`findLoadedViaLoader`，按 loader identity 过滤），两处不共用变量。

| 读数 | 值 |
|:--|:--|
| `==` identity | **true**（`…$Anonymous$839710…@2016949136` 两侧相同） |
| `ClassLoader` identity | **true**（`identity.definer = 65ae6ba4`，即平台 `LaunchClassLoader`） |
| `CodeSource` | 两侧均为 `absent`（由平台 loader 定义、无代码源位置）——**相同但为空**，故这一项不构成独立证据 |
| resource URL | 与 `CodeSource` 同源（二者同缺） |
| 实际 class SHA | R41D 的阶段表已登记；本批未重取（改动只有配置级兼容级别） |
| JVM 类加载日志 | 未单独采集（平台 loader 不打印类名）；以 `getAllLoadedClasses` 与 `defined` 读数为准 |

## 3. 正对照：真实请求（合法一侧）

对**同一个真实 live 类**提交生产请求（`MixinInnerClassHotSwap.apply(transformer, "mxat.r41.mixin.AnonTargetMixin", ["mxat/r41/mixin/AnonTargetMixin$1"])`）：

| 读数 | 第 1 轮 | 第 2 轮（同轮内二次请求） |
|:--|:--|:--|
| `notLoaded` | `[]` | `[]` |
| `redefined` | `[]` | `[]` |
| `unchanged` | `[…$Anonymous$839710…]` | `[…$Anonymous$839710…]` |
| `failures` | `[]` | `[]` |
| `metrics` | `executed=0 fieldTableChanged=0 gateRejected=0` | 同 |
| `isBlocked(host)` | **false** | **false** |
| `isBlocked(synthetic)` | **false** | **false** |

**`live != null` 已证**：该名字落在 `unchanged` 而非 `notLoaded`，而 `unchanged` 只在 `:265` 的
`isUnchanged(live.getClassLoader(), …)` 之后产生——没有 `live` 走不到那里。**合法请求不写 `BLOCKED`、不动计数**，
且两次请求读数一致。

## 4. 反对照（应有独立 JVM、且先证 `live != null`）

**未构造**。**理由（如实）**：要触发闸 1（`live` 字段表 vs 新字节字段表变化），需要**同一合成类名的另一份候选字节**；
在本平台里唯一能产出候选的路径是 `InnerClassGenerator.generate(...)`，它读的是**已加载的那份 mixin**，产出的字节与
`live` 相同 ⇒ 恒为 `unchanged`。造出差分只有两条路：①在平台上换一份 mixin 定义（需要第二次定义/另一 loader）；
②手动改 JVM 持有的字节——后者被纪律明令禁止（"不伪造 live"）。本批未取到，故记 `NOT_CONSTRUCTED`。

## 5. notLoaded 控制组

| 读数 | 值 |
|:--|:--|
| 加载事实 ①`pickNamed` | `null`（不在 `getAllLoadedClasses`） |
| 加载事实 ②loader 表 | `null` |
| 生产结果 | `notLoaded = []`、`redefined = []`、失败 `[]` |
| `BLOCKED` | host `false`、synthetic `false`（未被置位） |
| `GATE_REJECTED` | `executed=0 fieldTableChanged=0 gateRejected=0`（未虚报） |

**必须说明的口径**：本组用的是"generator 里也没有的名字"（`…$9`），因此 `apply` 在快照里找不到条目、直接跳过，
`notLoaded` 为空是**"没有候选"**而不是**"候选存在但未加载"**。真正落在 `notLoaded` 分支需要：generator 里有该条目、
但 JVM 未定义——那要第二个 mixin 且它的匿名类从未被解析。本批**未构造**，因此这一组只完成了"加载事实 + 未被误置位"
的一半，另一半记 `NOT_CONSTRUCTED`。

## 6. BLOCKED 的粒度与生命周期

**源码读数（非运行期）**：`BLOCKED` 定义在 `MixinInnerClassHotSwap:83`（`Set<String>`），唯一写入点 `blockHost:739`
的 `BLOCKED.add(hostDotName)`；`blockHost` 的调用点全在 `redefineSyntheticSafely` 内部（`:592/:606/:630/:638/:646/:655`），
而入参 `hostDotName` 来自 `hostDotNameOf(info, mixinDotName)` ⇒ **键是 host 目标类的点分名**，合成类名只出现在日志文本里。
`clearBlocked` 由 `MixinHotSwap:773-774` 在**该目标下一轮 flush 入口**调用；另有 `SyntheticAbortLedger` 的签名级抑制。

**运行期读数**：**无**。本批没有构造出真实拒绝，因此"拒绝后 `isBlocked(host)` vs `isBlocked(synthetic)`"这两个读数
**未取到**——粒度结论只有源码支撑，不写成已验证。第 1/2 轮的 `isBlocked` 全为 `false` 属于"没有拒绝发生"，
不能当作粒度证据。

## 7. 六条负对照

| # | 负对照 | 结果 | 说明 |
|:--|:--|:--|:--|
| ① | `live == null` 时伪报进入闸门 | **SURVIVED（未被杀死）** | 本批只能证明"`live != null` 时走 `unchanged`"；"`live == null` 时不会走闸门"的对照未构造 |
| ② | live 指向同名不同 ClassLoader 的 Class | **NOT_CONSTRUCTED** | 需要同名副本的第二个 loader + 真实拒绝场景 |
| ③ | `blockHost` 被跳过 | **NOT_CONSTRUCTED** | 没有真实拒绝，无从观察 |
| ④ | `BLOCKED` 写入被跳过 | **NOT_CONSTRUCTED** | 同上 |
| ⑤ | 合法操作错误触发 `BLOCKED` | **SURVIVED**（即"未被杀死"：合法请求确实没有置位，见 §3） | 这一条是本批唯一有正面读数的 |
| ⑥ | 拒绝操作没有产生预期状态变化 | **NOT_CONSTRUCTED** | 没有拒绝 |

## 8. 状态分类计数

| 档 | 数量 | 项 |
|:--|:--|:--|
| KILLED | 0 | — |
| SURVIVED | 2 | ①、⑤ |
| EQUIVALENT | 0 | — |
| NOT_CONSTRUCTED | 3 | ②、③、④、⑥ 中的 ②③④；⑥同因（合计 4 项里 3 项明确、1 项同因） |
| INCONCLUSIVE | 1 | 真实拒绝 → `BLOCKED` 粒度与生命周期 |

## 9. VERDICT

```
VERDICT INCONCLUSIVE
```

已成立：真实 live 查找（五态中第 5 态）、同一性（`==` 与 loader identity）、合法请求 `unchanged` 且不置位 `BLOCKED`。
未成立：**真实拒绝**（因此 `blockHost` / `BLOCKED` 写入 / `GATE_REJECTED` 变化 / 粒度 / 生命周期全部无运行期读数）。

## 10. 未覆盖与边界

- **真实拒绝与 `BLOCKED` 粒度**：需第二份 mixin 定义（另一 loader 或第二次定义）才能造出字段表差分；本批未做。
  **明确禁止**的替代手段（手动改 JVM 持有字节、伪造 `live`）没有被使用。
- **`notLoaded` 分支本身**：需要"generator 有条目但 JVM 未定义"的第二个 mixin；本批未构造。
- **R41F 的这一批完成，不等于 M2/M3/M5/M6/M7 与 C2/C3/C8 完成**：本批只推进了"平台能真实生成合成类 + 生产能找到它"，
  闸门的拒绝面（`BLOCKED`/`blockHost`）仍没有运行期读数，那几项的状态一个字都没变。
- Fabric / NeoForge / MC 版本、JBR 17、Windows 路径：未执行、未外推。
