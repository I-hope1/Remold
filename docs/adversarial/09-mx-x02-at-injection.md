# MX-X02 实测记录 · `@At` 注入点变更（RETURN → HEAD）

> **文档类型**：实测记录（只登记读数与口径；实现状态以 [`docs/status.md`](../status.md) 为准，残余面见风险 40）

载体：[`tests/adversarial/mixin-at`](../../tests/adversarial/mixin-at/README.md)（`run.sh --strict` + `mutation-check.sh`）。
本轮**未修改** `core/`、`plugin-mixin/`、`tests/build.gradle` 与任何既有 mixin 断言。

## 1. 公共前提：真实 Mixin 在离线环境里起不来

`@At` 由 Mixin 自己的 `MixinTransformer` 解析。凡是手写 ASM 完成"注入"的载体（例如
`MixinCompatibilityTest.weaveMixinInjectHook`）**从不读注解**，对 `HEAD` / `RETURN` / 乱写的值会给出一致结果，
因此无法承载"注入点是否改变"这个问题。

`mixin-0.8.5.jar` 只提供两个 `IMixinService` 实现，且都依赖各自的启动平台：

| 服务 | 实测结果 |
|:--|:--|
| `MixinServiceLaunchWrapper` | `ServiceConfigurationError: Unable to get public no-arg constructor`（要 LaunchWrapper） |
| `MixinServiceModLauncher` | 要 ModLauncher |

于是普通 JVM 里 `MixinBootstrap.init()` 抛 `ServiceNotAvailableError: No mixin host service is available.
Services:  and 2 other invalid services.`——没有服务 → 没有 `MixinTransformer` → **没有 `@At` 解析器**。
**结论：离线解析 `@At` 必须自建 `MixinService` shim。这是整条 Mixin 线的公共前提，比任何单行读数都重要。**

## 2. shim 的完整清单（每条都是被具名失败逼出来的）

`src/mxat/TestMixinService.java` 继承 `MixinServiceAbstract`，通过 `b/probe/META-INF/services/
org.spongepowered.asm.service.IMixinService` 注册（只挂在该行子 JVM 的 classpath 上，仓库其它部分看不到）。

**8 个抽象成员**：`getName()`、`isValid()`、`getClassProvider()`、`getBytecodeProvider()`、
`getTransformerProvider()`、`getClassTracker()`、`getAuditTrail()`、`getPlatformAgents()`。

**3 个清单外但必需**：

| 缺什么 | 症状 | 补什么 |
|:--|:--|:--|
| `getPrimaryContainer()` 返回非 null | `MixinPlatformManager.addNestedContainers` 无 null 检查即解引用：`Cannot invoke IContainerHandle.getNestedContainers() because "handle" is null` | 返回 stub `TestContainerHandle` |
| `IGlobalPropertyService` 的独立注册 | `ServiceNotAvailableError: No mixin global property service is available` | `TestGlobalPropertyService` + 它自己的 services 文件；`IPropertyKey` 是**裸标记接口**（没有 `getName()`），键只能靠自身类型的 `instanceof` 识别 |
| `asm-commons` 上 classpath | `NoClassDefFoundError: org/objectweb/asm/commons/ClassRemapper`，抛点在 `DefaultExtensions.create`（即 `MixinTransformer.<init>` 内部） | `run.sh` 与其它 ASM jar 一起解析 `asm-commons-9*.jar` |

`MixinTransformer` 是包私有且构造器包私有，载体 `new` 不了：反射创建后用**public** 的
`MixinEnvironment.setActiveTransformer(...)` 装入——与启动平台做的事一致。`-Dmxat.mixinConsoleLog=true` 把 Mixin
默认的静默 logger 换成 `LoggerAdapterConsole`；不开它，被拒的配置一声不响（见下节）。

## 3. 三个静默陷阱（默认全部无声，全部实测踩过）

