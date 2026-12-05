# RISK-41 第四批：定义路径的逐阶段字节取证与归因

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批在 [`33-risk41-bytecode-path.md`](33-risk41-bytecode-path.md) 之上推进：33 号记录的是**链的入参**（`71d2fb77…`
> 只是定义路径上 transformer 收到的字节），本批把**每个阶段自己产出的字节落盘**，逐段独立算 sha256，并在
> **捕获到的那份文件上**做 `javap`。不重搭平台、不动 `LaunchClassLoader.findClass`、不改产品代码。

## 1. 固定平台与产物身份

| 项 | 值 |
|:--|:--|
| `launchwrapper-1.12.jar` | 32 999 B，sha256 `57f402b626d16cc2705bf2a37add7adbb074f0ca3b3102fa6e23aa303dae682f`（与 31/32/33 号同一份） |
| agent 产物 | `product.id=agent`、`stamp.git.dirty=false`、**无 `stamp.built.at`** |
| 插件产物 | `product.id=plugin-mixin`、`stamp.classes.count=24`、**无 `stamp.built.at`**；entries 摘要 `cf434e22…`（沿用 28 号的跨批指纹，本批未变） |
| 运行时 | JBR 21.0.8；目标类 class file major=65 |
| 字节留档 | `/tmp/r41b/stages/`（临时目录，**不入库**；只提交 sha256 与 javap 摘录） |
| 采集手段 | 把已注册的每个 transformer 就地包一层**委派记录器**（`Recorder`）：返回委托者的输出、原样不改字节，同时把入口/出口两份字节写盘（`r41d.dir` 指定目录） |

## 2. 逐阶段字节表

一次 `loader.loadClass("mxat.r41.app.AnonTarget")` 的完整链（`seq` 是全局调用序号，`stage` 是链上位置）：

| seq | stage | 类（点分 / 内部名） | 来源 | 长度 | sha256（独立计算） | 文件 |
|:--|:--|:--|:--|:--|:--|:--|
| — | — | `mxat.r41.app.AnonTarget` / `mxat/r41/app/AnonTarget` | **磁盘原始**（fixture jar 条目，未经任何 transformer） | 295 | `419e687ad89296038024852ea5034df8d5f3e325da5827e2691cd7574f8a3ba6` | 由探针直读 jar |
| — | — | 同上 | **loader 缓存**（`LaunchClassLoader.getClassBytes`） | 295 | `419e687ad89296038024852ea5034df8d5f3e325da5827e2691cd7574f8a3ba6` | 由探针直读（**与磁盘同 sha**） |
| 1 | 0 | 同上 | **stage 0 入口**（链首个 transformer 的入参） | 295 | `419e687ad89296038024852ea5034df8d5f3e325da5827e2691cd7574f8a3ba6` | `stage0-seq1-AnonTarget-in.class` |
| 1 | 0 | 同上 | **stage 0 出口**（Mixin `Proxy` 输出） | 469 | `71d2fb77d0e05e3982fb4596`（完整值见落盘文件） | `stage0-seq1-AnonTarget-out.class` |
| 4 | 1 | 同上 | **stage 1 入口**（= stage 0 出口） | 469 | `71d2fb77d0e05e3982fb4596` | `stage1-seq4-AnonTarget-in.class` |
| 4 | 1 | 同上 | **stage 1 出口**（第二个 Mixin `Proxy` 输出） | 469 | `71d2fb77d0e05e3982fb4596`（**与入口相同**） | `stage1-seq4-AnonTarget-out.class` |
| 2 / 3 | 0 / 1 | `mxat.r41.mixin.AnonTargetMixin` | mixin 类本身（Mixin 自己的读取） | 1187 | `85cde2680cde7f8626986712…`（入=出） | `stage0-seq2-AnonTargetMixin-*.class`、`stage1-seq3-…` |

**三点必须写明的口径**：

1. **stage 1 的入口与出口是同一次链传递的两份**（`stage1-seq4-…-in` 与 `-out` 是同一个 seq 的两侧），不是"两个来源各读一次"；
2. 磁盘字节与缓存字节**恰好相同**（两个 `419e687a…`），因此"缓存被前序 transformer 污染"这一情形在本轮**没有发生**；
3. **`jvm.held.sha256 = absent`**（生产台账 `MixinClassBaseline.appliedOf` 没有该类的记录）——所以本批**没有**"JVM 持有的字节"这一来源可比。

## 3. 各阶段 `javap` 摘录（都在捕获文件上执行）

