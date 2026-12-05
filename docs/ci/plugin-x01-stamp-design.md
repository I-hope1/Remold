# PLUGIN-X01 · 插件产物身份验证链设计（只设计，不实施）

> **文档类型**：设计规格。机制状态以 [`docs/status.md`](../status.md) 为准，实测读数引用
> [`plugin-x01-artifact-identity.md`](plugin-x01-artifact-identity.md)（下称 **X1**）。

本批**未实施**：未改 `core/build.gradle`、`plugin-*/`、任何 workflow 与测试。本文每条主张标注依据
（**X1** / **本批新测** / **推断**）。设计输入由 X1 钉死，不重新论证：`plugin-mixin` 是独立 `java-library`；
`agent.jar` 内 `remold/mixin/*` 条目为 0；只给 `-javaagent` 时 `MixinHotSwap` 抛 `ClassNotFoundException`；
加载字节与 jar 条目、`build/classes` 三处 SHA-256 相同；`CodeSource` 是 `file:`，`jar:` 只出现在 class resource URL；
`-cp` 上的 classes 目录先于 `-Dremold.plugin.jars` 命中；插件 jar **无任何 stamp**。

## 0. 与本文早期草案的差异（先读）

| 早期草案的说法 | 现在（依据 X1） | 处理 |
|:--|:--|:--|
| 插件有自己的 `shadowJar` relocation（ASM 重定位） | **插件没有被 relocation**：类名与字节前后均为 `remold.mixin.MixinHotSwap` / `85579cc0…214c`（**X1** §2） | relocation 相关**字段位保留**（将来可能加），但当前 `relocated=false`；不再声称"每次构建都会重写常量池" |
| stamp 条目名 `META-INF/remold-plugin-stamp` | X1 §4 的结论是"沿用 AF-X01 的既有形态，只换被盖章的产物" | 统一用 **`META-INF/remold-build-stamp`** + `stamp.product.id` 区分，不引入第二套语义 |
| 指纹纳入"core 里被 public API 引用的部分" | 插件对 core 是 `compileOnly`（`plugin-mixin/build.gradle:45-46`），**core 字节不进插件产物** | 改：源码为准，core 编译产物**不纳入指纹**（§2 给理由） |
| 判定出口 `MATCH` | AF-X01 判定器实际出口是 `FRESH` / `STALE` / `INCONCLUSIVE`（**本批新测**：`tests/src/AgentFreshness.java:61-75`） | 统一用 AF-X01 的三态命名，避免两套词 |

## 1. schema 与 product identity

```
META-INF/remold-build-stamp          # 与 agent 同一条目名 —— 同机制、两个载体
  stamp.schema=1
  stamp.form=jar | dir
  stamp.product.id=plugin-mixin      # 新增字段；agent 侧为 agent
  stamp.git.sha / .short / .branch / .dirty
  stamp.built.at
  stamp.sources.fingerprint=<sha256>
  stamp.classes.count=N
  stamp.class.<path>.pre=<sha256>    # build/classes 里的字节（目录形态就是这是唯一一组）
  stamp.class.<path>.post=<sha256>   # jar 内字节（仅 form=jar；当前无 relocation 时 pre==post）
```

**为什么"复用 schema、不复用 product id"是硬要求**：
1. 判定器的前提是"这份 stamp 描述的是这份产物"。共用 id 时，"插件里读到一枚 schema=1 的 stamp"不再蕴含它是插件自己的
   ——正是 X1 §4 要避免的"一个产物替另一个产物背书"。
2. **失败归因**：`STALE(product)` 必须能说清是哪个产品陈旧；修复动作（`:plugin-mixin:jar` vs `:core:shadowJar`）不同。
3. **指纹域不同**：同一 id 会让"这枚指纹覆盖了哪些源码"不可判定。
`form`/`pre`/`post` 复用是因为它们描述**形态**，不是身份。

## 2. fingerprint 范围

`stamp.sources.fingerprint` = 清单条目（相对路径 + 内容 SHA-256）排序拼接后再取 SHA-256，算法与 AF-X01 相同
（**本批新测**：`core/build.gradle:120-135`）。

