# agent JAR 归档可复现性：两个写入者、三次构建、逐条目对账

> **文档类型**：实测记录（实现状态、验收证据与剩余风险见 [`docs/status.md`](../../docs/status.md)）

THREE-BUILD-SHAS r1=7eb9745e345b54d9e1a6380eb581cb1a13f82be0c719b3f3e4957a7c4f5e3ff8,r2=7eb9745e345b54d9e1a6380eb581cb1a13f82be0c719b3f3e4957a7c4f5e3ff8,r3=7eb9745e345b54d9e1a6380eb581cb1a13f82be0c719b3f3e4957a7c4f5e3ff8
VERDICT REPRODUCIBLE

## 1. 根因回顾：一个归档、两个写入者

上一批（[`45-agent-jar-repro.md`](45-agent-jar-repro.md)）已经把漂移钉在 ZIP 元数据层：606 个条目内容零差异、
`date_time` 每轮变。本批的读数**更正了它的机制归因**：

- **`AbstractArchiveTask` 的默认证伪**：Gradle 9.7.1 的默认已经是 `preserveFileTimestamps=false` /
  `reproducibleFileOrder=true`（§2 读数）。所以「归档任务按源文件 mtime 给每个条目打戳」在本版本**不成立**，
  45 号文档 §6 的「写入方是归档任务本身，不是某个 `doLast`」方向相反。
- **真正的漂移写入者是 `shadowJar` 的 `doLast` → `writeStampIntoJar()`**：它为了插入 build stamp 把整个归档
  **重写一遍**，而 `new ZipEntry(name)` 不设 time，`ZipOutputStream.putNextEntry` 就给该条目打
  `System.currentTimeMillis()`，于是 606 个条目（含 `META-INF/MANIFEST.MF`）的 `date_time` 全部回到构建时刻。
- **交叉证据**：修复前，没有任何 `doLast` 重写环节的 `plugin-mixin` jar 在三次 `--rerun-tasks` 下整包稳定
  （`8e8642c2…` ×3）。归档任务在漂移里**不参与**；参与的是重写环节。

于是修复必须同时覆盖两个写入者：归档任务（显式钉住属性）+ 重写环节（钉住时间戳与压缩方式）。

## 2. 改动点（`core/build.gradle`，仅发行 agent JAR 的归档任务与其重写）

| 位置 | 改动 | 为什么 |
|:--|:--|:--|
| `:core:shadowJar` | 显式 `preserveFileTimestamps = false`、`reproducibleFileOrder = true` | 把「可复现」写成显式约定而不是继承默认值：本机 Gradle 9.7.1 的默认已是这组值，但默认跨 Gradle 线会变（Gradle 8 线默认相反），隐式默认正是这次漂移能长期潜伏的原因 |
| `writeStampIntoJar()` | 每个重写条目 `setTimeLocal(1980-02-01T00:00:00)` | 重写环节是实际把时间戳改回「现在」的地方 |
| `writeStampIntoJar()` | 保留原条目的 `method`；`STORED` 时补 `size`/`compressedSize`/`crc` | 重写会用流默认级别重新压缩，等于把压缩字节变成「流默认级别」的函数；保留 method 才使压缩层不成为第二个差异来源 |
| stamp 条目本身 | 同一固定本地时间 | 同上（否则 stamp 条目自己就是漂移点） |

两条刻意的实现选择：

1. **用 `setTimeLocal(LocalDateTime)` 而不是 `setTime(epochMillis)`**：ZIP 存的是 DOS **本地时间**，归档里没有时区
   字段，`setTime` 会先把毫秒按构建机时区折算成 DOS 字段，同一份输入在不同时区就会写出不同字节。`setTimeLocal`
   直接写 DOS 字段，与构建机时区无关。
