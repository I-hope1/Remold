# 插件产物身份：判定门、验收矩阵与载体接线

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 战役 `battle-20261205055910-a138` 批次 I4，基线 `feat/plugin-stamp-impl`。被测对象是**产物身份判定门**：
> 它是否判 `plugin-mixin` 这份产物、是否按 JVM 真正加载的那份字节判、以及四个载体是否都走同一套判定。
> 本批所有结论都来自 `tests/adversarial/plugin-stamp/run.sh` 的一轮完整运行（14 行 + 接线行），
> 每一行都同时打印**判定**与**独立 Oracle**；Oracle 从不调用判定器（stamp 文本 grep、ZIP 条目枚举、
> 单条目 sha256、`CodeSource`/资源 URL 字符串）。

## 1. 实现落点

**生产侧**（`plugin-mixin/build.gradle`，本批新增目录形态）：

| 任务 | 作用 | 关键接线 |
|:--|:--|:--|
| `generatePluginStamp` | 写 `<stampDir>/META-INF/remold-build-stamp`（`form=jar`） | `dependsOn compileJava`；inputs = schema / productId / git sha·short·dirty / sourcesFingerprint / sourcesManifest / 源码树 / 编译输出；`outputs.dir(stampDir)` |
| `writePluginDirStamp` | 写 `build/classes/java/main/META-INF/remold-build-stamp`（`form=dir`） | `dependsOn generatePluginStamp`；**是 `jar` 的依赖而不是 `classes` 的 finalizer**——finalizer 在 `classes` UP-TO-DATE 时不会运行，目录形态产物就永远没有 stamp |
| `jar` | 只带 `form=jar` 的那一份 | `exclude { it.file.absolutePath == 目录形态 stamp }`（按绝对路径相等排除，不按路径前缀，避免连资源那份一起排掉） |
| `verifyPluginStamp` | 重新枚举最终 JAR 复核 | `dependsOn jar`；inputs 含 stamp 文件与归档本身 |
| `check` / `assemble` / `publish*` | 不能绕过验证 | 各自 `dependsOn verifyPluginStamp` |

**stamp 字段**（实测 58 行）：`stamp.schema=1`、`stamp.product.id=plugin-mixin`、`stamp.form=jar`、
`stamp.git.sha|short|dirty`、`stamp.sources.fingerprint`、`stamp.sources.manifest`、
`stamp.product.entries.sha256`、`stamp.classes.count=24` + 24 组 `stamp.class.<path>.pre/.post`；**无 `stamp.built.at`**。

**三条规范化必须与生产侧逐字节一致**（本批修掉了三处不一致，见 §5 第 3 类）：

| 轴 | 规范化 | 覆盖范围 |
|:--|:--|:--|
| `sources.fingerprint` | 每条 `path NUL contentSha LF`，按整条排序后拼接再 sha256 | 插件：`plugin-mixin/src/**` + `plugin-mixin/build.gradle` + `settings.gradle`；agent：`api/src` + `core/src` |
| `sources.manifest` | `count=<N>\n` + 排序后的路径各一行 | 同上（与 fingerprint 独立：一个答"哪些文件"、一个答"哪些字节"） |
| `product.entries.sha256` | 每条 `path NUL contentSha LF`，排序拼接再 sha256 | 产物内全部文件条目，**排除 stamp 自身与 `META-INF/MANIFEST.MF`**（归档任务在 stamp 之后才写 manifest，任何 stamp 都不可能覆盖它；改由 `verifyPluginStamp` 检查 `Remold-Plugin-Class` / `Remold-Plugin-Name` 两个属性） |

**轴归属**：`product.id` 缺失 ⇒ `INCONCLUSIVE(product-id-missing)`；`product.id` 不符 ⇒ `STALE(product)`；
`product.entries` 不符或声明类缺失 ⇒ `STALE(product)`；`manifest` 不符 ⇒ `STALE(sources)`；
`fingerprint` 不符 ⇒ `STALE(sources)`。

