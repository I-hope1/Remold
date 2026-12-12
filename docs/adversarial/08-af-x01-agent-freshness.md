# AF-X01：探针新鲜度判「JVM 实际加载的产物」——build-stamp

> **文档类型**：实测记录（只登记读数与口径；实现状态与残余风险以 [`docs/status.md`](../status.md) 风险 39 为准）

本文件记录 AF-X01 收口的读数：新鲜度门（`tests/src/AgentFreshness`）的判据从"探针 classpath 副本 vs 构建目录"
换成**产物自带的 build-stamp**，取证对象是"JVM 实际加载的那份产物"。入口：

```bash
bash tests/adversarial/agent-freshness/run.sh --strict          # 8 行，每行一个独立子 JVM
bash tests/adversarial/agent-freshness/reverse-control.sh       # 反向对照，一产物一个 JVM
bash tests/adversarial/agent-freshness/mutation-check.sh        # 判定本身的两处单点变异
```

## 1. 方案：构建期写 stamp（不是 relocation-aware 等值比对）

`core/build.gradle` 在产物里写 `META-INF/remold-build-stamp`（schema 1，逐行 `key=value`）：

| 字段 | 内容 | 用途 |
|:--|:--|:--|
| `stamp.form` | `jar` / `dir` | 产物形态；形态不符即无法比对 |
| `stamp.git.sha` / `.short` / `.branch` / `.dirty` | 构建时的 git 状态 | 溯源读数（**不单独构成判红**，见 §2） |
| `stamp.sources.fingerprint` | `api/src` + `core/src` **全部文件**（不只看 `.java`）按"相对路径 NUL 内容 sha256 LF"排序后整体 sha256 | 源码轴 |
| `stamp.classes.count` | 参与类比数（2） | "被比较类数 < 期望数"可判红 |
| `stamp.class.<resource>.pre` | 构建输出 `core/build/classes/java/main/<resource>` 的 sha256 | 构建输出轴 |
| `stamp.class.<resource>.post` | **jar 内（relocation 之后）** 同名条目的 sha256 | 产物轴（仅 jar 形态） |

stamp 里**没有** `stamp.built.at`（构建时刻）：墙钟字段会让同输入的两次构建产物不同，破坏可复现性与 stamp 自身的可信度，
因此 `core/build.gradle` 在写 stamp 处就不写该字段，`:core:verifyAgentBuildStamp` 还断言其缺席（出现即判红）；构建时刻
只记在产物之外（CI run 记录 / 发行记录）。

参与类：`remold/RemoldAgent.class`、`remold/ref/InitFix.class`（`core/build.gradle` 的 `buildStampClasses` 与
`AgentFreshness.STAMP_CLASSES` 必须一致）。

两种可加载形态各写一份：jar 由 `shadowJar`/`jar` 的 `doLast` 在归档生成后**追加** stamp 条目（relocation 在
`shadowJar` 内部完成，只有归档存在后才知道 post 字节）；解包目录（Gradle 探针 classpath 解析出来的形态）由
`writeBuildStamp`（`classes` 的 finalizer）写进 `core/build/classes/java/main/META-INF/remold-build-stamp`。
守卫：`./gradlew :core:verifyAgentBuildStamp`（挂 `check`）校验"stamp 描述的就是这个 jar + 当前源码"，并且用一份
被篡改的 stamp 做负向对照，防止守卫空转。既有 `verifyReleaseAgentHasNoTestSeam` 保持全绿（stamp 条目既不含
seam 类名也不含 arming 字符串）。

**为什么不是 relocation-aware 等值比对**：那是在猜"两份文件是否等价"。否证过程见 §2 之前的旧读数——把
`remold/internal/asm` 还原回 `org/objectweb/asm` 后整段字节仍不等（`shadowJar` 还重排常量池、改写
`InnerClasses`/`BootstrapMethods`），于是只能退到"规范文本"，而规范文本**不含指令流**：往 `InitFix.transformNow`
头部插一条 `NOP`，raw 从 `0574bd32ef22` 变 `fb5ab39bf417`，规范摘要**不变**（本批 `reverse-control.sh` 的
`craft.canonicalUnchanged=true`）。stamp 直接记录产物字节的 sha256 与源码指纹，不需要猜等价性。

## 2. 判定：三条互相独立的轴 + 三分

