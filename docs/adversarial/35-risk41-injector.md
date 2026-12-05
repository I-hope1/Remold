# RISK-41 第五批：stage 0 注入器内部原因与载体修复

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批填 R41D 留下的「A 的哪一步」。结论：**不是注入器内部的原因，而是载体的 mixin 配置**
> ——`compatibilityLevel=JAVA_8` 低于 mixin 体内匿名类所需的 `JAVA_11`（Mixin 需要 `[NESTING]` 语言特性），
> Mixin 因此**整条 mixin 被跳过**（只留下标记字节，不注入）。改配置后两个对照都织上、合成类出现。
>
> `VERDICT ATTRIBUTED: other`（载体配置错误；作用面确实只在匿名类夹具）

## 1. 手段（日志如何出来、是否改行为）

| 项 | 内容 |
|:--|:--|
| 手段 | 给 JVM 加**真实 log4j2 provider**：`-Dlog4j2.configurationFile=<临时目录>/log4j2.xml`，内容是一个 `Console` appender + `org.spongepowered` logger level `debug` |
| 为什么需要 | Mixin 的 LaunchWrapper 适配器把日志交给 Log4j2；本环境此前**没有**任何 provider ⇒ 全部行被丢弃（这正是 R41D 记的"日志未取到"） |
| 是否改行为 | **不改**：只加了日志配置与 appender；没有新增/替换 transformer，没有触碰相位、字节、类定义 |
| 日志真的出来了 | 本轮 `MIXINLOG` 行 9 条（每份捕获字节的 sha256 仍由 `sha256sum` 在文件级独立计算，见 34 号的阶段表），含 `MixinServiceLaunchWrapper - Scanning file:…/fixtures.jar for mixin tweaker`、`Mixin environment was unable to detect the current side…` |
| 额外开关 | 未使用 `-Dmixin.debug.*`（provider 已足够） |
| 字节取证口径 | 与 34 号一致：磁盘 / 缓存 / JVM 持有三种来源分开记 sha256；本批未改这条口径 |

## 2. Mixin 日志原文（失败原因行）

```
MIXINLOG ERROR mixin - mxat.r41.mixins.json:AnonTargetMixin: Unsupported mixin,
  mxat.r41.mixins.json:AnonTargetMixin requires the following unsupported language features: [NESTING],
  these features require compatibility level JAVA_11
MIXINLOG WARN  mixin - Mixin environment was unable to detect the current side, sided mixins will not be applied
MIXINLOG DEBUG MixinServiceLaunchWrapper - Transformer delegation list created with 0 entries
```

第一条就是根因：**mixin 被判定为 "Unsupported mixin" 而整条跳过**，理由是需要 `[NESTING]` 语言特性（匿名类在
mixin 体内 ⇒ Mixin 必须生成/嵌套合成类），而配置声明的兼容级别是 `JAVA_8`。

## 3. 三类原因判定

| 原因 | 判定 | 依据 |
|:--|:--|:--|
| **① 整个 mixin 没匹配**（target 名写法/包名） | **否证** | 目标类 `mxat.r41.app.AnonTarget` 确实被 Mixin 处理（stage 0 入口 sha256 `419e687a…` → 出口 sha256 `71d2fb77…`，产物带 `Mixin` 标记）；对照 1 的同一 `@Mixin` 写法**能织上** |
| **② 注入点描述符错** | **否证** | 同一 `@Inject(method="poke", at=@At("HEAD"))` 在对照 1 上织入成功（`handler$zzb001$r41$poke` 出现在方法表、`poke()` 返回 `hook-plain`） |
| **③ 只在匿名类场景失败** | **作用面成立，但不是注入器原因** | 对照 1（无匿名类）绿、对照 2（handler 体是匿名类）红；Mixin 的失败行明确指向 `[NESTING]` 所需的兼容级别，而这条是**配置**层面 |
| **其它（配置层）** | **成立（唯一归因）** | `Unsupported mixin … requires … [NESTING] … JAVA_11` —— 配置 `compatibilityLevel=JAVA_8` 与该 mixin 的语言特性要求冲突 |

**载体自身的三个静默陷阱（逐条读数）**：

| 陷阱 | 判定 | 读数 |
|:--|:--|:--|
| ① 配置缺 `minVersion` ⇒ 整份配置被拒 | **已排除** | `mxat.r41.mixins.json` 含 `"minVersion": "0.8"`；配置被正常解析（日志逐条点名 `mxat.r41.mixins.json:AnonTargetMixin`，拒绝理由不是配置级） |
| ② `addConfiguration` 对默认环境无效 | **已排除** | 日志里的失败行直接带出配置名与 mixin 类名，说明这份配置**确实被读进**了默认环境；`control1` 也因此织上 |
| ③ 目标类落在 mixin 包内 ⇒ `IllegalClassLoadError` | **已排除** | 夹具已分账：mixin 在 `mxat.r41.mixin`，目标在 `mxat.r41.app`；本轮日志无 `IllegalClassLoadError`（R41B 曾因同包命中过它） |

