# PLUGIN-X01 · 插件产物身份验证链设计（R1 修订版；只设计，不实施）

> **文档类型**：设计规格。机制状态以 [`docs/status.md`](../status.md) 为准。
> 实测读数引用三份报告，本文不复制其原始日志：**X1** = [`plugin-x01-artifact-identity.md`](plugin-x01-artifact-identity.md)（加载来源）；
> **A1** = [`plugin-r1-a1-archive.md`](plugin-r1-a1-archive.md)（归档生成方式）；**A4** = [`plugin-r1-a4-inventory.md`](plugin-r1-a4-inventory.md)（产物清点）；
> **A5** = [`plugin-r1-a5-loader.md`](plugin-r1-a5-loader.md)（加载优先级）；**A6** = [`plugin-r1-a6-compat.md`](plugin-r1-a6-compat.md)（判定器向后兼容）。

R1 的四份实验已把本文上一版的若干**推断**换成了读数。本文每条主张标注依据（**X1** / **A1** / **A4** / **A5** / **A6** /
**推断**）。本批**未实施**：未改 `core/build.gradle`、`plugin-*/`、任何 workflow 与测试。

## 0. R1 实验结果如何改变本设计（先读）

| 原设计的写法 | R1 读数 | 本文的处理 |
|:--|:--|:--|
| 默认 **`jar.doLast` 重写 ZIP** 追加 stamp（与 `core` 现做法同形） | **A1** S5：只变 Git SHA 时 `:plugin-mixin:jar` 判 **UP-TO-DATE** ⇒ `doLast` 不执行 ⇒ stamp 停在 `7310f0e8` 而 HEAD 已 `e979c98a`，**jar 逐字节相同**（`660e72f6d702`） | **原设计默认 `jar.doLast` 重写 ZIP → 改为方案 B**（生成 stamp 资源作为 `jar` 的普通资源输入 + 独立 `verifyPluginStamp`；依据 R1-A1 读数，见 §1） |
| `stamp.built.at` 只是元数据，无害 | **A1**：A 与 B **都不幂等**，根因就是墙钟 `stamp.built.at`（同输入两次构建 → 不同 jar sha） | **裁决：把 `built.at` 移出 stamp**，见 §3 |
| `stampedClasses` = `remold/mixin/MixinHotSwap.class`（一类） | **A4**：插件产物共 **24** 个 class（16 顶层 + 8 内部/匿名），资源 0；JAR 28 条目；`compileOnly` 泄漏 **0/0/0** | **覆盖全部 24 个，且由产物枚举**；补 `product.entries` digest，见 §4 |
| loader 的"优先级"未定（只说 `-cp` 目录先于属性） | **A5**：赢家由**位置**决定（两个候选交换顺序结论翻转）；`appendToSystemClassLoaderSearch` **追加在末端**；真产物场景 P 中 classes 目录 `85579cc0…` 赢、JAR 内 `d82803c9…` 未被使用 | 定位规则改为**以实际定义来源为准**，见 §5 |
| 插件缺失一律 `INCONCLUSIVE` | **A5**/**A6**：插件只在"该测试确实需要它"时才成为必要产物 | 三种检查入口 + `REQUIRED_PRODUCTS`，见 §6 |
| A6 七行表为"预期" | **A6** 已用真实 `AgentFreshness` 跑出七行出口 | 写回真实出口，并点名现行的洞，见 §7 |
| `MixinHotSwap` 字节的 SHA 字段名暗示"最终加载字节" | 判定读的是**产物内条目字节**，不等于经 transformer 之后的字节 | 改名 `artifact.class.entry.sha256` 并写清边界，见 §8 |
| 指纹清单哈希 `stamp.sources.manifest` 为必需 | **A6**：缺失不参与判定才不会造成假红 | 改为**可选**，见 §7.2 |

X1 钉死的设计输入（不重新论证）：`plugin-mixin` 是独立 `java-library`；`agent.jar` 内 `remold/mixin/*` 条目为 **0**；
只给 `-javaagent` 时 `MixinHotSwap` 抛 `ClassNotFoundException`；**A4** 补充全量清点：插件 JAR **28** 条目、
24 个 class 条目与 `build/classes` 同名文件逐字节相同、`org/spongepowered/` 与 `org/objectweb/asm/` 条目为 **0**。

## 1. 归档方式裁决：**方案 B**

**裁决**：`generatePluginStamp` 生成 `META-INF/remold-build-stamp` 作为 `jar` 的**普通资源输入**，
`verifyPluginStamp` 作为**独立校验任务**从最终 JAR 读回并比对。**不采用** `jar.doLast` 重写 ZIP。

依据（**A1**，三条读数按判据排列）：

1. **UP-TO-DATE 时无人重写**：S5 工况（`git commit --allow-empty`，只变 SHA）下 A 的 `:plugin-mixin:jar` 是 `UP-TO-DATE`，
   `doLast` 不执行，stamp 仍是 `7310f0e8`，而当时 HEAD 已是 `e979c98a`；**jar sha 未变（`660e72f6d702`）**，
   即"产物没变、身份却过期"——判据失效而没有任何报错。同工况 B 的 `generatePluginStamp` 因 git SHA 是显式 input 而重跑，
   stamp 为当次 `e979c98a`，`verifyPluginStamp` `match=true`。
2. **A 使 `:plugin-mixin:jar` 不可缓存**（`Not worth caching`）——`doLast` 里的副作用对 Gradle 不可见，
   于是任务既不能 FROM-CACHE 也没有可解释的重跑理由。
3. **A 改写了整份归档的时间元数据**：重写 ZIP 让 **28/28** 条目的 `date_time` 与 `flag_bits` 全部改变，
   即使内容相同，产物也不再逐字节稳定。

**B 的接线硬要求**（缺一即失败，不是"建议"）：

```groovy
def stampDir = layout.buildDirectory.dir('stamp-resources')
sourceSets.main.resources.srcDir(stampDir)               // 必须：让 stamp 成为 jar/processResources 的真实输入
tasks.named('processResources') { dependsOn(tasks.named('generatePluginStamp')) }
```

少了 `dependsOn`，Gradle 会直接以 **implicit-dependency** 失败（`processResources` 消费了 `generatePluginStamp` 的产物却没声明依赖）；
少了 `srcDir`，stamp 不会进 JAR，`verifyPluginStamp` 必然 `INCONCLUSIVE`。

**这条裁决的一般形式**：**"谁负责让 stamp 一直存在"**——生成资源把责任交给 Gradle 的 input/output 账，
`doLast` 把责任留给人。UP-TO-DATE 那次就是"任务跳过、无人重写"的实证。

## 2. `generatePluginStamp` 的 input / output 建模

```
tasks.register('generatePluginStamp', DefaultTask) {
    inputs.property('schema',        1)
    inputs.property('productId',     'plugin-mixin')
    inputs.property('gitSha',        providers.provider { gitHeadSha() })
    inputs.property('sources.fingerprint', providers.provider { fingerprintOf(sourceRoots + buildFiles) })
    inputs.files(sourceRoots)      // plugin-mixin/src/**
    inputs.files(buildFiles)       // plugin-mixin/build.gradle、gradle.properties、settings.gradle 相关行
    outputs.dir(stampDir)          // build/stamp-resources
}
tasks.register('verifyPluginStamp', DefaultTask) {
    inputs.files(tasks.named('jar').map { it.archiveFile })   // 最终 JAR
    inputs.dir(stampDir)                                      // 生成侧的 stamp（比对用）
    // 不声明 output：它只读不写，作为验收任务挂在 jar 之后
}
```

**为什么 stamp 的每个影响内容的输入都必须在 `inputs` 里**：Gradle 判定 UP-TO-DATE 与缓存命中**只比较声明的 inputs/outputs**，
没声明的量在任务被跳过时就是"上一轮的值"。A1 的 S5 就是这条的实证——`gitSha` 没进 `jar` 的 inputs，
于是 SHA 变了任务仍然跳过。因此：

| 字段 | 影响内容吗 | 必须在 inputs 的理由 |
|:--|:--|:--|
| `gitSha` | 是（写进 stamp） | 只变它也要重算 stamp；A1 S5 的直接教训 |
| `sources.fingerprint` | 是 | 源码改了 stamp 必须跟着变，否则 stamp 与源码背离 |
| `schema` / `productId` | 是 | 常量也要声明，否则改值后不会重跑（将来加字段时同样适用） |
| `sourceRoots` / `buildFiles` | 是（指纹的输入材料） | 指纹是对这些文件的函数；文件变而指纹不变只可能是缓存没失效 |
| `outputs.dir(stampDir)` | — | 让 Gradle 拥有产物：参与 UP-TO-DATE、缓存与 `clean`，并承担 implicit-dependency 检查 |

`verifyPluginStamp` **不写** stamp，只从**最终 JAR** 读 stamp 与 `git rev-parse HEAD` 比对（A1 用它作 B 的判定出口）；
它声明 input 而不声明 output，心里要清楚：它是**验收任务**，不是产物任务。

## 3. 幂等性裁决：**把 `stamp.built.at` 移出 stamp**

**裁决**：stamp 里**不再写** `stamp.built.at`。构建时刻若仍需记录，记在**产物之外**的载体（CI run summary / 战报 / 发行记录），
不进 stamp。

理由与代价：

- **A1 的事实**：A 与 B **都不幂等**——同一输入连续两次构建，jar sha 不同（S2b：`e6fd92082916` → `9e82d34cb141`；
  B：`042be2b60eda` → `3e98bad342c1`），而 stamp 内容里唯一随构建变化的量就是墙钟 `stamp.built.at`。
- **取舍**：`built.at` 提供"这份产物什么时候构建的"，但那个信息**已经在产物外部**（CI 的 run 记录、file mtime、发行日志）；
  而它换来的是"同样的输入产出不同的字节"，直接杀死可复现构建与构建缓存命中。
- **结论**：可复现与可缓存优先。身份由 `git.sha` + `sources.fingerprint` + 条目摘要表达就够，"何时构建"不是身份。
- **代价**：失去 stamp 内的构建时刻读数；若将来确实需要，应作为**报告的**字段（写入 CI artifact）而不是**产物的**字段。
- **待验证（列入 §9）**：移除 `built.at` 之后 `:plugin-mixin:jar` 能否真的 **FROM-CACHE**——A1 只测到"当前不可缓存"与
  "不幂等"，**没有**测"移除墙钟后是否命中缓存"。这一条必须在实施批实测，不得据本文推断为已可缓存。

## 4. `stampedClasses` = 全部 24 个 class；`product.entries` digest 必需

**`stampedClasses` 覆盖 `plugin-mixin` 产出的全部 24 个 class 条目**（16 顶层 + 8 内部/匿名），**由产物枚举**而不是手写常量。

依据（**A4**）：

1. 内部/匿名类承载行为，不是编译噪声：`MixinBytecodeOverlay$ServiceHandler`、`$ProviderHandler`、
   `MixinInnerClassHotSwap$InstanceProbe`、`$Result`、`MixinClassBaseline$Recorder`、`$Metrics`、
   `MixinHotSwap$MixinSnapshot`、`MixinClassInfoSync$SyncToken` 都在执行路径上。
2. **必须被堵的场景**：stamp 只覆盖 `remold/mixin/MixinHotSwap.class` 时，**把 `remold/mixin/MixinReWeaver.class`
   换成别的构建的同名类、而 `MixinHotSwap.class` 不变** ⇒ 逐类比对只比到 `MixinHotSwap` ⇒ 判定仍是 **`FRESH`**。
   插件是热更链路的一环，改 `MixinReWeaver` / `MixinInnerClassHotSwap` 完全可能改变行为，**这个场景不可接受**。
3. **必须由产物枚举**：手写清单在"新增一个类"时会漏，而漏掉的类正是上述场景的入口；
   `stamp.classes.count` 只能保护"读者少比了几条"，保护不了"作者漏写了新类"。
4. 代价可忽略：24 个 class 合计约 0.14 MB（24 条 sha256）。

**`product.entries` manifest digest：需要**。定义：对**除 stamp 自身以外**的全部条目按
`(entry name, sha256(uncompressed bytes))` 排序拼接后再取 SHA-256，写 `stamp.entries.digest`。

| 问题 | 答 |
|:--|:--|
| 它堵住了上面那个场景吗 | **堵住了**。替换 `MixinReWeaver.class` 会改变 digest ⇒ `STALE(product)`，而不是 `FRESH` |
| 逐类清单为什么还要留 | digest 答"整个归档是不是这份"（完整性），逐类清单答"哪个条目变了"（诊断）。两者不互相替代 |
| 它多覆盖了什么 | **新增/删除的条目**（新类、被删类、被打进来的资源），逐类清单天然覆盖不到 |
| **必须在 relocation 之后计算** | 是。`core` 的 `shadowJar` 会把 `org.objectweb.asm` 重写成 `remold.internal.asm`（`core/build.gradle:219`）；若 digest 在重写前算，产物与摘要必然不一致。插件当前**未** relocation（**A4**：jar 条目字节与 classes 目录逐条相同），但字段位与计算时机必须按"有 relocation"设计，否则将来加 relocate 时只能升 schema 破坏兼容 |
| 代价 | 每次构建多一次全量读取：本插件 28 条目 / 0.14 MB；`agent.jar` 约 2.3 MB。写端与校验端各一次 |

`stamp.sources.manifest`（源码侧清单哈希）改为**可选**字段（见 §7.2）：它能区分"源码变了"与"清单变了"，但缺失不参与判定。

## 5. 运行时定位：以**实际定义来源**为准

**A5** 把上一版的含糊处钉死了，三条结论直接决定定位规则：

1. **赢家由位置决定**：两个候选（classes 目录 / JAR）**交换搜索顺序，结论翻转**——不是"目录总是赢"，也不是"JAR 总是赢"。
2. **`appendToSystemClassLoaderSearch` 追加在搜索路径末端**（D3）：`-cp` 上已有的同名 JAR 仍然赢，
   即**`-Dremold.plugin.jars` 指定的那份未必是生效的那份**。
3. **真产物场景 P**：classes 目录（`85579cc0…`）赢，而 JAR 内那份（`d82803c9…`）**未被使用**。
   两者字节不同、CodeSource 指向目录——单看 JAR 路径会把结论说反。

因此定位规则（替换上一版"多路径取唯一候选"的表述）：

```
cs   = MixinHotSwap.class.getProtectionDomain().getCodeSource()
res  = MixinHotSwap.class.getResource("MixinHotSwap.class")     // 交叉校验用
cands = distinct(candsFrom(cs) ∪ candsFrom(res))               // 按 scheme 分派，不预设协议
if cands.size != 1: INCONCLUSIVE("ambiguous")
bytes = readBytes(cands[0], "remold/mixin/MixinHotSwap.class")
if sha256(bytes) != stamp.class.<that entry>.<post|pre>: STALE(product)
```

硬约束（与上一版一致，措辞按 A5 收紧）：

1. **不预设协议**：`CodeSource` 实测是 `file:`（指向插件 JAR 文件或 classes 目录），`jar:` 只出现在 class resource URL；
   按 `URI.getScheme()` 分派，**未知协议 ⇒ `INCONCLUSIVE`**。
2. **`CodeSource` 与 resource URL 交叉校验**：两者都拿得到却指向**不同产物** ⇒ `INCONCLUSIVE`；只有一条可得不算失败。
3. **`CodeSource == null` ⇒ `INCONCLUSIVE`**（自定义 loader / bootstrap：这份字节是谁不可回答）。
4. **不按路径猜身份**：`-Dremold.plugin.jars` 的值**不作为**判定输入，只作为诊断记录（A5 D3/P 已证它与生效来源可能不同）。
5. classes 目录形态读目录内同路径 stamp（`form=dir`，只比 `pre`）。

## 6. 三种检查入口

| 入口 | 验谁 | 插件缺失时 |
|:--|:--|:--|
| `AGENT_PROFILE` | 只验 agent 产物 | 与插件无关，**不影响判定** |
| `PLUGIN_MIXIN_PROFILE` | 只验 plugin-mixin 产物 | `INCONCLUSIVE`（这是它的唯一对象） |
| `REQUIRED_PRODUCTS` | 只有**确实同时依赖两者**的载体才双检 | 需要的那一件缺失 ⇒ `INCONCLUSIVE` |

**既有 `AgentFreshness.verify()` 行为保持不变**（等价 `AGENT_PROFILE`）。关键约束：
**插件缺失只有在"插件是该测试的必要产物"时才判 `INCONCLUSIVE`**——一个只验 agent 的普通测试并没有加载 Mixin 插件，
**不得**被强制要求证明插件新鲜（否则每个 agent 侧载体都会平白多出一个红/灰原因）。
"必要产物"由载体显式声明（例如 `mixin-capture` 的 `REQUIRED_PRODUCTS = {agent, plugin-mixin}`，
`agent-freshness` 的是 `{agent}`），不由判定器猜。

合并语义：都 `FRESH` ⇒ `FRESH`；任一 `STALE` ⇒ `STALE`（reason 带 product id）；**任一 `INCONCLUSIVE` 且无 `STALE` ⇒ `INCONCLUSIVE`**
——插件侧 `INCONCLUSIVE` **不得**被 agent 侧 `FRESH` 覆盖。

## 7. A6 七行判定表（真实实现跑的出口）

### 7.1 七行真实出口

| # | 输入 | 真实出口 | 备注 |
|:--|:--|:--|:--|
| 1 | 有正确 `stamp.product.id`、无 `stamp.sources.manifest` | **`FRESH`** | manifest 可选 |
| 2 | **缺 `stamp.product.id`** | **`INCONCLUSIVE`**（`product-id-missing`） | 缺失 ≠ 不符 |
| 3 | `product.id` 值错（如 `agent`） | **`STALE(product)`** | 区分"不符"与"缺失" |
| 4 | manifest 一致 | `FRESH` | |
| 5 | **manifest 不一致** | 今天实际 **`FRESH`** | **这是现行的洞**：`stamp.sources.manifest` 尚未被判定器使用（**A6**） |
| 6 | 未知可选字段 | 解析不破坏 | 已知键逐个校验、未知键忽略 |
| 7 | `stamp.schema=2` | **`INCONCLUSIVE`** | schema 升版是唯一破坏性开关 |

第 2 行的现实意义（**A6**）：当前真实 jar 的 `grep -c '^stamp.product.id='` = **0**，现行判定器给 `FRESH(match)`；
**"缺 id ⇒ 全变 INCONCLUSIVE" 这条要等 product.id 轴真正加进判定器之后才成立**，不是今天的行为。
第 5 行的洞必须在实施批补上（把 manifest 纳入判定，同时保持"缺失不参与"），否则"manifest 不一致"就是静默通过。

### 7.2 兼容性规则

- **`stamp.sources.manifest` 必须可选**：缺失时不参与判定（不计 `INCONCLUSIVE`、不计 `STALE`）——否则所有升级前的产物
  会一次全变灰。
- **schema 升版是唯一破坏性开关**：同一 schema 内只做**加轴/加可选键**；已知键逐个校验、未知键忽略
  （第 6 行的真实出口）。判定器不得因为出现新键就拒判。
- **缺 id 与 id 不符必须分开**（第 2/3 行）：合并成一条会丢掉"升级前产物"与"读错产物"的区别，两者的补救动作不同。

## 8. 命名修正：`artifact.class.entry.sha256`

上一版把 `MixinHotSwap.class` 的字节 SHA 命名为"实际加载字节"，这**名不副实**。改为 **`artifact.class.entry.sha256`**，
并明确它证明的是：

> **产物中该 class entry 的字节**（jar 条目解压后的字节，或 classes 目录内同名文件的字节）。

它**不等于**"经所有 `ClassFileTransformer` 之后 JVM 最终定义的字节"——插件在真宿主里会被 Mixin/自有 transformer 处理，
最终定义字节可能与产物条目字节不同（**A5** 只核对了"加载**来源**"，没有比对 transformer 之后的字节）。
**两者不得混称**：要谈"JVM 最终定义的那份字节"必须另立字段与另做观测，本文不主张。

该量仍作为**独立交叉证据**保留（不并入 stamp）：stamp 可以整份伪造自洽（jar 与 stamp 一起改，三轴全一致），
只有"这份字节是不是我们期望的那一份"能发现它，而这个问题需要产物之外的期望值（发行清单 / 记录过的哈希）。

## 9. 未验证假设（更新）

| # | 假设 | 缺什么实验 |
|:--|:--|:--|
| U1 | **JBR 17** 上的加载优先级与定位语义与 21/25 相同 | **A5 未验证 JBR 17**（本机枚举无该运行时）。21.0.8 / 21.0.11 / 25.0.4.1 三运行时同形，不得外推 |
| U2 | 真宿主（Fabric/Forge/NeoForge）给 `-Dremold.plugin.jars` 的是文件路径 | 真宿主启动并打印该属性；且 A5 已证"指定的未必是生效的" |
| U3 | 宿主自定义 ClassLoader 下 `CodeSource` 仍唯一且为 `file:` | 需自定义 loader 夹具（A3 的四种构造尚未接入判定实现） |
| U4 | **移除 `built.at` 后 `:plugin-mixin:jar` 能 FROM-CACHE** | A1 只测到"当前不可缓存"与"不幂等"，移除墙钟后的缓存命中**未测** |
| U5 | 指纹清单哈希（`stamp.sources.manifest`）纳入判定后不与旧 stamp 冲突 | 读取端兼容测试：旧 stamp（无 manifest）仍判 `FRESH`；且不一致时必须 `STALE`（补 §7.1 第 5 行的洞） |
| U6 | `stamp.context.deps` 记录依赖坐标/版本/artifact sha256 足以回答"针对哪套宿主编译" | 未实测；`project(':api')`/`project(':core')` 无独立 artifact 文件（**A4** §9），其"sha256"需改用 agent jar 的 stamp 表达 |

## 10. 保留的既有设计（不因 R1 改变）

- **独立 `product.id`**：同 schema、同判定器、不同 id —— 避免"一个产物替另一个产物背书"。
- **JAR 与 classes 双形态**：`stamp.form=jar|dir`，`pre`/`post` 分别表达编译产物与归档字节；当前插件无 relocation 时 `pre==post`。
- **fail-closed 三态**：`FRESH` / `STALE` / `INCONCLUSIVE`；`INCONCLUSIVE` 既不折叠为 `FRESH`（假绿）也不折叠为 `STALE`（诱使放宽）。
- **九行验证矩阵**（每行独立 Oracle）维持上一版：正常 JAR / 正常 classes 目录 / 源码更新未重建 / JAR 被替换 / stamp 缺失 /
  加载了错误产品 / 条目字节被改但 stamp 未更新 / 来源无法唯一确认 / relocation 前后哈希不符。
  其中"第 8 行（`CodeSource == null`）"与"第 9 行（无 relocation 时的构造）"仍缺独立 Oracle，见 §9 U3。