**目录形态的定位**：`resolveResourceContainer` 把 `file:` 协议的类资源 URL 归约到 classpath 根。
不归约时 `CodeSource` 是目录、资源 URL 是类文件，两者永不相等 ⇒ 任何**目录形态**插件都判 `ambiguous`
（本批实测到：`via=ambiguous`、`origin=unknown`、`verdict=INCONCLUSIVE`）。

## 2. 验收矩阵（`bash tests/adversarial/plugin-stamp/run.sh`）

| 行 | 场景 | 命令（构造） | 退出码 | 独立 Oracle 读数 | 判定 |
|:--|:--|:--|:--|:--|:--|
| row0 | **干净产物先行**（门自身对照） | `judge plugin <jar>` / `judge plugin <classes>` / `judge agent <jar>` | 0 | 三者 `FRESH` | 门在干净产物上是对的，下面的行才有意义 |
| row1 | JAR 正常 | `judge plugin <jar>` | 0 | `entrysha remold/mixin/MixinHotSwap.class` = `85579cc08709f7f2…` = stamp 的 `.post` = 判定的 `product.<anchor>` | `FRESH` |
| row2 | classes 目录正常 | `judge plugin build/classes/java/main` | 0 | 目录内 stamp `stamp.form=dir`、条目 sha `85579cc08709…` | `FRESH` |
| row3 | 源码更新、产物未重建 | 追加一行注释后判旧 jar | 0（判定为红） | jar 内 `stamp.sources.fingerprint` 与编辑前**完全相同** | `STALE(sources)` |
| row4 | 同路径换另一份产物 | 换入 agent jar 的 `RemoldAgent.class` 字节、保留本产物 stamp | 0 | 条目 sha `bf0fb1bcadf1884c…` ≠ stamp 的 `.post` | `STALE(product)` |
| row5 | stamp 缺失 | 删掉 `META-INF/remold-build-stamp` 条目 | 0 | `stamp.present=false` | `INCONCLUSIVE(stamp-missing)` |
| row6 | `product.id` 缺失 | 去掉 `stamp.product.id=` 行 | 0 | 该键计数 **0** | `INCONCLUSIVE(product-id-missing)` |
| row7 | `product.id` 不符 | 改写成 `stamp.product.id=agent` | 0 | 字面值 `agent` | `STALE(product)` |
| row8 | 任一 class 被替换 | 换掉 anchor 条目字节 | 0 | 条目 sha `a1eb4b2346329c54…` ≠ `.post` | `STALE(product)` |
| row9 | 条目集合变化 | 9a 增 `META-INF/i4-extra.txt`；9b 删 `MixinHotswapPlugin.class` | 0 | entries 摘要 `ccae5d2ecad1…` ≠ stamp 的 `cf434e22…`，**且逐类哈希全部仍相符** | `STALE(product)`（两行都是） |
| row10 | 旧 agent stamp（无 `product.id`） | 去掉 agent jar 的 `stamp.product.id=` 行 | 0 | 旧键计数 0；未改动的真 jar 判 `FRESH` | `INCONCLUSIVE`（预期升级红，见 §3） |
| row11 | 实际加载来源与字节一致 | `-javaagent:agent.jar -Dremold.plugin.jars=<plugin.jar>` 跑真 JVM | 0 | `codeSource`、资源 URL、`plugin.origin`、条目 sha **四者同源**（4/4） | `FRESH` |
| row12 | UP-TO-DATE 与仅 SHA 变化 | 第二轮 `:plugin-mixin:jar`；再空提交只改 SHA | 0 | 第二轮 `jar` UP-TO-DATE 且 jar sha256 不变；空提交后 `generatePluginStamp` 重跑、`stamp.git.sha` = 新 HEAD | 两半都成立 |
| row13 | `check`/`assemble` 不可绕过 | ①`check :assemble` ②篡改 jar + `verifyPluginStamp -x jar` ③去掉 `resources.srcDir` 后 `check` | ①0 ②1 ③1 | ①输出含 `verifyPluginStamp` ②`does not match the archive`（2 处） ③`carries no META-INF/remold-build-stamp`；控制后重建再判 `FRESH` | 接线成立且控制无残留 |
| wiring | 载体接线 | `CarrierStampGate` 四组 | 0 | 有插件：`mixin-capture` FRESH；**无插件**：`mixin-capture` INCONCLUSIVE、`agent-freshness` FRESH | 与 `REQUIRED_PRODUCTS` 一致 |