**与 R41D 读数的衔接**（本批要求的"两种形态"区分）：R41D 的 stage 0 出口 sha256 `71d2fb77…` ≠ 入参 sha256 `419e687a…`（+174 B），
说明这**不是**"字节没变"的静默失败形态；但方法表与 `poke` 逐字未变，说明**变的是标记/属性而非注入语义**。
本批的日志把这两半接上了：Mixin 在被判 `Unsupported mixin` 时仍会产出该类（带标记），只是不注入 handler。

## 4. 对照 1 的织入成功读数（本批前提）

`run.sh --only injector`（修复配置后）：

```
OBS control1.request = mxat.r41.app.PlainTarget
OBS control1.poke    = hook-plain
OBS control1.methods = poke handler$zzb001$r41$poke
OBS control1.loader  = 65ae6ba4
```

对照 1 = **普通具名类 + 同一 `@Inject(method="poke", at=@At("HEAD"))`**，无任何匿名类。方法表出现第二个方法
（Mixin 注入的 handler 访问器）、`poke()` 返回值变成 `hook-plain` ⇒ **配置/service/相位/描述符全部正常**。

## 5. 归因与证据链

1. 对照 1 织上（§4）⇒ 排除"整个 mixin 不匹配"与"描述符错"；
2. 对照 2 不织上（`poke=target-body`，方法表只有 `poke`）⇒ 失败与匿名类相关；
3. Mixin 自己的 ERROR 行点名 `[NESTING]` 需要 `JAVA_11`，而配置写的是 `JAVA_8` ⇒ 直接原因；
4. 只改这一处配置后，对照 2 织上（§6）⇒ 因果闭合。

**归因**：载体配置错误（`compatibilityLevel` 过低），不是注入器内部缺陷，也不是产品缺陷。

## 6. 载体修复（修前红 / 修后绿）

| 阶段 | 改动 | 读数 |
|:--|:--|:--|
| 修前（红） | `mxat.r41.mixins.json`：`"compatibilityLevel": "JAVA_8"` | 该配置下目标类 stage 0 出口 sha256 仍为 `71d2fb77…`（无 handler）| `control2.poke = target-body`、`control2.methods = poke`、`synthetic.names = []`；Mixin ERROR：`requires … [NESTING] … JAVA_11` |
| 修后（绿） | 同一文件改成 `"compatibilityLevel": "JAVA_11"`（**只这一处**，其余不动） | 出口 sha256 变为含 handler 的字节（`hook-anon` 落地）| `control2.poke = hook-anon`、`control2.methods = poke handler$zza000$r41$poke`、`synthetic.names = [mxat.r41.app.AnonTarget$Anonymous$cd3300831634462d8f95a847b74e9069]` |

**这是载体修复，不是产品修改**：`core/src`、`plugin-mixin/src` 零 diff；没有手动 `defineClass`、没有伪造
`live`/`BLOCKED`/`GATE_REJECTED`、没有改任何拒绝判据。

同时登记两条相关的 Mixin 警告（不阻塞，但要知道）：`The requested compatibility level JAVA_11 is higher than the
level supported by the active subsystem 'LaunchWrapper' which supports JAVA_8. … instability may occur.`、
`Mixin environment was unable to detect the current side`。

## 7. 保留 R41C / R41D 历史（不覆盖）

- R41C（`33-risk41-bytecode-path.md`）的 `VERDICT INCONCLUSIVE` **保留**：它记录的是"当时没有合成类、没有闸门读数"，
  该读数在当时成立。
- R41D（`34-risk41-attribution.md`）的 `VERDICT ATTRIBUTED: A` **保留**：它正确指出"变化全部发生在 stage 0 内部、
  之后没人再改"，本批在**同一条边界上**把 stage 0 内部的原因填上（配置层），不改判它的边界结论。
- 本批**不宣布**风险 41 解锁：闸门可达性（`live != null`、`blockHost`、`BLOCKED`、`GATE_REJECTED`）是 R41F 的活。

## 8. 未覆盖与下一步

1. **闸门可达性读数**（`live != null` 分支、`blockHost`、`BLOCKED`、`GATE_REJECTED`、成对的正反对照）——本批未做，
   默认全量行仍 **exit 4** 并在输出里写明"属于 R41F"；
2. **`--only path` 现在 exit 4**：它的契约是"`poke=hook-anon` 且 `synthetic=[]`"才算前提不成立、否则要判读数矛盾；
   现在合成类已出现，该行按"读数与前提不一致"退出 4，**不**改判定语义强行变绿；
3. **LaunchWrapper 只支持 JAVA_8 兼容级** ⇒ 本平台读数的适用边界（外推 Fabric 前必须先解决兼容级），未覆盖；
4. Fabric / NeoForge / MC 版本、JBR 17、Windows 路径：未执行。

## 9. VERDICT

```
VERDICT ATTRIBUTED: other
```

（other = 载体配置错误：`compatibilityLevel` 低于 mixin 体所需语言特性级别。作用面与"③只在匿名类场景失败"一致，
但原因是配置层，不是注入器/`InjectionPoint` 内部缺陷。）