2. **`1980-02-01 00:00` 不是随手挑的魔数**：它正是 Gradle 在 `preserveFileTimestamps=false` 时写的值
   （读数：未被本批改动的 `:core:jar` / `:plugin-mixin:jar` 条目时间同样是 `1980-02-01 00:00`，见 §5），
   所以修复后的归档在时间戳口径上与仓库其它归档一致。

**未改动**（逐项核对过）：stamp schema 与字段集合、`stamp.product.id`、`stamp.sources.fingerprint`、
逐类 `pre`/`post` 哈希、AgentFreshness 判据、任何 class 字节、`plugin-mixin` 的归档任务、以及任何 freshness 门。

## 3. 三次构建 SHA 表（同 HEAD、`--rerun-tasks`、产物即刻复制出仓库）

环境指纹（三次构建共用，脚本写进证据目录 `environment.txt`）：git `208c32b`（`agent/batch-a2`，dirty_files=0）、
Gradle `9.7.1`、JDK `Eclipse Adoptium 25.0.5+8-LTS`（`JAVA_HOME=/home/ubuntu/toolchains/jdk-25`）、
`Linux 7.0.0-1017-oracle aarch64`、`LANG=C.UTF-8`、`LC_ALL`/`TZ` 未设、任务
`:core:shadowJar :plugin-mixin:jar --rerun-tasks`、产物精确路径 `core/build/libs/remold-agent.jar`（非 glob，
且校验包内含 `remold/AgentBootstrap.class`）。

| 阶段 | HEAD | 整包 SHA-256 | 结论 |
|:--|:--|:--|:--|
| 修复前（本批实测） | `bdd7e78` | `3e061a5dd48f0ce75e4daa11133d941b264b1205487d4710ab3631d080d423c6` / `b71ec45a882e2582531c1cc5bde4461e3266d74a42fb78a8568bab8665daa658` / `f9be6601692f89acb4853ce52a66b7544147cb5581743fdd5ded3ee7615c36af` | 漂移复现（三次三 SHA） |
| 修复前（上批 45 号，同 base，保留不改） | `bdd7e78` | `f1f2a177…` / `438ab0ae…` / `64c9b941…` | 历史读数，与本批同机制 |
| 修复后首次构建（字节首次变化，原因＝时间戳归一化） | `b1389e8` | `8c80dc39e4e5e58e8cc6bfdc4c0f00eacf8c37161e0a36e2b79ecfb0877308ce` ×3 | 已稳定 |
| 修复后（权威三连） | `208c32b` | `7eb9745e345b54d9e1a6380eb581cb1a13f82be0c719b3f3e4957a7c4f5e3ff8` ×3 | 三次完全一致 |

两件必须分开记的事实：

- **修复后整包 SHA 必然与修复前不同**，这是**构建格式迁移**（606 个条目时间戳归一化），**不是**产品内容回归；
  「内容没变」由 §4 的逐条目正证承担，不用整包 SHA 说事。
- **不同 HEAD 之间整包 SHA 不同是设计行为**：`stamp.git.sha/short/dirty` 记录构建 HEAD，属于 provenance。
  因此本节读数绑定 HEAD（`208c32b`，即修复提交与其测试提交），跨 HEAD 复算得到不同 SHA 不构成漂移。

## 4. 逐条目对账（「内容未变」的正证）

对修复前 `3e061a5d…` 与修复后 `7eb9745e…` 逐条目比较（不只看整包 SHA）：

| 层 | 读数 |
|:--|:--|
| 条目数 | 606 / 606 |
| 名称集合与**顺序** | 与修复前**完全一致**（`BASELINE-ORDER-SAME yes`） |
| **逐条目解压内容 SHA-256** | **605 个内容条目全部相同**（`BASELINE-CONTENT-SAME yes`，仅有的 0 处差异；stamp 条目单列） |
| `META-INF/remold-build-stamp` | 字段集合相同，只有 `stamp.git.sha` / `stamp.git.short` / `stamp.git.dirty` 不同（基线取自另一 HEAD，属预期）；`stamp.class.*.post` / `.pre` 哈希**相同** ⇒ 被 stamp 描述的产品字节未变 |
| `compress_size` / `crc` / `compress_type` | 606/606 相同 ⇒ 压缩层零差异，「同内容异压缩」未发生 |
| 归档字节数 | 修复前 2 280 776 B、修复后 2 280 776 B |

