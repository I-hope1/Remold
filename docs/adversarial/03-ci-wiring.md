文档类型：索引（对抗探针的 CI 接线契约；实现状态以 [`docs/status.md`](../status.md) 为准）

# 对抗探针的 CI 接线（nightly / 手动 / PR label）

本文件只登记**接线契约**：哪些探针在什么通道上跑、用哪个运行时、凭什么判红。探针自身的场景与读数见
各目录 `README.md`；单条命令与本地复现见 [`docs/testing-guide.md`](../testing-guide.md) §4。

## 1. 触发矩阵

`adversarial` job 定义在 `.github/workflows/ci.yml`，job 级 `if` 只放行三条通道。标签通道读的是 **PR 的标签数组**
而不是事件里的 `github.event.label.name`（后者只在 `labeled` 事件存在）：标签一旦打上就是**持久要求**，该 PR
后续每次推送都会跑对抗探针。真值表与复盘见
[`docs/testing/ci-merge-gate.md` §4.1](../testing/ci-merge-gate.md#41-第二个洞只认-eventlabelname-等于标签被一次事件消耗掉)。

| 通道 | 触发条件 | 跑什么 |
|:--|:--|:--|
| `:tests:check`（每次 PR） | Test Matrix 腿的 `./gradlew fullCheck` | 跑纯 JVM 组 **A–F + CTRL**（`rejectCorpusJvm`：默认四条代表形态含 0xCB / major<50 / StackMapTable + 负向对照，`-PrejectCorpusFull=true` 跑 45 条） |
| nightly | `schedule: cron '0 18 * * *'` | 全套 + soak **1000 轮**档 |
| 手动 | `workflow_dispatch`（输入 `full_soak: true` 打开 1000 轮档，默认 false） | 全套（soak 默认 100 轮） |
| PR 保险 | `pull_request` 事件且该 PR **带着** `ci:adversarial` 标签（`contains(github.event.pull_request.labels.*.name, 'ci:adversarial')`） | 全套（soak 默认 100 轮） |

`rejectCorpusJvm` 的门控条件（写在 `tests/build.gradle`）：仅 Linux、需要 JDK 21 toolchain（语料字节是
javac 版本的函数）与已构建的 agent JAR（`dependsOn :core:shadowJar`）；任一不满足时任务打印
`rejectCorpusJvm SKIPPED: <原因>` 并跳过，而不是假绿——完整语料与 G 组仍在 nightly 与 label 通道覆盖。

三条通道各跑一次 `needs: build-native`：对抗探针会 `:core:shadowJar`，原生库必须来自**同一次运行**的
`native-libraries` artifact（`actions/download-artifact@v7` → `core/libs`）。跨 workflow 文件无法表达
`needs`，所以本 job 放在 `ci.yml` 内而不是独立的 `adversarial.yml`。

## 2. 日常 PR 不受影响的机制

三条独立约束，缺一不可：

1. `pull_request.types` 显式列 `opened / synchronize / reopened / labeled`：`labeled` 必须列出，否则"贴标签"
   这件事本身不派发 workflow。副作用靠**守卫**收窄而不是靠"不派发"：常规 job 的 `if` 带
   `github.event.label.name == ''`，判的是"这一次是不是纯标签事件"——标签事件只多跑 `build-native` +
   `adversarial`；`synchronize`（含已经带标签的 PR 的推送）上该字段为空，常规矩阵照常跑
   （所以守卫**不能**改成标签数组判定，否则每次推送都会被误判成标签事件而 skip 矩阵）。
   `concurrency` 也把标签 run 单独分组、且不 `cancel-in-progress`，避免"打个标签"取消在跑的常规 run。
2. `test` / `test-dcevm` / `build-jars` / `verify-macos` / `verify-windows` 全部带
   `if: github.event_name != 'schedule'`；`build-native` 不设门（adversarial 要它的 artifact）。
   于是 nightly 只产生 `build-native` + `adversarial` 两个 job，常规 CI 的耗时不变。
3. 带标签的 PR **每次推送**都会重跑 `build-native` + `adversarial`（标签是持久要求，不是一次性解锁券）；
   常规矩阵不受影响，`core/**` 未改的门禁仍按判定表放行。

## 3. 环境契约

| 变量 | 来源 | 说明 |
|:--|:--|:--|
| `JAVA_HOME` | `$JAVA_HOME_25_X64`（temurin 25） | 每条探针 step 显式设置：后装的 JBR 会覆盖 setup-java 的 `JAVA_HOME`，不显式绑定就会用 JBR 17 跑 Gradle |
| `JBR_HOME` | `steps.jbr21.outputs.path` | JBR 21（增强重定义参考腿） |
| `JBR25_HOME` | `steps.jbr25.outputs.path` | JBR 25 |
| `JBR17_HOME` | `steps.jbr17.outputs.path` | JBR 17 |
| `JDK11_HOME` / `JDK17_HOME` | `$JAVA_HOME_11_X64` / `$JAVA_HOME_17_X64` | runtime-matrix 的模板版本行；缺失时该行打 `ABSENT` |
| `FULL` | `schedule`，或 dispatch 时 `github.event.inputs.full_soak == 'true'` | soak 的 1000 轮档开关；读 dispatch 载荷而不是 `inputs` 上下文（后者只在 dispatch/reusable 存在，且布尔输入的字符串 `'false'` 按真值判断会变成真） |

三个 JBR 都由 `actions/setup-java@v6` + `distribution: jetbrains` 安装，`id` 固定为
`jbr17 / jbr21 / jbr25`。runtime-matrix 在**一次调用**里逐腿跑全部给定运行时（`JBR_HOME` /
`JBR25_HOME` / `JBR17_HOME` / `JDK17_HOME` / `JDK11_HOME` / `JDK25_HOME`），缺失的腿自己打
`ABSENT` 行——所以不需要再用 GitHub matrix 复制 job，也不会把 reject/soak/concurrency 重复跑三遍。

## 4. 判定与证据

- 四条门全部 `--strict`（reject / soak）或默认严格（concurrency / runtime-matrix）：脚本内部按业务终局
  与退出码判红，**CI 不 grep 日志**（C1：拒绝必须可报告且可机读）。
- `--strict` 的语义**按载体分三类**（出厂口径，见 `44-strict-exit-investigation.md` §9 的实测）：
  - **A 类：strict 会把「前置缺失 / 已登记缺陷」提升为失败** —— `initfix-heap`、`txcrit`
    （`[ "$STRICT" -eq 1 ] && exit 1`）、`plugin-stamp`（`skipped != 0` ⇒ `exit 1`）、
    `reject`（`KNOWN_DEFECT` 计入 FAIL）。这类载体里 `--strict` **确实改变退出码**。
  - **B 类：strict 不改变退出码，判定结果始终由 `worst` 聚合给出** —— `pending-lifecycle`、`anon-bulk`、
    `agent-freshness`、`mixin-at`、`mixin-capture`、`initfix-batch`（两条出口都是 `exit "$worst"`）。
    这类载体**带不带 `--strict` 都是同一个码**，双向失配（声明红但实测绿、或反之）本来就判红。
  - **无 strict 分支**：`anon-ambiguity`、`initfix-cas`、`r42-reader-coverage` —— 接受该参数但不据其改变出口。
- **`--strict` 的 `exit 0` 不得当作"所有断言均已执行"的证明。** 实测（`txcrit`，`JBR_HOME=/nonexistent`）：
  `--strict` 返回 `1`、非 strict 返回 `2` —— 出口码这时反映的是**环境是否齐备**，不是断言是否被比较过。
  前置条件齐备后同一个脚本自行回到 `0`。
- `FINDING` 行（畸形输入导致的 VM 级拒绝/崩溃）是读数，不计入失败计数。
- 尚未做「翻声明破坏对照」的其余八个带 `--strict` 载体，其判定有效性**保持未验证**，不得据 A/B 分类外推。
- 失败/成功都上传 `tests/adversarial/*/build/logs`（artifact `adversarial-logs`），现场不被 CI 日志截断。

## 5. 边界

- `schedule` 只在**默认分支**上触发；在特性分支上验证 nightly 语义只能用 `workflow_dispatch`。
- runner 上的 JBR 17/25 由 setup-java 提供；本地开发机通常只有 JBR 21 与 JBR 25，因此本地能证明的是
  21/25 两腿 + 模板 11/17 的 `ABSENT`/降级行，17 腿只能在 runner 上验证。
- job 级 `timeout-minutes: 360`，soak 步 240 分钟：1000 轮档在 2 核 runner 上是最长的一步。
