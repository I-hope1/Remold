# MX-INV-3 / R2 基线：当前产物重建 + 三主场景 + M1/M3 重跑

> **文档类型**：实测记录（只登记读数与判据；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批在 `feat/mxin3-r2` @ `ebcb3ab` 的隔离 worktree 上重跑，**不改产品代码/构建脚本/载体脚本**（变异轮按原字节恢复）。
> **旧结论不追认**：`docs/adversarial/25-mx-inv3-mutations.md` 里的 KILLED / SURVIVED 在本文件中只作为**历史记录**引用（§5），
> 只有在**当前产物**上重跑得到的读数才写成当前证据。

## 0. 产物指纹（本轮全部读数的归属，先于一切结论）

**指纹 = 两条 stamp 的身份轴**，不是文件哈希（理由见 §1.4）：

```
agent        : product.id=agent        git.sha=ebcb3ab496b6f05656b372d8af40314f9680e8d8   sources.fingerprint=5dc52f9a326278f48cbc80f3e11a4562f311750c7321a45e28fde6a311fe2098   classes.count=2
plugin-mixin : product.id=plugin-mixin git.sha=ebcb3ab496b6f05656b372d8af40314f9680e8d8   sources.fingerprint=9b9369a6b108d863b713fbb84c2591887707fe582a82a98c17f92a2bd1aee476
               sources.manifest=955206a0b64460a2d560b4051c946825eb6b5047dd2d6ecd5fd469ef984ee22b
               product.entries.sha256=cf434e22a4cee4925c2e6e7f9e56c35a9181cee86e3cf57b3096a0b9a4bbdec4   classes.count=24
锚类         : remold/mixin/MixinHotSwap.class 条目字节 sha256=85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c  (33 914 B)
```

**§2 的三主场景与 §3/§4 的变异三轮全部在这条指纹下跑完**；下文凡出现别的哈希，都写明它属于哪一轮、为什么不可与主指纹比对。

## 1. 产物身份

### 1.1 两条 stamp 的身份读数（实测，`unzip -p … META-INF/remold-build-stamp`）

| 轴 | agent（`core/build/libs/remold-agent.jar`） | plugin-mixin（`plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar`） |
|:--|:--|:--|
| `stamp.product.id` | **`agent`** | **`plugin-mixin`** |
| `stamp.schema` | 1 | 1 |
| `stamp.form` | `jar` | `jar`（classes 目录侧的同一份写 `dir`，见 §1.3） |
| `stamp.git.sha` | `ebcb3ab4…e8d8` | `ebcb3ab4…e8d8` |
| `stamp.built.at` | **缺席**（`grep -c built.at` = **0**） | **缺席**（`grep -c built.at` = **0**） |
| `stamp.sources.fingerprint` | `5dc52f9a…2098` | `9b9369a6…e476` |
| `stamp.sources.manifest` | 无此键 | `955206a0…ee22b` |
| `stamp.product.entries.sha256` | 无此键 | **`cf434e22…dec4`** |
| `stamp.classes.count` | 2 | **24** |
| `stamp.class.*` 行数 | 4（2 类 × pre/post） | **48**（24 类 × pre/post） |

两个 `built.at` 都缺席，与 R2 的裁决一致（构建时刻不进产物）。插件侧 24 个类全部带 `pre`/`post`；
当前插件**无 relocation**，故 `pre == post`（例如锚类两侧同为 `85579cc0…214c`）。

### 1.2 锚类条目哈希：stamp / 产物字节 / 门读数三方对齐