| 轴 | 两侧 | 命中即 |
|:--|:--|:--|
| `product` | 产物自带字节 vs stamp 记录的该形态哈希（jar 用 `post`、目录用 `pre`） | `STALE(product)` |
| `build-output` | stamp 记录的 `pre` vs **当前** `core/build/classes/java/main` 字节 | `STALE(build-output)` |
| `sources` | stamp 的源码指纹 vs **当前**工作区源码指纹 | `STALE(sources)` |

| 判定 | 含义 | 调用方必须怎么用 |
|:--|:--|:--|
| `FRESH` | 三条轴全过 | 可以继续 |
| `STALE` | 至少一条轴不符 —— 真的陈旧 / 被替换 / 被改写 | 必须报失败 |
| `INCONCLUSIVE` | 定位不到产物、读不到 stamp、形态不符、取不到权威侧（构建输出或源码指纹） | **不算通过**（`isFresh()==false`） |

两类失败的边界（本批明确口径）：**读不到**（定位不到产物 / 读不了产物 / 没有 stamp 条目）→ `INCONCLUSIVE`；
**读到了但对不上**（stamp 在，字节或源码指纹不符）→ `STALE`。两者都**不是** PASS；`jar-replaced` 这类"换成别的
构建"因此落在 `STALE` 而不是 `INCONCLUSIVE`，而"stamp 被剥掉的 jar"落在 `INCONCLUSIVE`——两条都有独立读数
（§4 的 `unknown-product` 行）。

`stamp.git.sha` 与当前 HEAD 不一致**不判红**（只作读数）：文档/其它模块的提交不会改变 core 的字节，真正的权威是
`stamp.sources.fingerprint`。规范文本比对（旧判据）保留为**诊断读数**，不参与判定（见 §4 的 `canonical` 列）。

## 3. 怎么证明读的是"加载产物"，而不是磁盘上的 jar 路径

1. **首选 `CodeSource`**：`remold.RemoldAgent.class.getProtectionDomain().getCodeSource().getLocation()`。这是定义
   该类的加载器给出的一手事实。
2. **`CodeSource` 为 null 时的回退**（本仓库的常态）：`core/src/remold/AgentBootstrap.java` 把运行中的 agent JAR
   追加到 **bootstrap** 搜索路径并用 bootstrap loader 加载 `RemoldAgent`（见其 javadoc），bootstrap 定义的类没有
   `CodeSource`。此时取 JVM 启动参数里的 `-javaagent:` 条目（`RuntimeMXBean.getInputArguments()`）——运行期事实，
   **带唯一性要求**：恰好一个候选 JAR 内含 `remold/RemoldAgent.class` 才算数，否则 `via=ambiguous`。
3. 两处都取不到 / 不唯一 → `INCONCLUSIVE`。

实测（本批）：

| 场景 | 读数 |
|:--|:--|
| 载体里 `-cp` 直接放 agent jar（无 `-javaagent`） | `loaded product=…/core/build/libs/remold-agent.jar (via code-source)` |
| Gradle `JavaExec` 探针（`-javaagent:…/remold-agent.jar`，core 类由 bootstrap 定义） | `loaded product=…/remold-agent.jar (via javaagent)`；`stamp=FRESH canonical=FRESH`（`:tests:nestedAnonHostOldSideProbe`、`:tests:typeChangedFieldResetProbe` 均绿，前者 `passed=15 failed=0`） |
| 另一个类加载器真的加载了别的产物（`wrong-product-loaded` 行） | 该 `Class` 的 `CodeSource` 指向 `other-build.jar`（形态自证），门判 `STALE(build-output,sources)` |
| 产物定位不到 | `INCONCLUSIVE(product-unknown)` |

## 4. 八行读数（`run.sh --strict`，JBR 21.0.8，HEAD `2868c03`，`stamp.sources.fingerprint=31dfe4df…`）

| 行 | 构造（全部在子 JVM 里现场造） | 判定 `stamp` | 诊断 `canonical` | checks |
|:--|:--|:--|:--|:--|
| `relocated-jar` | 正常发行 jar（relocation 已生效） | **FRESH**（`match`） | FRESH | 5 |
| `source-newer-than-jar` | 自洽 jar，但 stamp 记的是**改源码之前**的 `sha`/源码指纹 | `STALE(sources)` | **FRESH** | 3 |
| `jar-rebuilt-stale-content` | jar 重建过，但 stamp 的 `pre` 指向一份**陈旧 classes** | `STALE(build-output)` | **FRESH** | 3 |
| `jar-replaced` | 整份产物换成别的构建（类内容也换、stamp 与自身自洽） | `STALE(build-output,sources)` | STALE | 3 |
| `wrong-product-loaded` | 别加载器真加载了另一份产物 | `STALE(build-output,sources)` | — | 3 |
| `unknown-product` | 无产物 / 路径不存在 / stamp 被剥掉 / 无 stamp 的目录 | `INCONCLUSIVE(product-unknown)` | INCONCLUSIVE | 6 |
| `stale-stamp`（新增） | jar 字节是本轮的，stamp 却是别的构建的 | `STALE(product)` | **FRESH** | 4 |
| `raw-byte-control` | 对照：raw 字节确实不等 | FRESH（`match`） | FRESH | 3 |