命令（工作目录 `/tmp/r41b/stages/`）：

```bash
sha256sum stage0-seq1-AnonTarget-in.class stage0-seq1-AnonTarget-out.class stage1-seq4-AnonTarget-out.class
javap -p -c stage0-seq1-AnonTarget-in.class      # 入参（295 B）
javap -p -c stage1-seq4-AnonTarget-out.class     # 定义路径最终产物（469 B）
javap -p -v stage0-seq1-AnonTarget-out.class     # 常量池/属性
```

**入参（295 B，`419e687a…`）与最终产物（469 B，`71d2fb77…`）的方法表逐字相同**：

```
public class mxat.r41.app.AnonTarget {
  public mxat.r41.app.AnonTarget();
     0: aload_0
     1: invokespecial #10                 // Method java/lang/Object."<init>":()V
     4: return

  public java.lang.String poke();
     0: ldc           #14                 // String target-body
     2: areturn
}
```

- **方法数 = 2**（构造器 + `poke`），**没有 handler 方法**（Mixin 的 `r41$poke` 不存在）；
- `poke()` 里**没有调用点**（只有 `ldc "target-body"; areturn`），即没有任何 `@Inject` 落地痕迹；
- `javap -p` 在两份上的 diff 为**空**，所以 174 B 的增量不是字段/方法，而是**属性/常量池**层面的变化；
- 在 `stage0-seq1-AnonTarget-out.class` 的字符串表里能看到 `Mixin` 标记（`*S Mixin`），**看不到**任何生成类名、`hook-anon` 或 handler 名。

## 4. A / B / C 三假设逐条判定

| 假设 | 判定 | 阶段字节依据 |
|:--|:--|:--|
| **A. 织入不完整** | **成立** | stage 0 出口（`71d2fb77…`）比入口（`419e687a…`）多出 174 B 且带 `Mixin` 标记 ⇒ Mixin **确实处理了这个类**；但同一份产物里**方法表没有变化、`poke` 里没有调用点** ⇒ 预期织入（handler + 调用点）**没有形成** |
| **B. 织到了别的类** | **否证（就本批能观测的范围）** | ①链实际处理的目标只有 `mxat.r41.app.AnonTarget`（seq1/seq4，dotted 与 internal 两种写法都是它）；②`getAllLoadedClasses()` 里**没有**任何 `mxat.r41.app.AnonTarget$*`（`synthetic.names = []`）；③产物字节里没有任何生成类名可提取 |
| **C. 被后续 transformer 撤掉** | **否证** | stage 1 的入口 sha256 与出口 sha256 **完全相同**（`71d2fb77…`）⇒ stage 1 之后没有发生任何字节变化；链上只有 2 个 transformer，stage 1 是最后一个 |

**边界（本批要求的"此处之后变了、此处之前没变"）**：

| 边界 | 入口 sha256 | 出口 sha256 | 判定 |
|:--|:--|:--|:--|
| **stage 0（Mixin `Proxy`）** | `419e687a…`（295 B） | `71d2fb77…`（469 B） | **字节变了，但变化不是预期的织入**（无 handler、无调用点） |
| stage 1（第二个 `Proxy`） | `71d2fb77…` | `71d2fb77…` | 未变 |

⇒ 归因落在 **stage 0 内部**：Mixin 处理了目标类却**没有把 handler 注入进去**；stage 0 之后没有任何阶段再改字节。

## 5. 独立 Oracle

| # | Oracle | 读的是什么 | 本批读数 | 失败时的表现 |
|:--|:--|:--|:--|:--|
| ① | 逐阶段文件 sha256（`sha256sum`，文件级） | 落盘的那两份字节文件本身 | `419e687a…` / `71d2fb77…` / `71d2fb77…` | 文件缺失时 `sha256sum` 报错，脚本非零退出 |
| ② | `javap -p -c` on captured bytes | 方法表与方法字节码 | 2 个方法、`poke` 无调用点 | javap 解析失败会打印错误而非静默 |
| ③ | Mixin 生成类名称（`getAllLoadedClasses` + 产物常量池） | 是否真有合成类 | **无**（`synthetic.names=[]`，常量池无生成类名） | 若类名来自缓存而未定义，本 Oracle 会给出 `[]`——这与"注册≠已定义"一致 |
| ④ | 定义者 identity：`LaunchClassLoader@48cf768c`（`System.identityHashCode`）+ `copies=1` | 谁定义的、有几份 | 平台 loader，单一副本 | 若父子委派抢走，会读到 app loader 的 identity（33 号踩过同类坑） |
| ⑤ | 运行时行为 `poke()` | 业务终局 | **`target-body`**（期望 `hook-anon`） | 若抛异常会直接暴露注入失败；这里没有异常，只是原样返回 |

