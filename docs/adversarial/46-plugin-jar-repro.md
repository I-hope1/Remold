# plugin-mixin 发行 JAR 三次构建对照（只读审计）

> **文档类型**：审计记录（实现状态与残余风险登记见 [`docs/status.md`](../../status.md)）

PLUGIN-DIVERGENCE NO-DIVERGENCE 三次完全一致（4 轮整包 SHA 相同；29 条目逐个内容/时间戳/顺序/压缩元数据全同）
VERDICT REPRODUCIBLE

本轮只回答一个问题：**plugin-mixin 发行 JAR 在当前 HEAD、当前构建配置下是否也存在 agent JAR 那种
"逐轮漂移"机制**。答案是 NO-DIVERGENCE / REPRODUCIBLE，但结论的适用范围见 §6 边界（单机、单 JDK、
单 locale、`--rerun-tasks` 路径），**不得**外推为"所有环境都可复现"。

## 1. 环境指纹与精确产物路径

证据：`ev-20261210034251-8be0`（env-fingerprint）、`ev-20261210034645-9518`（context-and-inventory）。

| 轴 | 读数 |
|:--|:--|
| git HEAD（构建用 worktree） | `bdd7e78edc7ae3ee010652bd4f6862f2ace80081`（`bdd7e78`，分支 `agent/batch-p1`） |
| git dirty（构建前后） | 构建前 `git status --porcelain` 0 条；四轮结束后仍 0 条 → stamp 的 `stamp.git.dirty=false` |
| 主仓 main tip | `67e3a03`；`bdd7e78..67e3a03` 只含 5 个文档/测试路径（`git diff --name-status`），**触及构建输入的路径数 = 0** |
| Gradle | wrapper `gradle-9.7.1-bin`；`org.gradle.caching` / `org.gradle.parallel` 均未在 `gradle.properties` 里设置（0 条） |
| JDK | `openjdk version "25.0.5" 2026-10-20 LTS`，Temurin `25.0.5+8`，JVM `OpenJDK 64-Bit Server VM 25.0.5+8-LTS`；`JAVA_HOME=/home/ubuntu/toolchains/jdk-25` |
| Gradle home | `GRADLE_USER_HOME=/home/ubuntu/.gradle`（全局；仓库内无 repo-local home） |
| OS / 架构 | `Linux aarch64`，kernel `7.0.0-1017-oracle` |
| locale / 时区 | `LANG=C.UTF-8`、`LC_ALL` 未设；`/etc/localtime → Etc/UTC`、`TZ` 未设 |
| `SOURCE_DATE_EPOCH` | 未设 |
| 时间窗（UTC） | 全部四轮集中在 `2026-12-10T03:43:33Z`～`03:45:33Z` |

**任务与产物选择**：每轮固定执行

```
./gradlew :plugin-mixin:jar :plugin-mixin:verifyPluginStamp --rerun-tasks --console=plain
```

`--rerun-tasks`（不是 `--rerun`，后者只作用于单个任务）。`--dry-run` 解析出的任务图（`ev-20261210034715-3c29`）：

```
:api:compileJava  :core:compileJava  :plugin-mixin:compileJava  :plugin-mixin:generatePluginStamp
:plugin-mixin:processResources  :plugin-mixin:writePluginDirStamp  :plugin-mixin:classes
:plugin-mixin:jar  :plugin-mixin:verifyPluginStamp
```

即 `8 actionable tasks: 8 executed`（`classes` 为生命周期任务），stamp 生成与校验和 jar 在同一图里，
`verifyPluginStamp` 每次都对**当轮新产物**重算 `stamp.product.entries.sha256` / 逐 class `pre`+`post` 并全绿。