| 陷阱 | 症状 | 处置 |
|:--|:--|:--|
| config 没有 `minVersion` | Mixin 只写一行 ERROR 就**整份拒绝配置**，之后每次织入都原样返回输入字节 | `"minVersion": "0.8"` |
| `addConfiguration` 加在 **default** 环境 | 真正被选中的待处理列表仍为空：`Preparing mixins for MixinEnvironment[PREINIT]`，配置未被选中，mixin 未应用 | 加到 `MixinEnvironment.getCurrentEnvironment()`（bootstrap 后是 PREINIT） |
| target 落在声明的 mixin 包内 | `IllegalClassLoadError: mxat.Target is in a defined mixin package mxat.* owned by mxat.mixins.json and cannot be referenced directly` | target 放 `mxat.app`，mixin 与 `"package"` 放 `mxat.mixin` |

另有两个环境性约束：class 文件版本高于 Mixin 上限（`Class version 65 ... JAVA_13 supports class version 57`）→
夹具用 `--release 13`、配置声明 `JAVA_13`；无 side 探测只产生 warning（`sided mixins will not be applied`），
本夹具非 sided 故无害。

## 4. 主场景读数

热更换路走**生产入口**：`remold.mixin.MixinReWeaver.reweave("mxat.app.Target", 新字节)` → 结果交给
`Instrumentation.redefineClasses`（与 `MixinHotSwap` 同形）。换 mixin 的顺序是：改写服务资源根下的 mixin class 文件 →
`IMixinTransformer.reload("mxat.mixin.TargetMixin", node)` 刷新 Mixin 已解析副本 → 重新织入 → 重定义 target。

Oracle 是 target 自己的 trace：target 追加 `enter`/`body`/`exit`，处理器追加 `handler@<位置>`。
**不使用重织入器的任何计数器或日志。**

| 阶段 | trace | handler 次数 | 方法体值 |
|:--|:--|:--|:--|
| v1（`@At("RETURN")`） | `enter;body;exit;handler@RETURN;` | 每调用 1 次 | `v1` |
| v2（`@At("HEAD")`） | `handler@HEAD;enter;body;exit;` | 每调用 1 次 | `v1`（未变） |

即：**位置变了、次数仍是 1、`handler@RETURN` 消失、方法体值未变**——把"注入点变化"与"方法体变化"分开。

## 5. 四组对照

| 行 | 声明 | 断言 |
|:--|:--|:--|
| `host-service` | green | 活服务是 shim、自报 valid、Mixin 自己的 transformer 已装入 |
| `at-changed-body-same` | green | 主场景（见 §4） |
| `body-changed-at-same` | green | 只改方法体（`v1`→`v2`）、`@At` 不变：值变、位置仍 `RETURN` |
| `no-hotswap` | green | 不换 mixin：trace 不可能变，仍为 `RETURN`，证明主场景有可移动的基线 |
| `no-mixin-control` | green | 不给配置：handler 次数 `0`，target 仍跑自己的方法体（`0` 与"从未织入"可区分） |

## 6. 变异

| 变异 | 期望 | 实测 |
|:--|:--|:--|
| M1 跳过 `IMixinTransformer.reload`（Mixin 保留缓存 v1） | 第二次织入仍注在 `RETURN` | 行 RED，exit 1 |
| M2 跳过第二次 `redefineClasses`（织出的字节被丢弃） | 已加载类仍是 v1 注入 | 行 RED，exit 1 |
| 对照（未改树） | 绿 | 绿 |

**killed 2/2**。两个变异都打在**载体自己的判据**上，不动 `core/` 与 `plugin-mixin/`：生产路径是被测对象，削弱它
只能证明"载体看不见"，不能证明"产品坏了"。

## 7. 缺口（测试基础设施边界，不是产品缺陷）

详见 [`docs/status.md`](../status.md) 风险 40：

- 只覆盖**单点** `@At` 变更（`RETURN`→`HEAD`）、非 sided、无 refmap、`defaultRequire: 1`；
  `@At(value="INVOKE", target=…)`、`@At("TAIL")`、多 handler、混淆映射未覆盖。
- 未走 debounce/trigger 层（`MixinHotSwap.flushPendingTargets`）与 agent 侧补丁流水线，热更是直接
  `reweave` + `reload` + `redefineClasses`。
- 该环境下 sided mixin 会被静默跳过（只有 warning），因此带 `@Side` 的 mixin 不在覆盖范围。