| 条目 | 纳入 | 理由 |
|:--|:--|:--|
| `plugin-mixin/src/**`（含 `resources/`） | **纳入** | 插件字节的直接来源 |
| `plugin-mixin/build.gradle` | **纳入** | 依赖版本/编译参数改字节；AF-X01 亦纳入 `core/build.gradle` |
| `settings.gradle` 中影响插件的行（模块路径、版本号） | **纳入（仅相关行）** | `plugin-mixin/build.gradle:27` 的版本号进入发行 jar 名 |
| `gradle.properties` 中被插件引用的版本常量（`asmVersion` 等） | **纳入** | 决定 `compileOnly` 依赖版本 |
| `core/build/classes/**`、`api/build/classes/**` | **不纳入**（记入 `stamp.context.deps`） | `compileOnly`（`plugin-mixin/build.gradle:45-46`）：字节不进插件产物，只有**符号**在编译期参与；把 core 编译产物纳入会让"只重建 core"伪造出插件陈旧/新鲜两种错误读数 |
| `org.spongepowered:mixin`、ASM 等 `compileOnly` jar | **不纳入指纹**，版本随 `build.gradle`/`gradle.properties` 已被哈希 | 纳入 jar 内容会让依赖缓存刷新产生假陈旧 |
| `docs/**`、`tests/**`、`.battle/**`、时间戳、构建机路径 | **不纳入** | 不影响产物字节；构建机路径会让同一份源码在不同机器上判 STALE |
| relocation 前后哈希位 | **保留 `pre`/`post` 两个字段** | 插件**当前未 relocation**（**X1** §2 实测字节相同），但将来加 shade/relocate 时必须能分别表达；删掉字段就只能靠升 schema 破坏兼容 |

**范围必须可复算**：stamp 里写 `stamp.sources.manifest=<条目数与清单哈希>`，使"对不上"时能区分"源码变了"与"清单变了"（推断：AF-X01 现在只有合并指纹，无清单哈希）。

## 3. 构建时机

| 形态 | 写入点 | 为什么在这里 |
|:--|:--|:--|
| **JAR** | `plugin-mixin` 的 `jar` 任务 **`doLast`**：重写 zip（条目原名原序复制、只替换/新增 stamp 条目），`pre` 取 `build/classes/java/main/**`，`post` 取 jar 条目 | `doLast` 时 archive 已完整落盘，两组哈希都算得出（与 `core/build.gradle:171-190` 同形，**本批新测**） |
| **classes 目录** | 独立任务 `writeBuildStamp`，`dependsOn compileJava`，`doLast` 写 `build/classes/java/main/META-INF/remold-build-stamp`（`form=dir`，只有 `pre`） | **不能靠 jar 任务**：`-cp` 上的 classes 目录直接就是加载产物（**X1** 场景 D），jar 任务不在该路径上。该任务**不声明 output**（与 `core/build.gradle:242-253` 同因：文件落在所有消费方读取的 classes 目录内，声明 output 会触发 Gradle implicit-dependency 违例） |

顺序硬约束：**`compileJava` 之后**（`pre` 取编译产物）、**`processResources` 之后**（资源已进 jar/classes，
否则 `post` 算的是旧归档）。`stamp.git.dirty=true` 只是读数，**不**作为判据。

## 4. 运行时定位与字节核验

定位对象是 **`remold.mixin.MixinHotSwap` 的实际定义来源**，不是"我们以为的 jar 路径"。

```
cs   = MixinHotSwap.class.getProtectionDomain().getCodeSource()
res  = MixinHotSwap.class.getResource("MixinHotSwap.class")   // jar:file:/…!/remold/mixin/MixinHotSwap.class
cands = []
if cs  != null: cands += fromCodeSource(cs.getLocation())     // file: → 可能是 jar 文件，也可能是目录
if res != null: cands += fromResourceUrl(res)                 // 解析 jar: 前缀取 jar 路径
uniq = distinct(cands)
if uniq.size != 1: INCONCLUSIVE("ambiguous" | "product-unknown")
product = uniq[0]
bytes = readActualBytes(product, "remold/mixin/MixinHotSwap.class")   // jar 条目或目录文件
sha256(bytes) 必须等于 stamp.class.….{post|pre}
```