| 来源 | 读数 |
|:--|:--|
| stamp 内 `stamp.class.remold/mixin/MixinHotSwap.class.post` | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` |
| **自行重算**：`unzip -p <plugin.jar> remold/mixin/MixinHotSwap.class \| sha256sum` | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` |
| 载体门读数 `gate.reading.plugin-mixin.artifact.class.entry.sha256.remold/mixin/MixinHotSwap.class` | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` |

三方相同 ⇒ stamp 没有自说自话，判定器读到的就是产物里那份条目字节。

### 1.3 实际加载来源（实际定义来源，不是"以为的路径"）

| 产物 | 实际来源 | 证据 |
|:--|:--|:--|
| agent | **jar**，`core/build/libs/remold-agent.jar`（`-javaagent` 注入） | `gate.product = …/core/build/libs/remold-agent.jar`、`gate.via = javaagent/both`、`stamp.form=jar` |
| plugin-mixin | **classes 目录**，`plugin-mixin/build/classes/java/main` | `gate.plugin.origin = …/plugin-mixin/build/classes/java/main`、`gate.reading.plugin-mixin.product.form = directory`、`stamp.form = dir` |

即：本轮的插件产物形态是**目录**，插件 JAR 虽然也构建了，但**不在加载路径上**。这与 X1/A5 的结论一致——
谁是生效产物由位置决定，`-Dremold.plugin.jars` 与"我们构建了哪个 jar"都不能作为判定输入。

### 1.4 为什么指纹用 stamp 轴而不是文件哈希（本轮实测到的反例）

**agent jar 不可字节复现**：同一棵干净树、同一 HEAD，两次 `./gradlew :core:shadowJar --rerun` 得到**不同**的 jar：

| 轮次 | agent jar sha256（前 16 位） | stamp `git.dirty` |
|:--|:--|:--|
| 本批首次构建（07:20，干净树） | `fe9b8a0e6510a2fc` | `false` |
| 变异 M1 轮内被重建（07:23，树因变异而脏） | `5a2bc814cd800c7c` | `true` |
| 干净树 `--rerun` 第 1 次 | `0e852b3f67b41dfc` | `false` |
| 干净树 `--rerun` 第 2 次 | `f9dddad88f678270` | `false` |

四次 `git.sha` 与 `sources.fingerprint` **完全相同**，jar 字节却不同 ⇒ **agent jar 的文件 sha256 不能当产物身份**（`shadowJar` 打包不确定）。
**插件 JAR 相反是可复现的**：`17ea78145569720bb704e84061e781afe198c863218a07a0d2981ad77c153cbe` 在本批 3 次干净重建中逐字节相同。
因此本文指纹取 stamp 轴 + 锚类条目哈希；表格里出现的文件 sha 只表示"这一份文件"，不作为跨轮可比依据。

> 载体自报的 `artefacts: agent.jar sha256=…` 也是这样：**行判定（FRESH）来自 stamp，不来自那个哈希**。
> 本批 round-0（`fe9b8a0e`）与 round-2（`5a2bc814`）两次主场景读数都在，结论一致；按"指纹不同 ⇒ 各自成立"处理，不合并。

### 1.5 双检是否真的生效（读数，不是"已接线"）

| 读数 | 值 |
|:--|:--|
| `gate.carrier` | `mixin-capture` |
| `gate.required` | **`agent,plugin-mixin`** |
| `gate.verdict` / `gate.reason` | `FRESH` / `agent,plugin-mixin` |
| `gate.via` | `javaagent/both` |
| 两条产物各自的 `stamp.product.id` 读数 | `agent` / `plugin-mixin`（§1.1），且 `workspace.sources.fingerprint == stamp.sources.fingerprint` 两侧都成立 |
| 插件侧逐类读数 | `product.<class>` == `artifact.class.entry.sha256.<class>` == `stamp.class.<class>.expected` == `build.<class>`（24 组同形） |

⇒ 双检确实生效：**agent 与 plugin-mixin 两条产物都被单独判过**，任一条缺失/不新鲜都会让门拒绝（见 §1.6 的实证）。

### 1.6 一次如实记录的载体失败态：目录 stamp 被清掉 ⇒ 门判 INCONCLUSIVE ⇒ 载体 exit 3

在"恢复原字节后重建"的某个序列里，载体 `run.sh` 自带的构建（`./gradlew :core:shadowJar :plugin-mixin:classes :tests:compileJava`）
之后，`plugin-mixin/build/classes/java/main/META-INF/remold-build-stamp` **不存在了**，于是：

```
OBS preflight.gate.verdict = INCONCLUSIVE
OBS preflight.gate.reason  = agent,plugin-mixin
OBS preflight.gate.plugin.artifact.class.entry.sha256 = missing
INV3B-INCONCLUSIVE: loaded product is INCONCLUSIVE via javaagent/both (agent,plugin-mixin); refusing to judge bytes nobody can name
```

**两次实测都撞到这一态**：①恢复轮之后（`ev-20261205073547-da7d`，`run.sh --strict` **exit 3**）；②在两次
`:core:shadowJar --rerun` 之后（同一条 `--strict` 命令，同一 label，绿证据为 `ev-20261205073618-405f`）。两次都是
**`run.sh` 自带的构建重跑了 `compileJava`**、而这次调用里没有 `:plugin-mixin:writePluginDirStamp`。

成因（读 `plugin-mixin/build.gradle` 得到，非推测）：`writePluginDirStamp` **不声明 output**，且只被 `jar` 依赖，
`classes` 不依赖它；源文件 mtime 变新使 `compileJava` 重跑时，它写进 `build/classes/java/main` 的这枚 undeclared 文件
被 Gradle 清掉，而 `:plugin-mixin:classes` 不会重写它。

**载体行为的判定**：门与载体的 fail-closed 是**正确**的（判不了就拒绝，exit 3，不猜）；**不正确的是构建侧的保障**——
"跑 `:plugin-mixin:classes`"并不能保证目录形态产物带 stamp。本批**不改载体**（N2 的写域），处理方式是：
每次重编译都在**同一次** gradle 调用里带上 `:plugin-mixin:writePluginDirStamp`；重编译一旦交由载体自己的
`:plugin-mixin:classes` 完成，就会回到 exit 3。载体侧修复建议记在 §6。

## 2. 三主场景 + 会话恢复 + 全量（当前产物，指纹见 §0）

| 行 / 脚本 | 命令 | 退出码 | 行读数 |
|:--|:--|--:|:--|
| 仅合法 | `run.sh --only legal-baseline` | **0** | `legal-baseline green GREEN OK(matched)` |
| 仅拒绝 | `run.sh --only reject-only` | **0** | `reject-only green GREEN OK(matched)` |
| 拒绝后同会话合法恢复 | `run.sh --only reject-then-legal` | **0** | `reject-then-legal green GREEN OK(matched)` |
| 捕获生命周期 | `run.sh --only capture-lifecycle` | **0** | `capture-lifecycle green GREEN OK(matched)` |
| 会话恢复（JVM 层） | `session-recovery.sh` | **0** | `groups.judged=0 groups.contradicted=0`、`VERDICT PASS` |
| **全量 `--strict`** | `run.sh --strict` | **0** | 四行全 `GREEN OK(matched)`、`MIXIN-CAPTURE OK` |

`session-recovery.sh` 的同一会话证据：三个 row 各自 `session.bootCount=1`、`pid` 不同、`session.identity` 相同；
拒绝轮 `reader-scan: dangling=1` + `named-reader: (mxat.app.OutsideReader)` + `decision: LAYOUT-REJECT`；
行为 oracle 组 1/2/2b/3 全 PASS（`trace.loaded` 无 handler，`trace.legal`/`trace.recovered` 有 `handler@RETURN`）。

**与历史记录不同的一处**：`docs/adversarial/24`/`25` 记的 `run.sh --strict` 是 **exit 1（三行 RED，仅 `capture-lifecycle` GREEN）**，
本轮是 **exit 0（四行全 GREEN）**。这是**当前读数**，不与旧记录合并；成因本批**未取到**（没有逐 commit 追载体期望字符串的改动），
只登记"变了"这一事实（见 §5）。

## 3. M1（`flushPendingTargets` 不排空）—— 两个 Oracle 分开报

**变异**：删掉 `plugin-mixin/src/remold/mixin/MixinHotSwap.java` 中 `flushPendingTargets` 内的 `PENDING.clear();`（1 行删除，
`git diff --stat` = `1 file changed, 1 deletion(-)`）。

### 3.1 两个 Oracle 各自证明什么（先写能力，再写结论）

| Oracle | 它能看见的 | 它看不见的 |
|:--|:--|:--|
| `run.sh --only capture-lifecycle` | 载体**自己统计**"每个候选恰好一次 redefine"，即应用层的捕获次数账；队列没排空会让第二轮重复送同一候选 ⇒ 次数账对不上 | —（它正是为这类缺陷设计的） |
| `session-recovery.sh` | JVM 层终局：`redefineClasses` 对"与基线相同"的字节是 **no-op**，日志 `[DYNAMIC-REDEFINE] no-op: … equals the baseline`；拒绝轮 `1 -> 1`、恢复轮 `1 -> 2` | **看不见**"队列没排空"，因为重复送同一份候选在 JVM 层就是 no-op——结果正确，过程冗余 |

⇒ **一个 KILLED、一个 SURVIVED 不是矛盾**，而是同一属性在不同层上的可观测性差异：应用层看次数，JVM 层看终局。

### 3.2 三轮读数（同一指纹，§0）

| 轮次 | plugin jar sha256(前 16) | 锚类条目 sha256(前 16) | Oracle A `capture-lifecycle` | Oracle B `session-recovery.sh` |
|:--|:--|:--|:--|:--|
| 基线（§2） | `17ea78145569720b` | `85579cc08709f7f2` | **exit 0** / `GREEN OK(matched)` | **exit 0** / `VERDICT PASS` |
| **变异 M1** | `ecc27657718eb8c2` | **`f1f23f8acc1b18fc`** | **exit 1** / `capture-lifecycle green RED MISMATCH(UNMATCHED)` / `MIXIN-CAPTURE FAILED` | **exit 0** / `VERDICT PASS` / `groups.contradicted=0` |
| 恢复原字节后 | `17ea78145569720b`（= 基线） | `85579cc08709f7f2`（= 基线） | **exit 0** / `GREEN` | **exit 0** / `VERDICT PASS` |

- 变异轮锚类条目 sha 变了（`85579cc0…` → `f1f23f8a…`）⇒ 量到的确实是**新产物**，不是旧产物在跑。
- 三轮 agent jar 均为 `5a2bc814…`；插件 jar 基线/恢复两轮逐字节相同 ⇒ 归因成立（基线绿 → 变异红 → 恢复绿）。
- **结论（当前产物）**：M1 在 `capture-lifecycle` 下 **KILLED**；在 `session-recovery.sh` 下 **SURVIVED**。

## 4. M3（拒绝后保留不该保留的旧状态）

**变异**：把 `MixinHotSwap.java` 中 `if (MixinInnerClassHotSwap.isBlocked(name)) { MixinInnerClassHotSwap.clearBlocked(name); }`
的条件改成 `isBlocked(name) && false`（`clearBlocked` 永不执行；`git diff --stat` = `1 file changed, 1 insertion(+), 1 deletion(-)`）。

| 轮次 | plugin jar sha256(前 16) | 锚类条目 sha256(前 16) | Oracle A `reject-then-legal` | Oracle B `session-recovery.sh` |
|:--|:--|:--|:--|:--|
| 基线（§2） | `17ea78145569720b` | `85579cc08709f7f2` | **exit 0** / `GREEN OK(matched)` | **exit 0** / `VERDICT PASS` |
| **变异 M3** | `31f2fed6d13cb476` | **`097525df5a3e769c`** | **exit 0** / `GREEN OK(matched)` | **exit 0** / `VERDICT PASS` / `contradicted=0` |
| 恢复原字节后 | `17ea78145569720b`（= 基线） | `85579cc08709f7f2`（= 基线） | **exit 0** / `GREEN` | **exit 0** / `VERDICT PASS` |

- 产物确实变了（锚类 `85579cc0…` → `097525df…`），**两个 Oracle 仍然全绿** ⇒ **SURVIVED（弱测试）**，如实登记，不掩盖。
- 可解释的部分（读码得到，非实测）：本批夹具的拒绝来自**合成类闸门**的 `LAYOUT-REJECT`（`decision: LAYOUT-REJECT`、
  `reader-scan: dangling=1`），不经过 `MixinInnerClassHotSwap` 的 blocked 台账，故短路它不会被这两个场景触发。
- 同一变异的前一次尝试（未把 `writePluginDirStamp` 加进构建命令那轮）插件 jar 为 `512f0777…` 而锚类同为 `097525df…`：
  **受测字节相同、文件哈希不同**，差异不在被测代码上；成因未取到（该 jar 已被恢复轮覆盖），登记于 §6。

## 5. 历史 vs 当前（旧结论不追认）

| 项 | 历史记录（`docs/adversarial/25` 等） | 当前产物读数 | 变化 |
|:--|:--|:--|:--|
| M1 队列不排空 | batch-3 行 1：KILLED；§3 附注"同一变异单独用 `session-recovery.sh` 作 oracle 时 SURVIVED" | `capture-lifecycle` **KILLED**（exit 1）；`session-recovery.sh` **SURVIVED**（exit 0） | **一致**（依然取决于 oracle；本批把"各自能看见什么"写清在 §3.1） |
| M3 `clearBlocked` 短路 | batch-3 行 3：SURVIVED，理由"结构性不可达" | 两个 Oracle **SURVIVED**；产物确实变了（锚类 `097525df…`） | **一致**，但历史未给"产物确已改变"的读数；本轮补上 |
| `run.sh --strict` | `24` §80 / `25` §1：**exit 1**，三行 RED、仅 `capture-lifecycle` GREEN | **exit 0**，四行全 `GREEN OK(matched)` | **变了**；成因未取到（§6） |
| 编号含义 | `25` §3 的"M3"指**重复追加**变异，与本文 M3（`clearBlocked` 短路）**不是同一项** | 本文 M1/M3 = batch-3 行 1 与行 3 | 历史文档内部编号不一致，引用时必须带行号 |

**不追认的写法**：上表"一致"仅表示两次独立读数结论相同，不表示旧读数被本轮背书；旧读数对应的产物指纹已不可得。

## 6. 未取到 / 边界

| 项 | 状态 | 缺什么 |
|:--|:--|:--|
| `run.sh --strict` 由 exit 1 变 exit 0 的成因 | **未取到** | 未逐 commit 追载体"声明 vs 观测"期望字符串的改动；只知道当前四行都判 `OK(matched)` |
| M3 两次变异轮插件 jar 文件哈希不同（`512f0777…` vs `31f2fed6…`）而锚类相同 | **未取到** | 那两枚 jar 已被恢复轮覆盖；受测字节相同已由锚类 sha 证明，文件级差异来源未定位 |
| agent jar 不可复现的成因 | **未取到** | 只测到"同输入两次 `:core:shadowJar --rerun` 字节不同"，未定位是 `shadowJar` 的条目时间戳还是其它元数据 |
| 载体目录 stamp 被清的修复 | **未做（越界）** | 属 N2 写域。建议：`classes` 依赖 `writePluginDirStamp`，或把 dir stamp 声明为 `processResources` 的正式 output，使其参与 UP-TO-DATE 与清理 |
| JBR 17 | **未验证** | 环境阻塞与本批无关；本轮全部在 JBR 21.0.8（`/opt/idea/jbr`）上跑，不得用 21 冒充 17 |
| 真宿主（Fabric/Forge/NeoForge） | **未验证** | 只跑了 `mxat` 合成宿主服务 |
| 多目标候选（一个 mixin 同时影响两个宿主类） | **未验证** | 属另一成员在 `tests/adversarial/mx-inv3-r2/` 的夹具，本批未使用 |

## 7. 复现命令

```bash
cd <worktree>
export GRADLE_USER_HOME=$HOME/.gradle
# 产物（含目录形态 stamp —— 少了它载体门会判 INCONCLUSIVE 并 exit 3）
./gradlew :core:shadowJar :plugin-mixin:jar :plugin-mixin:writePluginDirStamp --console=plain -q
sha256sum core/build/libs/remold-agent.jar plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar
unzip -p plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar META-INF/remold-build-stamp | grep -E 'product.id|built.at|entries.sha256|MixinHotSwap.class'
unzip -p plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar remold/mixin/MixinHotSwap.class | sha256sum
# 三主场景 + 会话恢复 + 全量
bash tests/adversarial/mixin-capture/run.sh --only legal-baseline
bash tests/adversarial/mixin-capture/run.sh --only reject-only
bash tests/adversarial/mixin-capture/run.sh --only reject-then-legal
bash tests/adversarial/mixin-capture/run.sh --only capture-lifecycle
bash tests/adversarial/mixin-capture/session-recovery.sh
bash tests/adversarial/mixin-capture/run.sh --strict
# M1：删掉 flushPendingTargets 里的 PENDING.clear()；M3：isBlocked(name) && false
# 每轮变异后重建 + 记锚类 sha（须变）+ 跑 oracle + 按原字节恢复（git diff 必须干净）+ 重建 + 再跑基线
```