stamp 条目的对比**不计入内容判据**，理由：stamp 是 provenance，它记录构建 HEAD 与 dirty 标志，基线取自另一
commit 时**必然**不同；把它算成内容，任何合法修复都会被报成「产品字节变了」。

## 5. 时间戳与顺序归一化读数

| 读数 | 修复前 | 修复后 |
|:--|:--|:--|
| 三次之间 `date_time` 不同的条目 | 606 / 606 | **0 / 606** |
| `date_time` 取值 | 每轮构建时刻（如 `03:47:44` → `03:47:50`） | 全部 `1980-02-01 00:00` |
| 条目顺序三次之间 | 相同 | 相同（`reproducibleFileOrder=true`） |
| `compress_type` / `flag_bits` / `extra` / `comment` / `external_attr` 差异条目 | 0 | 0 |
| 与修复前相比的元数据差异 | — | 仅 `date_time` 606 处；其余字段 0 处 |
| 未受本批改动的对照归档 | `:plugin-mixin:jar` 条目已是 `1980-02-01 00:00` | 同上（Gradle 常量对齐的证据） |

配置生效的确认方式：**从任务本身读属性**，不是 grep 构建脚本 ——
`TASK-PROPS task=:core:shadowJar preserveFileTimestamps=false`、`reproducibleFileOrder=true`、
`archiveFile=/home/ubuntu/remold/.battle/worktrees/a2/core/build/libs/remold-agent.jar`
（即真正产出发行 jar 的那个任务；同一读数里 `:core:jar`、`:plugin-mixin:jar` 显示的是本版本归档默认值）。

## 6. manifest 与 stamp：无非预期变化

- `META-INF/MANIFEST.MF`：字段顺序三次相同，内容作为 605 个内容条目之一与修复前**逐字节相同**
  （`Agent-Class` / `Premain-Class` / `Can-Retransform-Classes` / `Can-Redefine-Classes` /
  `Implementation-*` / `Remold-Version` 集合与取值未变）。
- `META-INF/remold-build-stamp`：13 个字段，字段顺序三次相同，**`stamp.built.at` 仍不存在**：
  `stamp.schema`、`stamp.product.id`、`stamp.form`、`stamp.git.sha`、`stamp.git.short`、`stamp.git.branch`、
  `stamp.git.dirty`、`stamp.sources.fingerprint`、`stamp.classes.count`、
  `stamp.class.remold/RemoldAgent.class.pre|post`、`stamp.class.remold/ref/InitFix.class.pre|post`。
- 未出现签名条目（归档本就没有签名文件），也未因重写而新增/丢失条目（606 前后一致）。

## 7. 各门读数

| 门 | 读数 |
|:--|:--|
| `./gradlew check --console=plain -q` | **exit 0**（192.9 s） |
| JUnit（`:tests:test`，`check` 依赖） | 1561 tests、skipped 0、failures 0、errors 0（`verifyTestCount` 基线 1249） |
| `:core:verifyAgentBuildStamp` | `[stamp-check] OK: remold-agent.jar carries a stamp matching its content and this build's sources` |
| `:core:verifyReleaseAgentHasNoTestSeam` | `[seam-check] OK: release jar has no Stage C seam; testseam jar has it` |
| `:plugin-mixin:verifyPluginStamp` | `> Task :plugin-mixin:verifyPluginStamp` → `BUILD SUCCESSFUL` |
| AgentFreshness | 判定器由 `FreshnessProfileTest`（10 tests、0 failures，随 `:tests:test` 真实执行）覆盖；构建侧同字段门 `verifyAgentBuildStamp` 绿；stamp 字段取值除 `git.*` 外与修复前一致 |
| PluginFreshness 影响面 | 本次不改 `plugin-mixin` 归档；对照读数：`plugin-mixin` jar 修复前 `8e8642c2…`×3、修复后 `4f7e541c…`×3 各自稳定（差异来自其 stamp 的 git 字段）⇒ agent 侧改动**不波及**插件归档；插件可复现性的最终结论属 P1 批次，本文不代替 |
| `:tests:verifyLogLanguage` / `verifyStatusSingleSource` / `verifyDocStatusMarkers` | 随 `check` 执行，exit 0 |