退出码：全行与声明一致 → `0`；任一行不符 → `1`；前置不成立（无 JBR / 无产物 / 产物无 stamp / 探针不编译）→ `3`。
`--strict` 下 `INCONCLUSIVE` 不算通过。

`relocated-jar` 之外的 7 行里，`canonical` 列与 `stamp` 列的分歧就是旧判据的边界：**规范文本看不见方法体、也
看不见源码时间线**，所以它在 `source-newer-than-jar`、`jar-rebuilt-stale-content`、`stale-stamp` 三行上都是
`FRESH`——旧门会放行这三种形态。

## 5. 反向对照（主证据，进程级，一产物一个 JVM）

`reverse-control.sh` 不复用 Gradle（避免"顺手重建"掩盖陈旧产物），每个产物一个独立 JVM：

| # | 产物 | `stamp` | `canonical` | reason | 退出码 |
|:--|:--|:--|:--|:--|:--|
| 1 | 本构建刚产出的 jar | `FRESH` | FRESH | `match` | 0 |
| 2 | 同一份 jar，**只改一个方法体**（stamp 原样保留） | `STALE` | **FRESH** | `product` | 1 |
| 3 | 同一份 jar，**剥掉 stamp 条目** | `INCONCLUSIVE` | FRESH | `stamp-missing` | 2 |

**归因读数**（第 2 例）：`craft.original.raw=0574bd32ef22`、`craft.bodyEdited.raw=fb5ab39bf417`、
`craft.canonicalUnchanged=true`。也就是说：

- 该产物在**旧判据**（规范文本）下是 `FRESH`——旧门会放行；
- 红只可能来自 stamp 的 `product` 轴（`stale.readout.product.remold/ref/InitFix.class` 与
  `stale.readout.stamp.class.remold/ref/InitFix.class.expected` 不等），不是被更弱的门先拒；
- 第 3 例把"读不到"钉在 `INCONCLUSIVE` 而不是 `STALE`/PASS，且 `isFresh()==false`。

## 6. 回扫旧账

前置缺陷（先说清楚，否则下表会被误读）：`tests/adversarial/mixin-capture` 的 `legal-baseline` / `reject-only` /
`reject-then-legal` 三行在**基线提交**上就是红的（`5` 条失败：`redefineDynamic=true`，布局门没有拒绝删除方法的
候选）。把本批改动全部 `git stash` 后用基线 `core/build.gradle` 重建（`agent.jar sha256=56be924d…`）再跑，同一组
失败、同一行计数——**与本批无关**。因此 M1/M3 的重跑改用同一载体里**基线为 GREEN** 的 `capture-lifecycle` 行，
它的两条断言正好对应两处注入点（"一个候选恰好一次 redefine"、"队列排空"）。

| 旧账 | 注入（本批重放） | 重跑结果 | 与旧结论 | 是否需降级 |
|:--|:--|:--|:--|:--|
| INV3 **M1**（旧账：killed，红在"恰好一次 redefine"） | 删掉 `flushPendingTargets` 里的 `PENDING.clear()` | `capture-lifecycle` 基线 exit 0 → 变异 exit 1（`mut-…e821`） | 一致（仍 killed） | **否** |
| INV3 **M3**（旧账：killed，红在"delta=2"） | `batch.addAll(PENDING)` 重复追加 | `capture-lifecycle` 基线 exit 0 → 变异 exit 1（`mut-…8c15`） | 判定一致（killed），**变红断言不同** | **否**（但旧账的"delta=2"描述不再成立，见下） |
| PR **#118**（旧账：2 用例改红） | 把空 `else if` 分支重新插回 `MixinHotSwap.flushPendingTargets` | 基线 exit 0（`DeadBranchReachabilityTest`）→ 变异 `2 tests completed, 2 failed`（`mut-…a98d`） | 一致（逐字相同读数） | **否** |