整轮读数：`rows=14 red=0`、`PLUGIN-STAMP-OK`、载体 exit 0；entries 摘要 `cf434e22a4cee492…`（24 类）、
agent jar sha256 `cead4e53070f1d50…`。插件 jar 的 sha256 随 `stamp.git.dirty` 变化（stamp 里带 git 状态），
所以它是"哪一次构建"的读数而不是常量：本轮两次运行分别是 `eef5042d136cb014…`（干净树）与
`bfb76374cfb1bc2b…`（工作区有未提交改动）。

## 3. 预期升级红（改动前的产物）

改动前构建的产物没有 `stamp.product.id`，按设计判 `INCONCLUSIVE`——**这是升级窗口的预期读数，不是回归**。

| 构造 | 读数 | 说明 |
|:--|:--|:--|
| 去掉 agent jar 的 `stamp.product.id=` 行（等价于改动前的 agent 产物） | `INCONCLUSIVE`，`product-id-missing` 计数 0 | 同一份字节未改动时判 `FRESH`（row10 的对照读数） |
| 去掉插件 jar 的同一行 | `INCONCLUSIVE`（row6） | 插件侧同理 |
| 真实改动前的旧 jar | **未取到**：本工作树没有保留改动前的产物，旧 jar 只能由"删掉该行"构造 | 缺口见 §6 |

判定语义上"缺失 ≠ 不符"必须分开：缺失 ⇒ 无法归属到任何产品 ⇒ `INCONCLUSIVE`（不放行）；
不符 ⇒ 确定是别的产品 ⇒ `STALE(product)`。合并两者会把一次升级窗口报成一串 `STALE`。

## 4. 载体接线与 `REQUIRED_PRODUCTS`

| 载体 | `REQUIRED_PRODUCTS` | 判定入口 | 本轮实测 |
|:--|:--|:--|:--|
| `mixin-capture` | `agent, plugin-mixin` | `AgentFreshness.checkRequiredProducts("mixin-capture", ws)`（由 `MixinCaptureProbe.gate()` 调用） | 预检 `FRESH`，`via=javaagent/both`，`plugin.origin=plugin-mixin/build/classes/java/main`；四模式 exit 0 |
| `agent-freshness` | `agent` | `CarrierStampGate preflight agent-freshness` | 预检 `FRESH (agent)`，载体 exit 0 |
| `pending-lifecycle` | `agent` | `CarrierStampGate preflight pending-lifecycle` | `stamp.verdict=FRESH reason=agent`，15 行 worst=0，exit 0 |
| `r42-reader-coverage` | `agent` | `CarrierStampGate preflight r42-reader-coverage` | `R42-COVERAGE OK`，exit 0 |

**只有一套判定实现**：`tests/src/CarrierStampGate.java` 是唯一入口，判定体仍是 `tests/src/AgentFreshness.java`。
本批删掉了 `r42-reader-coverage/src/StampGate.java` 与 `pending-lifecycle/src/StampGate.java` 两份**逐行相同的副本**
（此前两文件仅 javadoc 一行不同）；`mixin-capture` 的 `gate()` 与 `agent-freshness` 的 `unzip -l` 预检也改为调用它。

**插件缺失时的行为**（wiring 行实测）：`mixin-capture` ⇒ `INCONCLUSIVE`（插件是它的必要产物：它的行就是在测插件字节）；
`agent-freshness` / `pending-lifecycle` / `r42-reader-coverage` ⇒ 不受影响（`FRESH`，exit 0）。

## 5. mixin-capture 四模式重跑（旧结论不追认）

命令：`bash tests/adversarial/mixin-capture/run.sh`（真 JBR 21.0.8，本轮实际产物）。