`AgentFreshness` 在仓库里是**探针库**而非独立 runner（无 `main`、无专用 task），所以这里的 PASS 口径是
「构建侧同字段门 + JUnit 判定器用例」两面，而不是「所有 JBR 探针都跑过」——后者本批没有做，也不声称。

## 8. 变异结果

| trial | 变异 | 结果 |
|:--|:--|:--|
| `mut-20261210035744-c6c2` | `revert` 移除 `core/build.gradle` 的修复（gate 脚本与文档不动），再用同一条 gate 命令跑 **2 轮** | **KILLED**（gate exit 1）：`7d6c1268754502b092753fe280f0e10158a7a4bcfe80cee53ea0a53313f27abc` ≠ `e70bcd72e912a844bbc1dcc05fef40cee3088fc199d43c785128feeb74770f26`，606 条目内容一致、`date_time` 1212 处不同 |

对照组：同一条 gate 命令在**未变异**的同一 HEAD 上两轮为 `11f99e34…` 两次相同（基线 exit 0）。
两条合起来说明击杀来自「修复缺失」，不是环境抖动，也说明这条 gate 测的是**可复现性**而不是「构建成功」。

## 9. 结论

判决见文首 `VERDICT` 行（REPRODUCIBLE），本节只写范围与残余。

范围限定：**Gradle 9.7.1 + Temurin 25.0.5 + Linux-aarch64，HEAD `208c32b`，三次 `--rerun-tasks`**。
在该范围内：整包 SHA 三次相同、606 条目逐项内容与顺序稳定、时间戳归一化、manifest 与 stamp 无非预期变化、
产品内容与修复前逐字节相同。

残余与未验证（如实记）：

1. **整包 SHA 仍随 HEAD 变化**：`stamp.git.sha/short/dirty` 是 provenance，改 HEAD 就改 stamp 就改整包字节。
   「按整包 SHA 校验发行包」只在同一 HEAD 内成立；跨 HEAD 请用逐条目内容哈希。
2. **跨 JDK / 跨 Gradle 版本的字节同一性未验证**：deflate 实现与 Gradle 的常量都可能变，整包字节未必一致；
   本文只验证同环境同版本下的可复现性。
3. **`plugin-mixin` 归档**：本批按用户裁决只读不改，其可复现性结论以 P1 批次为准（本文只提供对照读数）。
4. **`tests/adversarial/agent-jar-repro/` 未被 `check` 自动执行**：它是一条按需 gate（需要 2~3 次真实重建，
   不适合放进 `check` 的关键路径），本文 §3/§8 的读数都由它真实产出；把它接进 CI 属另行裁决的改动，
   本批不做，以免改动构建预期。

## 10. 复现

```
# 三次强制重建 + 逐条目对账（产物复制到仓库外，不覆盖；退出码 0 表示三次字节相同）
BASELINE=<任一旧 jar> bash tests/adversarial/agent-jar-repro/verify-reproducibility.sh /tmp/jarrepro 3

# 只读归档任务属性：发行 jar 的产出任务到底是哪个、它的属性是什么
./gradlew --init-script tests/adversarial/agent-jar-repro/print-archive-props.gradle -q help
```