**精确产物路径**：`plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar`（`archivesName=remold-<project>`，
`remoldVersion=0.2.8`）。排除 glob 误选的做法：`ls plugin-mixin/build/libs/ | grep -v -- '-sources' | grep -v -- '-javadoc'`
结果**只有** `remold-plugin-mixin-0.2.8.jar` 一项，并断言归档内确有目标 class：
`remold/mixin/MixinHotSwap.class` 命中 1 条、`remold/mixin/MixinHotswapPlugin.class`（manifest
`Remold-Plugin-Class`）命中 1 条，签名条目 0 条（无 `.SF/.RSA/.DSA/.EC`）。

**仓库外独立证据目录**（后一轮不覆盖前一轮；`r4` 是额外第 4 轮）：`/tmp/pluginrepro/r1|r2|r3|r4/plugin-mixin.jar`。

## 2. 三次（实为四轮）整包 SHA-256

证据：`ev-20261210034337-e821`（build-r1）、`ev-20261210034354-a94e`（build-r2）、
`ev-20261210034405-3e46`（build-r3）、`ev-20261210034533-e1a3`（build-r4-task-graph）。

| 轮次 | 构建时间窗（UTC） | 产物 mtime | 整包 SHA-256 |
|:--|:--|:--|:--|
| r1 | 03:43:33 → 03:43:37 | `2026-12-10 03:43:37.771607160 +0000` | `fd01c6fc21321678fb88f61c7693a36143835a74ea79d4fa9088c495134bc845` |
| r2 | 03:43:50 → 03:43:54 | `2026-12-10 03:43:54.572791292 +0000` | `fd01c6fc21321678fb88f61c7693a36143835a74ea79d4fa9088c495134bc845` |
| r3 | 03:44:01 → 03:44:05 | `2026-12-10 03:44:05.816914494 +0000` | `fd01c6fc21321678fb88f61c7693a36143835a74ea79d4fa9088c495134bc845` |
| r4（额外，保留完整任务清单） | 03:45:33 起 | 未单独采样 | `fd01c6fc21321678fb88f61c7693a36143835a74ea79d4fa9088c495134bc845` |

四轮整包 SHA 全同（`R4-vs-R1-SHA-EQUAL YES`）。该 SHA 只在 `bdd7e78` 这一 HEAD 上有意义：
stamp 内嵌 `stamp.git.sha` / `stamp.git.short`，换 HEAD 会改变该条目内容（§3 末段）。

首轮曾以错误断言字符串取证（把类名写成 `MixinHotswap.class`，实际是 `MixinHotSwap.class`，`grep -c` 返 0 使
`set -e` 中断），该条红证据 `ev-20261210034306-32f5` 已被同 label 的绿证据 `ev-20261210034337-e821` 覆盖，
构建本身当时已 `BUILD SUCCESSFUL`，失败的是我方的产物校验断言，不是构建。

## 3. 逐条目解压内容差异

证据：`ev-20261210034442-53bd`（four-layer-diff）。

- 条目数：`r1=29 r2=29 r3=29`；名称集合完全相同（`name-set-identical True`，missing 为空）。
  29 = 3 个目录条目（`META-INF/`、`remold/`、`remold/mixin/`）+ `META-INF/MANIFEST.MF` + 24 个 `.class` + `META-INF/remold-build-stamp`。
- 逐条目解压内容 SHA-256：**`L2-CONTENT-DIFFS 0`**（29/29 条目三轮逐一相同）。
- `META-INF/remold-build-stamp` 三轮内容 SHA 相同：`1fe422a5d5eefe4a…`；字段读数：
  `stamp.schema=1`、`stamp.product.id=plugin-mixin`、`stamp.form=jar`、
  `stamp.git.sha=bdd7e78edc7ae3ee010652bd4f6862f2ace80081`、`stamp.git.short=bdd7e78`、`stamp.git.dirty=false`、
  `stamp.sources.fingerprint=125e725cf9c7c4b8…`、`stamp.sources.manifest=955206a0b64460a2…`、
  `stamp.product.entries.sha256=cf434e22a4cee492…`、`stamp.classes.count=24`。归档内 `built.at` 字段条数 = 0。