硬约束：
1. **不预设协议**：`CodeSource` 是 `file:`（**X1** 实测，指向插件 jar 文件本身），`jar:` 只出现在 resource URL。
   按 `URI.getScheme()` 分派；**未知协议 ⇒ `INCONCLUSIVE`**，不许"看着像路径就当路径"。
2. **两条来源都试、且交叉校验**：任一缺失不致命；**两者都存在且指向不同产物 ⇒ `INCONCLUSIVE`**（类从 A 定义、
   资源从 B 取，说明判定对象不唯一）。
3. **与实际加载字节核对**：产物内该类字节 sha256 == stamp 记录值，否则 `STALE(product)`。这一步防"stamp 与字节各说各话"。
4. **`CodeSource == null` ⇒ `INCONCLUSIVE`**（自定义 loader / bootstrap），此时"这份字节是谁"不可回答。
5. **多路径命中 ⇒ 以实际命中的唯一候选为准**；两条来源给出不同候选（非同名同字节）⇒ `INCONCLUSIVE`，不挑一个。
6. **classes 目录形态**读目录内同路径 stamp（`form=dir`，只比 `pre`）。

## 5. 判定器复用（不复制第二份）

AF-X01 判定器已是"读产物 stamp → 与工作区三轴比对"的实现：`tests/src/AgentFreshness.java` 的
`locateProduct()` / `inspect(Path, Path)` / `detectWorkspaceRoot()`，出口 `Verdict{FRESH, STALE, INCONCLUSIVE}`
（**本批新测**）。插件侧**不新写判定器**，只参数化"档案"：

```
final class ProductProfile {
    String productId;                 // "agent" | "plugin-mixin"
    List<Path> sourceRoots;           // 相对 workspaceRoot
    List<Path> buildFiles;            // build.gradle、settings.gradle 相关行
    List<String> stampedClasses;      // "remold/mixin/MixinHotSwap.class"
    List<String> contextDeps;         // 记入 stamp.context，不参与指纹
    boolean relocated;                // 当前插件为 false
}

static Located     locateProduct(ProductProfile profile);
static StampVerdict inspect(ProductProfile profile, Path product, Path workspaceRoot);
// 既有 inspect(Path, Path) 保留，等价于 inspect(AGENT_PROFILE, …)
```

约束：`stamp.product.id` 必须等于 `profile.productId`，否则 `STALE(product)`；三轴比对实现只有一份，profile 只决定"比哪些文件"；
**不得**为插件新增"默认放行"分支。

## 6. 失败语义映射

| 情形 | 判定 | 说明 |
|:--|:--|:--|
| 插件产物缺失（未设 `-Dremold.plugin.jars` 且 `-cp` 无插件） | `INCONCLUSIVE` | 类根本加载不到，谈不上验证 |
| stamp 缺失 | `INCONCLUSIVE` | 无法回答"这份字节是谁"；开发期同样不许跳过 |
| `stamp.product.id` 与 profile 期望**不符**（如把 agent 的 stamp 放进插件产物） | `STALE(product)` | 读到的 stamp 描述的是另一个产品 |
| `stamp.product.id` **字段缺失**（含改动前产出的旧 stamp） | `INCONCLUSIVE`（`reason=product-id-missing`） | 缺失不等于不符：无法区分"旧产物"与"被削掉了字段"，一律不放行 |
| 加载来源不唯一 / `CodeSource == null` / 未知协议 | `INCONCLUSIVE` | 判定对象不唯一 |
| 产物内 `MixinHotSwap.class` 字节 ≠ stamp 记录 | `STALE(product)` | 字节被替换/改写 |
| `sources.fingerprint` 不符 | `STALE(sources)` | 源码改了没重建 |
| `build-output` 轴不符（`pre` ≠ 实际编译产物） | `STALE(build-output)` | 编译产物与 stamp 不同源 |
| relocation 前后哈希不符（`relocated=true` 时 `pre` ≠ `post`） | `STALE(product)` | 重写过程与记录不符 |

### 6.1 向后兼容：agent 侧现存 stamp 没有 `stamp.product.id`