细节读数：

- M1 变红断言：`check.7 FAIL: the capture list is drained after the rounds ([mxat.app.Target]{})`，
  `pending.after=[mxat.app.Target]`。
- M3 变红断言：**同一条** `check.7`（重复项让队列在 flush 后重新被填），而 `new.redefinitions` 的 delta 仍是 `1`
  ——重复的第二次重织入被产品层的 no-op 短路吸收（旧账的 M2 已记录同一机制）。所以旧账对 M3 的"delta=2"描述
  **不再复现**，但"该变异会被门挡住"这一结论成立。
- "变异真的被加载"的证明（本批额外加的读数，因为这两条变异在 `plugin-mixin`，不在 stamp 覆盖范围）：强制
  `:plugin-mixin:compileJava --rerun-tasks` 后比对产物 sha —— 基线 `MixinHotSwap.class=85579cc08709…`，
  M1=`f1f23f8acc1b…`，M3=`b65422b222ac…`，还原后回到 `85579cc08709…`（字节一致）。
- Gradle 侧观测到一个**工具风险**：一次 `:plugin-mixin:classes` 对"内容已改"的源文件报 `UP-TO-DATE`
  （`--no-daemon`/`--rerun-tasks` 下才重编）。因此凡是依赖 Gradle 重编的击杀证据，本批一律先强制重编并核对产物
  sha，否则"击杀"可能是跑到了旧类。

**关于"要不要降级旧结论"**：三条旧结论重跑后都仍然 killed，**不降级**。但它们的证据强度不同——#118 是逐字复现；
M1/M3 是"判定一致、变红断言被换成同一载体另一行"。这不是降格：M1/M3 旧结论当年记录的变红行现在在基线就红，
无法再作为判据，换行是**唯一可行**的重放方式，且换行后的断言直接对应注入点。

## 7. 残余面（进 [`docs/status.md`](../status.md) 风险 39）

1. **stamp 只覆盖 core（含 `api` 源码指纹）**：`plugin-mixin` / `plugin-arc` / `plugin-forge` / `plugin-fabric` /
   `gradle-plugin` 的产物没有 stamp，M1/M3 这类"变异落在插件模块"的情形仍只能靠"重编产物 sha 变化"作证明。
   `AgentFreshness.STAMP_CLASSES` 之外的 core 类也只有源码指纹兜底（比旧的 3 类规范文本覆盖更宽，但仍不是全类清单）。
2. **判定不看源码时间戳、只看内容**：内容相同即 FRESH——这是刻意的（时间戳受复制/检出影响），但意味着"源码被改又
   改回原文"不会再被标记。
3. **`stamp.git.sha` 不参与判定**：文档类提交后不会判红；需要"必须同 commit"的严格语义时，本门不提供。
4. **jar 字节无法按历史固定 sha256 比对**：stamp 刻意不含 `built.at`（墙钟字段会让同输入两次构建的产物不同），但含
   git 状态（`sha`/`branch`/`dirty`）与源码指纹，跨提交/跨工作区构建的 `remold-agent.jar` sha256 必然不同；比对产物
   请用 stamp 的 `post` 哈希。
5. `-javaagent` 回退依赖"候选 jar 里含 `remold/RemoldAgent.class`"这一事实判断；同一 JVM 挂了两个都含 agent 类的
   agent 时判 `INCONCLUSIVE(ambiguous)`（宁可不算通过）。
6. 门本身仍是**前置断言**：它只回答"我跑的是这份产物吗"，不回答"这份产物的行为对不对"。

## 8. 复现

```bash
./gradlew :core:shadowJar :tests:compileJava
bash tests/adversarial/agent-freshness/run.sh --strict                 # 8 行
bash tests/adversarial/agent-freshness/run.sh --strict --only stale-stamp
bash tests/adversarial/agent-freshness/run.sh --list-modes
bash tests/adversarial/agent-freshness/reverse-control.sh              # 3 例反向对照
bash tests/adversarial/agent-freshness/mutation-check.sh               # 判定本身的两处变异
./gradlew :core:verifyAgentBuildStamp                                  # stamp 守卫（含负向对照）
```

现场：`tests/adversarial/agent-freshness/results/logs/<row>.log`（每行一份 `OBS …` 读数）、
`results/logs/rc-*.log`（反向对照）。回扫的原始日志在战役台账
`.battle/campaigns/battle-20261202073238-116f/evidence/logs/`。