五个 Oracle 互不共用内部状态：①读文件、②读 class 结构、③读 JVM 类表与常量池、④读 loader identity、⑤读业务返回值。

## 6. 归因结论

**① Mixin 配置/`InjectionPoint` 没有形成预期织入（A）**，证据链：

1. 配置已注册（33 号的 `platform.configs.added=[mxat.r41.mixins.json]`）；
2. 目标类**确实被 Mixin 处理过**：`419e687a…` → `71d2fb77…`，且产物带 `Mixin` 标记；
3. 但产物方法表与原始**逐字相同**（无 handler、无调用点）⇒ 处理 ≠ 注入；
4. stage 1 前后 sha256 相同 ⇒ 不是"被后续 transformer 撤掉"；
5. 没有任何其他类被处理（链上只有目标类与 mixin 类）⇒ 不是"织到别的类"。

**未定的一层（如实标注）**：stage 0 内部**具体哪一步**没有把 handler 注入（`@Mixin` target 匹配 / `@Inject(method="poke")` 描述符解析 / 注入器失败被吞）本批**没有取到**——Mixin 的日志走 Log4j2 且本环境无有效 provider，无法给出可读的注入器日志。这属于 §8 的下一步，不影响"归因落在 stage 0、且属于 A 类"这一结论。

## 7. 产品缺陷红基线（本批不修）

本批无法判定这是产品缺陷还是**载体构造问题**：Mixin 在 stage 0 处理了类却没有注入，既可能是载体（我这份最小平台的配置/相位）问题，也可能是 Mixin 0.8.5 在该相位下的行为。

- **红基线读数**（可直接复现）：`run.sh --only path` → `poke=target-body`、`synthetic=[]`、`chain.entered=true`、
  `stage0 out=71d2fb77…`（469 B，无 handler）、`stage1 in==out`、`stage0 in=419e687a…`（295 B）。
- **最小生产修复建议**：无。本批证据指向**载体侧**（Mixin 未注入），未触及 `remold` 的任何判定；在确认 stage 0 内部原因
  之前**不建议**改产品代码。

## 8. 剩余阻塞与下一步

1. **进入 stage 0 内部**：让 Mixin 的日志可见（给 log4j2 一个 console appender，或在 `-Dmixin.debug.verbose=true`
   下把 Log4j2 输出接到了 System.out），读到 `InjectionPoint` 解析结果与 `@Mixin` 匹配判定；
2. **核对 `@Mixin` target 两种写法**：配置 `package=mxat.r41.mixin`、mixin 类 `@Mixin(AnonTarget.class)`，
   目标 dotted = `mxat.r41.app.AnonTarget`、internal = `mxat/r41/app/AnonTarget`——两种写法在链上都被 Mixin 看到过，
   但注入仍未形成，需从 Mixin 侧确认匹配结果；
3. **对照一个"已知能织上"的最小案例**（例如把 handler 改成 `@Overwrite` 或非匿名体），用来区分"整个 mixin 没匹配"与
   "只在匿名类场景失败"；
4. 只有在上面三步之后，才能判定是否需要在产品侧建红基线。

## 9. VERDICT

```
VERDICT ATTRIBUTED: A
```

（A = 候选①：Mixin 配置/`InjectionPoint` 没有形成预期织入；边界见 §4 的 stage 0 行。stage 0 内部的具体失败步骤仍是
§8 的第 1~3 步，未取到。）

## 10. 未覆盖

- **stage 0 内部的注入器日志**（Mixin `InjectionPoint` 解析结果）——本批没有可读日志。
- **最终 `defineClass` 的确切入参**：本批捕获到的是 **`runTransformers` 的返回值**（stage 1 出口，链上最后一个
  transformer 的输出，字节码上它被原样交给 `defineClass`）；**没有**独立手段读回 JVM 内持有的那份字节
  （`MixinClassBaseline` 无记录、`jvm.held.sha256=absent`），故这一条按 BRIEF 记为"未取到确切入参"，
  结论中不把它当作已验证的最终字节以外的证据使用。
- Fabric / NeoForge / 任意 MC 版本：未执行，未外推。
- JBR 17、Windows 路径：未覆盖。
