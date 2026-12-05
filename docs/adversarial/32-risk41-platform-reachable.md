# RISK-41 第二批：把合成内部类闸门放到真实平台上（可达到性）

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批目标不是"把 NOT_CONSTRUCTED 清零"，而是**第一次真实进入此前不可达的生产分支，并证明它由平台加载的类触发**。
> 结论：平台起来了（组件全真，逐项可复核），**但装载路径仍未把编织后的类定义进 JVM**，因此 `live` 依然不存在——
> 按 BRIEF 的规定，这一条如实记为 `INCONCLUSIVE`（载体退出码 **4**），没有降级成 A/A' 之类的 shim 结论。

## 1. 平台搭建（组件、版本、来源、是否联网）

| 组件 | 版本 / 来源 | sha256 | 备注 |
|:--|:--|:--|:--|
| `launchwrapper` | 1.12，`https://libraries.minecraft.net/net/minecraft/launchwrapper/1.12/launchwrapper-1.12.jar` | `57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f` | **本批联网取得**，HTTP 200，32 999 B；下载到 `${R41B_DIR:-/tmp/r41b}`，**不入库** |
| `sponge-mixin` | 0.8.5，Gradle 缓存（`plugin-mixin` 编译所用的同一 artifact） | `9d1c0c3a…`（缓存路径可复核） | 未新下载 |
| ASM | 9.11（`asm`, `asm-tree`, `asm-commons`, `asm-util`, `asm-analysis`） | 缓存 | 未新下载 |
| jopt-simple | 5.0.4 | 缓存 | `Launch` 的参数解析依赖 |
| guava | 32.0.1-jre | 缓存 | Mixin 内部依赖 |
| gson | 2.11.0 | 缓存 | Mixin 解析 mixin 配置 |
| log4j-api / log4j-core | 2.26.1 | 缓存 | LaunchWrapper 服务的日志适配器 |
| 运行时 | JBR **21.0.8**（`/opt/idea/jbr`） | — | JBR 17 未覆盖，未用 21 冒充 17 |

**真实性的读数**（`tests/adversarial/risk41/run.sh --only platform`，本轮实测）：

```
OBS platform.loader = net.minecraft.launchwrapper.LaunchClassLoader
OBS platform.service = org.spongepowered.asm.service.mojang.MixinServiceLaunchWrapper
OBS platform.transformers = [org.spongepowered.asm.mixin.transformer.Proxy@c7045b9, …Proxy@f99f5e0]
OBS platform.transformer.active = true
OBS platform.phase = DEFAULT
OBS platform.proxies.activated = 2
OBS platform.configs.discovered = []
OBS platform.configs.added = [mxat.r41.mixins.json]
```

Mixin 自己的横幅也把它当成真平台：`Service Name : LaunchWrapper`、`Logger Adapter Type : Log4j2 (via LaunchWrapper)`。

**载体替平台做的两件事**（如实登记，二者都不改变字节、不改变判定）：

1. `MixinEnvironment` 的相位在服务看来初始就是 `DEFAULT`（服务从命令行推导），因此真实 launch 那次"相位推进"不会发生；
   载体显式调用 `gotoPhase(DEFAULT)`（反射）并把 loader 上两个 `Proxy` 标记为 active（`transformer` 静态字段指向
   `getActiveTransformer()`）。这是真实 launch 完成后由平台完成的同一步。
2. 服务的容器扫描 `getClassPath()` = `Launch.classLoader.getSources()`，因此 `MixinConfigs` 清单与
   `mxat.r41.mixins.json` 必须落在**平台容器**里；本批实测发现服务那次自动发现返回空
   （`platform.configs.discovered = []`），于是载体用 Mixin 的公开 API `addConfiguration("mxat.r41.mixins.json")`
   注册**同一个资源**，并把这个差异原样打印出来。
3. 夹具类**只**进平台容器（`mxat.r41.app` / `mxat.r41.mixin` 编译到 fixture jar，不在应用 classpath 上），
   探针类只在应用 classpath——否则父子委派会让目标类由系统加载器定义，读数就变成假平台。

## 2. R1–R8 读数

| # | 读数 | 本轮结果 | 说明 |
|:--|:--|:--|:--|
| R7 | 业务终局 `poke()` | **`target-body`**（期望 `hook-anon`） | **未织入**：目标类在平台 loader 里是原样的 |
| R7' | 目标的定义者 | `LaunchClassLoader@48cf768c`，`copies=1`，方法表 = `poke` | 确认类由平台定义，且确实没有 Mixin 的 handler 方法 |
| R8 | 生成的合成内部类名 | `[]` | 没有生成物 ⇒ 下面 R1–R6 没有主体 |
| diag | 直接把目标字节喂给 transformer | `in=295 out=469 changed=true`（点分名与内部名两条都成立） | **transformer 与配置本身是好的**：配置已注册、织入可用 |
| R1 | 两条独立链的同一性 | **INCONCLUSIVE** | 没有合成类可比较 |
| R2 | 定义 loader（rank 2、非抛式） | **INCONCLUSIVE** | 同上；平台 loader 身份本身已有读数（见 §1） |
| R3 | 加载来源与容器条目 sha | **INCONCLUSIVE** | 同上 |
| R4 | 注册表 `findSyntheticClass` | **INCONCLUSIVE** | 同上 |
| R5 | 生产 `notLoaded` / `redefined` | **INCONCLUSIVE** | 同上 |
| R6 | **`live != null` 分支执行** | **INCONCLUSIVE** | 没有 `live{raw=…}` 行；这不是"发生了但无痕"，而是主体不存在 |