| 模式 | 本轮退出码 | 本轮读数 | 旧文档（`18`/`24`/`25`）记录 |
|:--|:--|:--|:--|
| `legal-baseline` | 0 | `GREEN` / `OK(matched)` | RED（"拒绝面构造不出来"，风险 41/42） |
| `reject-only` | 0 | `GREEN` / `OK(matched)` | RED（同上） |
| `reject-then-legal` | 0 | `GREEN` / `OK(matched)` | RED（同上） |
| `capture-lifecycle` | 0 | `GREEN` / `OK(matched)` | GREEN（`OK(matched)`） |

预检读数：`artefacts: agent.jar sha256=cead4e53070f1d50 stamp=FRESH via=javaagent/both`——**两个产物都被判**，
`plugin.origin` 指向 `plugin-mixin/build/classes/java/main`，`gate.plugin.artifact.class.entry.sha256` 有值。

**按三类登记**（干净产物先行已在 `run.sh` 第 0 步，四类产物 `FRESH`，故不存在第 3 类）：

1. **旧结论当时未被证明**：`legal-baseline` / `reject-only` / `reject-then-legal` 三条在旧文档里是 RED，
   原因是"拒绝面构造不出来"（风险 41/42），不是"产物身份不可判"。因此那三条旧结论**降级为未证实**，
   本轮 GREEN 是**新读数**，不构成对旧结论的追认。已观测的候选原因：此后合入的 reader-scan fail-closed 修复
   （`c3f2349`、`dfa0ac4`）正是让拒绝路径可达的那类改动。**推断（未证）**：要证明因果需在修复前的 commit 上
   重跑同一载体，本批未做。
2. **旧结论成立、只缺产物身份**：`capture-lifecycle` 的 GREEN 与旧文档一致，本轮补记了产物身份
   （两个 stamp 读数 + 条目 sha256），结论不变。
3. **门自身误判**：本批确实发生过，且是在跑载体**之前**由 row0 抓出来的（三处规范化不一致 + 目录形态
   `ambiguous` + 构建输出目录写死 agent 侧），已修；修好后干净产物 `FRESH`，才允许判历史结论。

## 6. 未覆盖项

- **JBR 17**：本轮只在 `/opt/idea/jbr`（21.0.8）上跑；JBR 17 / 25、DCEVM 未覆盖，不得推导为通过。
- **真宿主**：Fabric / NeoForge / Sponge 真机未跑；本轮是合成宿主（`mixin-capture` 的 test service）。
- **多副本真机**：同一插件 jar 被两个 classloader 各加载一份的场景未构造；判据（容器位置唯一性）只在
  "唯一/两份不同位置"的合成情形下验证过。
- **`stamp.form=dir` 与资源共存**：插件目前没有 `src/main/resources`，所以目录形态产物是 class-only；
  一旦加资源，目录形态的条目集合会与 jar 形态出现真实差异，届时需要重新登记（本批只保证"同一套规范化"）。
- **`publish` 真跑**：只做了 `dependsOn` 接线，未执行 `publishToMavenLocal`（会写 `~/.m2`）。
- **改动前的真实旧 jar**：本工作树没有保留，§3 的升级红是用"删掉 `product.id` 行"构造的。
- **四行 GREEN 的因果**：见 §5 第 1 类，未在修复前的 commit 上重跑。

## 7. 复现

```bash
./gradlew :core:shadowJar :plugin-mixin:jar          # 重建两个产物（run.sh 第 0 步也会做）
bash tests/adversarial/plugin-stamp/run.sh           # 14 行 + 接线行；退出码 0 = 每行都与 Oracle 一致
bash tests/adversarial/plugin-stamp/run.sh --strict  # 同上，且任何"未取到"的行也算失败
bash tests/adversarial/mixin-capture/run.sh          # 四模式（双产物预检）
bash tests/adversarial/agent-freshness/run.sh        # 仅 agent
bash tests/adversarial/pending-lifecycle/run.sh      # 仅 agent
bash tests/adversarial/r42-reader-coverage/run.sh    # 仅 agent
```
