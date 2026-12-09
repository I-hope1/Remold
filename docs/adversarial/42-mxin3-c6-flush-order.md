# MX-INV3 · C6 · 三目标一次 flush 的顺序 Oracle

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批目标：一次 flush、三个真实 host，用**两条独立来源**（DECLARED / OBSERVED）验证 C6 的顺序。
> 结果：**夹具未建成**，四场景与两条变异**未执行**。下面只登记已经取到的静态读数和已经核实的构造要件，
> 不含任何伪造读数。

`VERDICT INCONCLUSIVE`

## 1. 夹具形态（设计，未建成）与三 host

目标形态：真 agent + 独立子 JVM + 真实 Mixin 平台会话（三 host A/B/C，各由自己的 mixin 织入）。

| 要件 | 是否已具备 | 依据 |
|:--|:--|:--|
| 真实平台会话（`LaunchClassLoader` + `MixinServiceLaunchWrapper` + `MixinTweaker`，能真实织入） | **有** | `tests/adversarial/risk41/` 的 `PlatformProbe` 已跑通（R41E 起：`poke=hook-anon`、合成类被平台定义） |
| 产品入队入口（把目标写进 `PENDING`） | **有** | `public static boolean handleIfMixin(String dotClassName, byte[] newMixinBytes)` 实测存在（载体读数 `product.enqueueEntry.handleIfMixin=1`） |
| redefine 顺序的观测手段 | **有（标准 API）** | 注册 `ClassFileTransformer`，`redefineClasses` 会触发 `ClassFileLoadHook`，回调里 `classBeingRedefined != null` ⇒ 按回调先后记录类名 |
| **三 host 一次 flush 的驱动** | **没有** | 本树无任何载体会在一次 flush 里放 ≥3 个目标（`carrier.multiTargetFlush=none`） |

即：**四块要件里三块已确认存在，缺的是把它们组装成夹具那一步**——需要三 host 的 mixin 配置、三份 mixin 字节、
`handleIfMixin` 的调用序列，以及在 flush 完成前等待/超时的同步。

## 2. DECLARED 的独立来源（设计）

`DECLARED` 在**触发之前**由夹具生成：写死常量（如 `String[] DECLARED = {"c6.a.HostA", "c6.b.HostB", "c6.c.HostC"}`），
**不读 `PENDING`**、**不从 redefine 日志反推**。四个场景各自换这个常量的内容/顺序，而不是换读取方式。

## 3. OBSERVED 的采集方式（设计）

`OBSERVED` 取**运行时真实 `redefineClasses` 的执行轨迹**：注册一个 `ClassFileTransformer`，在
`ClassFileLoadHook` 回调中把 `classBeingRedefined.getName()` 按到达先后追加到轨迹列表；**每个目标按身份记录**（类名 + `Class` identity），不只记数量。

> **本批要求的声明（照抄进报告）**：**OBSERVED 反映的是 flush 快照的实际执行顺序，不把它冒充为「直接读取到的 `PENDING` 内部顺序」。**
> 二者在源码上是同一个顺序（`batch = new ArrayList<>(PENDING)`，`for (String name : batch)`），但采集通道不同：
> 前者来自 JVMTI 回调，后者来自读私有集合。**本批不读私有集合**，因此 OBSERVED 不构成对被测对象的自证。

## 4. 四场景读数表

**全部未执行**（夹具未建成）。表格留空待填，不预填任何"预期通过"。

| 场景 | DECLARED | OBSERVED | 一致? | 备注 |
|:--|:--|:--|:--|:--|
| 1 正向 | `A,B,C` | 未取 | — | 未执行 |
| 2 反向 | `C,B,A` | 未取 | — | 未执行 |
| 3 中间 | `B,A,C` | 未取 | — | 未执行 |
| 4 重复触发 | `A,B,A,C`（A 触发两次） | 未取 | — | 未执行；需验证 A 只出现一次且位置取首次 |

## 5. 变异

**两条变异均未执行**，因此本批**没有任何 `MUTATION` 行**——不写未发生的击杀。
计划（位置已具体到文件与语义）：

| 变异 | 位置与改法 | 预期失败行（独立归因） |
|:--|:--|:--|
| **M1** | `plugin-mixin/src/remold/mixin/MixinHotSwap.java:74`：`new LinkedHashSet<>()` → `new HashSet<>()` | 顺序断言：`OBSERVED=[C,A,B] DECLARED=[A,B,C]`（**顺序错**）。⚠️ 若 A/B/C 的 hash 顺序恰好与声明顺序一致 ⇒ **必须报 `SURVIVED`/`EQUIVALENT` 并说明**，不得报 KILLED；稳妥做法是让夹具的类名 hash 顺序与声明顺序不同（如 `c6.a`/`c6.z`/`c6.m`） |
| **M2** | `:602`-一带 `for (String name : batch)` → 反向迭代（`new ArrayList<>(batch)` 后 `Collections.reverse`） | 顺序断言：`OBSERVED=[C,B,A] DECLARED=[A,B,C]`（**顺序错**，与 M1 同一断言但**归因不同**：M1 是入队容器失序、M2 是快照迭代反向） |

两条变异跑完必须按**原字节**恢复（`git diff` 为空作为证据）。

## 6. 产物与 stamp

| 项 | 读数 |
|:--|:--|
| 基线 | `feat/mxin3-c6` @ `8dabe40` |
| 构建 | 本批**未重新构建** `:core:shadowJar` / `:plugin-mixin:jar`（夹具未建成，没有跑探针），故本批**不登记** stamp、加载来源与 class entry SHA——登记了也是上一批的产物，属跨轮次拼接，纪律禁止 |
| 运行时 | JBR 21.0.8（沿用） |

## 7. VERDICT

```
VERDICT INCONCLUSIVE
```

缺的是夹具组装（三 host + 一次 flush + 轨迹观测），**不是机制不支持**，也**不是找错路径**：
入队入口 `handleIfMixin`、快照迭代关系、`ClassFileTransformer` 观测通道三项均已在 §1 实测确认。

## 8. 未覆盖

- 四场景、反向对照、M1/M2 变异、`MUTATION` 行：**全部未执行**。
- 三 host 夹具本体（mixin 配置 ×3、mixin 字节 ×3、`handleIfMixin` 序列、flush 同步/超时）：未写。
- 产物 stamp / 实际加载来源 / class entry SHA：本批未跑探针，故未登记（避免跨轮次拼接）。
- 未触碰 C7、M7、风险 41、Fabric；产品代码零改动。