**R6 的反向对照已具备**：旧载体（裸 JVM）跑同一段生产代码时 `isBlocked=false`、`GATE_REJECTED=0`、
`notLoaded` 命中 —— 两组读数并列就是"分支不可达"与"分支可达"的分界；本批**没有**跨到后面那一侧。

## 3. 三个反例

| 反例 | 状态 | 读数 |
|:--|:--|:--|
| (a) 同名不同 loader 的副本 | 载体已构造（`decoy.jar` 里一份 `mxat/r41/app/AnonTarget$1.class` 由系统加载器定义），**未产生有效读数** | 主体缺失时 `pickNamed` 比较没有对象，故不登记为通过 |
| (b) 类未加载 | 见 `--only counter-b`：`notLoaded` 命中、无 `live{…}` | 这一行在**裸 JVM**下本来就是常态，本批不拿它当平台证据 |
| (c) 平台已注册但 JVM 未定义 | **正是本批当前的状态**：配置已注册（`configs.added=[…]`），transformer 可织入（`changed=true`），但 JVM 里没有生成物（`generated=[]`） | 它把"注册 ≠ 已定义"这条判据照得很清楚，也是旧载体 `GATE_REJECTED=0` 的成因 |

## 4. 结论分级

| 分级 | 内容 |
|:--|:--|
| **平台真实（已证）** | 真实 `LaunchClassLoader`、真实 `MixinServiceLaunchWrapper`（Mixin 自选）、真实 `MixinTweaker`、真实 `IMixinTransformer`；两个 `Proxy` 注册在 loader 上；配置注册后 transformer 能把目标字节织成 469 B（295→469） |
| **通道可用但非平台证据** | `--only platform` 的组件读数、`diag.transform` 的织入读数：证明"这套 Mixin+配置在这份 classpath 上能织"，**不**证明"平台定义过合成类" |
| **INCONCLUSIVE** | R1–R6、R8 全部，以及反例 (a)；根因见 §5 |

## 5. 与风险 41 的关系（只说不解锁什么）

- **解锁了**：一个可重复、可复核的**最小真平台**（组件与版本见 §1），以及"Mixin 配置 + transformer 在该平台上确实织入"
  这条此前只能靠字节码推断的事实。
- **没解锁**：`live != null` 分支仍然**没有**被执行过。因此风险 41 的 `BLOCKED` 面（`blockHost` 的唯一写入路径）
  依旧不可达，M2/M5/M6/M7 与 C2/C3/C8 的状态**一个都没有变**，本批不宣称它们完成。
- **未证的一步**（下一步该测什么）：把目标类的定义真正走到 `LaunchClassLoader.runTransformers`。
  已排除的解释与读数：配置未注册（`configs.discovered=[]` 但 `added=[…]` 生效、`diag.transform changed=true`）；
  类由非平台 loader 定义（`classLoaderIsPlatform=true`、`copies=1`）；目标被提前加载（早期读数因
  `ClassLoader.findLoadedClass` 在 21+ 反射不可达而**不可信**，已改成 `getAllLoadedClasses` 过滤，值仍为 `null`）。
  剩下最可能的落点是 `LaunchClassLoader.findClass` 在 `getClassBytes` 取不到字节时回退到
  `URLClassLoader.findClass`（原样定义，不跑 transformer）——这需要在 1.12 的该类里加一次字节读取打点来确认。

## 6. 未覆盖

- **Fabric / NeoForge / 任意 MC 版本**：本批是 LaunchWrapper（MC ≤1.12 时代）平台，读数**不得**外推。
- **JBR 17**：未覆盖；本批全部在 21.0.8 上跑。
- **Windows 路径**：载体只用 POSIX 路径与 `/tmp`。
- **`live != null` 分支、`BLOCKED`、`blockHost`**：一条都没读到（§2）。
- **联网**：仅 `launchwrapper-1.12.jar` 一次下载（sha256 已校验）；其余依赖全部来自本机 Gradle 缓存。

## 7. 复现

```bash
./gradlew :core:shadowJar :plugin-mixin:jar        # 载体自己也会建
./tests/adversarial/risk41/run.sh                  # 全套；当前退出码 4 + INCONCLUSIVE
./tests/adversarial/risk41/run.sh --only platform   # 只读平台组件
./tests/adversarial/risk41/run.sh --only counter-c  # "注册但未定义"的反例
# 读数落在 ${R41B_DIR:-/tmp/r41b}/probe.log
```

退出码语义：`0` 前提成立且读数全对 · `4` 前提不成立（`INCONCLUSIVE…`，本批即是） · `1` 读数与前提矛盾。