- 由于整包 SHA 已相同，L2 的价值在于**排除"整包相同但比较口径错"**：即使不看整包哈希，逐条目内容也逐一相同。
- **对照口径**：`stamp.classes.count=24` 与 `build/classes/java/main` 下 24 个 class 一致；`verifyPluginStamp` 每轮
  用它重算 jar 与编译产物两侧。

## 4. 时间戳差异

证据：`ev-20261210034442-53bd`（four-layer-diff）、`ev-20261210034508-a67b`（timestamp-mechanism-contrast）。

- 三轮全部 29 个条目的 ZIP `date_time` **只有一个取值**：`(1980, 2, 1, 0, 0, 0)`；
  `L3-TIMESTAMP-DIFFS 0`。
- **时间戳轴确实被压到了**：中间产物 mtime 每轮都变。`build/classes/java/main` 下 24 个 class 的 mtime 快照
  三轮 md5 分别为 `18c5c525…`、`f2338234…`、`2292558a…`；三份快照合并后 72 行**互不相同**
  （`distinct-class-mtime-snapshots 72 / 72`，`mtime-values-differ-across-rounds YES`）。也就是说
  "源文件 mtime 变了 → 归档条目时间戳没变"是实测结果，不是"没测"。
- **机制对照（强/弱对照）**：
  - 仓库侧检索：`preserveFileTimestamps` / `reproducibleFileOrder` / `isPreserveFileTimestamps` /
    `isReproducibleFileOrder` 在 `*.gradle|*.gradle.kts|*.properties|*.toml` 中**命中 0 次**
    （`REPO-SETTINGS-HIT-COUNT: 0`，已排除 `.battle/` 与 `build/`）→ 该归一化不是本仓库脚本设置的。
  - 临时工程对照（同源文件、同 mtime：`a.txt`=2020-01-02 03:04:05、`b.txt`=2021-06-07 08:09:10，
    同一个 `gradlew 9.7.1`）：默认 `Zip` 任务 → `{'a.txt': (1980, 2, 1, 0, 0, 0), 'b.txt': (1980, 2, 1, 0, 0, 0)}`；
    显式 `preserveFileTimestamps = true` → `{'a.txt': (2020, 1, 2, 3, 4, 4), 'b.txt': (2021, 6, 7, 8, 9, 10)}`
    （秒按 DOS 2 秒粒度截断）。→ `(1980,2,1,0,0,0)` 来自 Gradle 9.7.1 归档任务的默认可复现行为，
    本仓库没有配置它，因此 plugin-mixin 的条目时间戳对源文件 mtime **不敏感**。
- 差异类型判定：由于 L1 全同，本轮不存在"仅元数据不同 / 顺序不同 / 同内容异压缩 / 条目增缺"中任何一种可观测形态。

## 5. 顺序与压缩元数据

证据：`ev-20261210034442-53bd`。

- 条目顺序三轮**完全相同**（`order-identical True`），且 `header_offset` 序列三轮逐一相同
  （`hdr-offsets-identical True`）。
- 顺序**不是**字典序（`order-is-lexicographic False`）：首条目 `META-INF/`，末条目 `META-INF/remold-build-stamp`
  （生成的 stamp 资源目录排在 classes 树之后）。三轮复现出的顺序相同，说明该顺序在本任务图下是稳定的。
- 压缩元数据：全部 29 条目 `method=8`（DEFLATED）、`flag=0x0800`（bit 11，UTF-8 名称）、`extra` 为空；
  逐条目 `compress_size` 三轮相同（`L4-META-DIFFS 0`）。无 STORED 条目、无签名条目、无 extra field。
- manifest：`Manifest-Version: 1.0` + `Remold-Plugin-Class: remold.mixin.MixinHotswapPlugin` +
  `Remold-Plugin-Name: mixin`，三轮相同（属 §3 的 `META-INF/MANIFEST.MF` 条目内容）。