本设计给 `stamp.product.id` 定了值，但**当前 `core/build.gradle` 写出的 stamp 里没有这个键**
（`core/build.gradle:97-98` 只定义 `buildStampEntry` 与 `buildStampClasses`）。实施时 `core/build.gradle`
需同步写入 `stamp.product.id=agent`，否则会出现一次**全量假红**：

- 若把「键缺失」判成 `STALE(product)`，那么**所有升级前产出的 agent jar**（含 CI 缓存、本地 `build/libs`、
  四个载体现存产物）都会一次变红，而它们其实完全有效；
- 因此按上表：**键缺失 → `INCONCLUSIVE`**，键存在但不符 → `STALE(product)`。

这意味着升级动作是「两个产物都要重建一次」：`:core:shadowJar` 与 `:plugin-mixin:jar`。
在此之前，agent 侧四个载体（`agent-freshness` / `mixin-capture` / `r42-reader-coverage` / `pending-lifecycle`）
会从 `FRESH` 变成 `INCONCLUSIVE` —— **这是设计上预期的红，不是回归**，须在实施批的验收里显式写明
（否则下一批看到四个载体变 INCONCLUSIVE 会误判为破坏）。

同一规则也覆盖 `profile.productId=agent` 与 `profile.productId=plugin-mixin` 两个方向，
避免出现「只有新加的这一侧严格要求、老的那侧宽松」的不对称 —— 不对称本身就是假绿入口。

**PASS 的唯一形态**：定位唯一 + stamp 存在 + product id 相符 + 三轴全一致。上表任一条都**不落成 PASS**；
`INCONCLUSIVE` 既不折叠为 PASS（假绿），也不折叠为 STALE（诱使放宽门槛）。

## 7. 验证矩阵（九行，逐行给独立 Oracle）

Oracle = **不依赖被测判定器输出**的观测量。

| # | 场景 | 预期 | 独立 Oracle |
|:--|:--|:--|:--|
| 1 | 正常 plugin-mixin JAR | PASS | jar 文件 sha256 前后不变；jar 内条目 sha256 == `build/classes` 同一文件 sha256（**X1** 已测 `85579cc0…214c`） |
| 2 | 正常 classes 目录加载 | PASS | 目录内 stamp 的 `stamp.class.*.pre` == 目录里该 `.class` 的实际 sha256（直接算文件哈希） |
| 3 | 源码更新但插件 JAR 未重建 | STALE | 改一行后 `:plugin-mixin:jar` **未执行**（`--dry-run`/任务状态），jar 条目 sha256 未变，而工作区源码文件 sha256 已变 |
| 4 | JAR 被替换 | STALE | 替换前后 jar 文件 sha256 不同；jar 条目 sha256 ≠ `build/classes` 同文件 |
| 5 | stamp 缺失 | INCONCLUSIVE | `unzip -l` / 目录列举中**没有** `META-INF/remold-build-stamp`（存在性读数） |
| 6 | 加载了错误产品（指向 agent.jar 或别的插件） | STALE | 该产物 stamp 的 `stamp.product.id` 字面值 ≠ `plugin-mixin`；`CodeSource` 文件名不同 |
| 7 | `MixinHotSwap.class` 字节被修改但 stamp 未更新 | STALE | 修改前后该条目 sha256 差值（直接算）；stamp 记录的仍是旧值 |
| 8 | 实际加载来源无法唯一确认 | INCONCLUSIVE | 两条来源字符串不同，或 `CodeSource == null` —— **输入侧**读数 |
| 9 | relocation 前后哈希不符 | STALE | 把 `pre` 人为改成与 `post` 不同的值后，分别对 `build/classes` 与 jar 条目算 sha256，两者**确实**不同 |

**独立 Oracle 尚未确定的两行**：**第 8 行**若要覆盖 `CodeSource == null`，需要一个在 bootstrap/自定义 loader 下
加载 `MixinHotSwap` 的夹具，当前载体只有 app loader 场景（**X1** §5 已列未观察）；**第 9 行**因为插件当前无 relocation，
只能用"构造不一致的印章"模拟，**不是真实重写过程的读数**。

## 8. 保留为独立交叉证据的量

`remold/mixin/MixinHotSwap.class` 的**实际加载字节 SHA-256**（**X1**：`85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c`，33 914 B）
必须每次单独记录，**不能由 stamp 取代**：stamp 可以被伪造成自洽（jar 与 stamp 一起改，三轴全一致），
此时只有"这份字节是不是我们期望的那一份"能发现它；而这个问题需要**产物之外**的期望值（发行清单 / CI 记录过的哈希）。
两者回答不同问题：stamp 答"这份产物是否由本工作区构建"，字节哈希答"这份字节本身是哪一份"。

## 9. 与现有 AgentFreshness 的兼容性

- **不冲突**：agent 判定作用在 `remold.RemoldAgent` 的 `CodeSource`；插件判定作用在 `remold.mixin.MixinHotSwap` 的
  `CodeSource`。两者的定义来源本就不同（**X1** 场景 B：agent 在场、classpath 干净时 `MixinHotSwap` 加载不到），
  所以同一判定器读两份产物不会互相污染。
- **共用入口、不共用 `INCONCLUSIVE`**：门面 `Freshness.checkAll()` 依次跑 agent 与 plugin 两轴并合并：
  都 `FRESH` ⇒ `FRESH`；任一 `STALE` ⇒ `STALE`（reason 前缀带 product id）；**任一 `INCONCLUSIVE` 且无 `STALE` ⇒ `INCONCLUSIVE`**。
  关键约束：**插件侧 `INCONCLUSIVE` 不得被 agent 侧 `FRESH` 覆盖**——否则"插件根本没加载"会被读成"一切新鲜"。
- 既有 `AgentFreshness.verify(...)` 调用点行为不变（等价 `AGENT_PROFILE`）。

## 10. 与 MX-INV-3 载体的兼容性（只做影响分析，不改测试）

- **现有预检**：`tests/adversarial/mixin-capture/run.sh` 今天做的是 **agent 侧** stamp 预检（agent jar `FRESH` 才继续）。
  升级路径是**双检**：agent `FRESH` **且** 插件 `FRESH` 才继续；任一 `STALE` ⇒ 拒判；任一 `INCONCLUSIVE` ⇒ 载体 exit 3。
- **对 V3 七个 trial 的产物身份背书的影响**（V3 的 trial 注入在 `plugin-mixin/src`，其产物身份目前靠人工比对
  `MixinHotSwap.class` sha256，因为 agent stamp **不覆盖** `plugin-mixin`）：
  1. 背书会**变强**：从"人工比一个哈希"变成"stamp 三轴 + 字节哈希"；
  2. **不会自动追认**：V3 的旧 run 产物没有 stamp，事后无法补写，所以旧结论不因新机制存在而获得 stamp 背书；
  3. 需要**一次重跑**才能把 V3 的结论升级到"stamp 背书"级别——属后续批次动作，不在本文范围。

## 11. 未验证假设（推断，缺实验）

| # | 假设 | 缺什么实验 |
|:--|:--|:--|
| A1 | `jar` 任务 `doLast` 重写 zip 不破坏 Gradle up-to-date 判定与任何签名/校验任务 | 连续两次 `:plugin-mixin:jar`，观察任务是否被跳过；有签名任务时一并观察 |
| A2 | 真宿主（Fabric/Forge/NeoForge）给 `-Dremold.plugin.jars` 的是文件路径而非目录 | 真宿主启动并打印该属性（**X1** §5 未观察） |
| A3 | 宿主自定义 ClassLoader 下 `MixinHotSwap` 的 `CodeSource` 仍为 `file:` 且唯一 | 需要自定义 loader 夹具（本仓无） |
| A4 | `compileOnly project(':core')` 的字节确实不进插件产物 | 对插件 jar 做**全量**条目检查（**X1** 只查了 `remold/mixin/*` 与 agent.jar，未反向全量检查插件 jar） |
| A5 | `-cp` classes 目录优先于 `-Dremold.plugin.jars` 在所有受支持 JVM 上成立 | JBR 17/21/25 各跑一次场景 D（**X1** 单 JVM 测过） |
| A6 | 指纹清单哈希（`stamp.sources.manifest`）的引入不会与 AF-X01 现有 stamp 解析器冲突 | 读取端兼容性测试：旧 stamp（无 manifest 字段）必须仍可判 FRESH |