**比较工具自身的灵敏度对照**（`ev-20261210034632-98e7`，防止"比较器坏了所以恒定相同"）：
- 对照 A：在 r1 的 `remold/mixin/MixinReWeaver.class` 里翻一个 bit → `L2-first-divergence ('CONTENT',
  'remold/mixin/MixinReWeaver.class', '67084aa0030c7c82', 'ac291b0357ea5120')`，同时 `L4-first-meta-divergence`
  报出 `compress_size 3758→3761`，整包 SHA `1aa5acd8…`。
- 对照 B：只把同一条目的时间戳改成 `(2026,12,10,3,44,6)`，内容不动 → `L2-first-divergence none`、
  `L3-first-timestamp-divergence ('remold/mixin/MixinReWeaver.class', (1980,2,1,0,0,0), (2026,12,10,3,44,6))`。
- 同一比较器跑真实 `r1` vs `r3`：`L1-identical True`、L2/L3/L4 全部 `none`。

## 6. 结论与边界

**结论（实测读数）**：在 HEAD `bdd7e78`、Gradle 9.7.1、Temurin JDK 25.0.5+8、`LANG=C.UTF-8`、`Etc/UTC`、
全局 Gradle home、干净工作区、`--rerun-tasks` 全量重跑的条件下，`:plugin-mixin:jar` 连续四轮的发行 JAR
整包 SHA-256 恒为 `fd01c6fc21321678fb88f61c7693a36143835a74ea79d4fa9088c495134bc845`；29 个归档条目的解压内容、
ZIP 时间戳、条目顺序与压缩元数据均逐条相同。中间产物（24 个 class）的 mtime 每轮都在变，但归档条目时间戳
被归一化为常量 `(1980,2,1,0,0,0)`，来源是 Gradle 归档任务默认（仓库侧 0 处配置，临时工程强弱对照已证）。

**对本战役问题的回答**：`PLUGIN-DIVERGENCE NO-DIVERGENCE` —— 当前这轮读数里，**plugin-mixin 没有表现出
与 agent JAR 相同的 mtime 漂移机制**；它不能作为"agent 侧漂移"的可复现对照，反过来它说明
"Gradle 归档默认会把 mtime 抹平"，因此 agent 侧若确有漂移，成因不在归档条目时间戳这一层。

**边界（必须随结论一起引用）**：

1. 只覆盖 HEAD `bdd7e78`（本批次 dispatch 基线）。主仓 main tip `67e3a03` 与它相差 5 个文档/测试路径，
   触及构建输入的路径数为 0，故结论可迁移，但**字面 SHA 不可迁移**：stamp 内嵌 `stamp.git.sha/short`，
   在 `67e3a03` 上重建会得到不同 SHA，且首个（也是唯一）内容差异条目会是 `META-INF/remold-build-stamp`。
2. 四轮都是 `--rerun-tasks` 路径，**没有**执行 `clean`（`build/` 目录在轮次间保留）。因此本读数不支持
   "从空 build 目录开始"的可复现性结论；也不覆盖增量/UP-TO-DATE 路径。
3. 单机单环境：同一操作系统（Linux aarch64）、同一 JDK、同一 locale/时区、同一 Gradle home。
   不覆盖不同 JDK vendor/版本、不同 OS、不同文件系统（readdir 顺序）、不同 locale 的情况。
4. 条目顺序"稳定"只是三轮实测值；本轮**没有**隔离出"顺序为何稳定"（默认 `reproducibleFileOrder` 与目录遍历
   顺序二者未分开验证），故只记读数，不作机制断言。
5. plugin-mixin 是纯 `jar` 任务（无 Shadow 重定位、无签名、无 `built.at` 字段），本批次未覆盖任何带重定位或
   签名的产物。
6. 本轮**只读**：未修改任何产品代码、Gradle 配置、构建预期或 freshness 判据；`/tmp/pluginrepro/` 为仓库外
   证据目录，仓库工作区在全部采样结束后仍为 0 条改动（不含本审计文档提交）。
7. 历史 SHA `17ea7814…` 属其它 HEAD 的读数，**未**用于本轮任何比较。
