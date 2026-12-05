# PLUGIN-R1 A1：归档生成方式实验结果

> **文档类型**：实测记录（只登记读数；机制状态见 [`docs/status.md`](../status.md)）

全部实验在**仓库副本** `/tmp/plugin-a1` 上进行（`cp -a` 自批次 worktree），仓库内只提交本报告。
Gradle **9.7.1**，JDK **Temurin 25.0.5**（`GRADLE_USER_HOME=/home/ubuntu/.gradle`），只跑 `:plugin-mixin:*`。
两方案都以 `plugin-mixin/build.gradle` **追加块**实现（未改仓库文件），实验后副本已恢复。

**判据摆正**：本批不判"哪种省事"，只判**stamp 的全部内容输入是否是 Gradle 显式声明并被 UP-TO-DATE / cache 正确跟踪**。

## 1. 实验设计

| 方案 | 实现 |
|:--|:--|
| **A**（core 现做法） | `tasks.named('jar') { doLast { … 重建 zip 并追加 META-INF/remold-build-stamp … } }`，逐条目复制原 byte[]，只有 stamp 条目是新的 |
| **B**（评审推荐） | `generatePluginStamp` 产出 `build/stamp-resources/META-INF/remold-build-stamp`，`sourceSets.main.resources.srcDir(该目录)` + `processResources.dependsOn(generatePluginStamp)`；`jar` 完成后由独立 `verifyPluginStamp` 从最终 JAR 读 stamp 并与 `git rev-parse HEAD` 比对 |

B 的 `generatePluginStamp` 声明了 `inputs.property('gitSha', providers.provider{…})`、
`inputs.property('srcFp', providers.provider{…})`、`outputs.dir(stampDir)`。

**六种工况**（每组都跑）：S1 `clean` 全量；S2 紧接第二次构建；S3 改一个源文件后构建两次；S4 改
`build.gradle`（manifest 属性）；S5 `git commit --allow-empty`（只变 SHA）后构建；S6 `--build-cache` + 清 `build/`。

## 2. 六工况 × 两方案读数

`jar sha` 取前 12 位；`stamp.sha` 取 `stamp.git.sha` 前 12 位；任务状态取自 `--console=plain` 输出。

| 工况 | A 任务状态 | A jar sha / stamp.sha | B 任务状态 | B jar sha / stamp.sha |
|:--|:--|:--|:--|:--|
| S1 clean | `compileJava`, `classes`, `jar` | `4142567724da` / `7310f0e80d44` | `compileJava`, `generatePluginStamp`, `processResources`, `classes`, `jar` | `39108d146cd9` / `eb7e940c37ff` |
| S2 第二次 | `… UP-TO-DATE`, `jar UP-TO-DATE` | `4142567724da` / `7310f0e80d44` | 全部 `UP-TO-DATE` | `39108d146cd9` / `eb7e940c37ff` |
| S2b 强制两次 | `jar`（执行两次） | `e6fd92082916` / 同；`9e82d34cb141` / 同 | 同左（执行两次） | `042be2b60eda` / 同；`3e98bad342c1` / 同 |
| S3 改源码 | `compileJava`, **`jar UP-TO-DATE`** | `9e82d34cb141` / `7310f0e80d44` | `compileJava`, `generatePluginStamp`, `processResources`, `classes`, `jar` | `3e10633a5307` / `eb7e940c37ff` |
| S4 改 build.gradle | `jar`（compileJava/classes 均 UP-TO-DATE） | `660e72f6d702` / `7310f0e80d44` | `generatePluginStamp`, `processResources`, `classes`, `jar` | `8cd5dcf74fdb` / `eb7e940c37ff` |
| **S5 只变 SHA** | **全部 `UP-TO-DATE`，`jar UP-TO-DATE`** | **`660e72f6d702` / `7310f0e80d44`（旧）** | `generatePluginStamp`, `processResources`, `classes`, `jar` | `27fc30a107c4` / **`e979c98aa1ae`（当次）** |
| S6 cache 命中 | `compileJava FROM-CACHE`, `jar` 执行 | `482c59262b50` / `eb7e940c37ff` | `compileJava FROM-CACHE`, `generatePluginStamp`, `processResources`, `classes`, `jar` | `bce17f401d41` / `e979c98aa1ae` |

S5 时仓库 HEAD 已由 `7310f0e8` 前进到 `e979c98a`（两次空提交）。**A 的 stamp 停在 `7310f0e8`，B 的 stamp 跟着变成 `e979c98a`。**

## 3. 核心命题结论

**命题**：stamp 里所有影响内容的输入（Git SHA、源码指纹）必须是 Gradle 明确声明的 task input，不能依赖 `doLast` 在 UP-TO-DATE 时仍然执行。

| 问题 | 读数 | 结论 |
|:--|:--|:--|
| 只变 Git SHA（S5），A 的 stamp 会更新吗？ | HEAD `7310f0e8 → e979c98a`，A 的 `jar` 报 **`UP-TO-DATE`**，stamp 仍是 `7310f0e8`；jar sha 与 S4 完全相同 | **不会。A 的 stamp 陈旧，且 jar 内容与上一轮逐字节相同** |
| A 是否把 Git SHA 声明成 input？ | A 的实现只有 `doLast`，无 `inputs.property`；且 `jar` 报 `Caching disabled … Not worth caching`（见 §5） | **否** |
| S3/S4 时 B 的 `generatePluginStamp` 是否重跑？ | S3 改源码 → `generatePluginStamp` 执行；S4 改 `build.gradle`（manifest 属性，不改指纹输入）→ 也执行（`processResources`/`classes` 变化） | **是** |
| B 是否把 Git SHA / 指纹声明成 input？ | `inputs.property('gitSha'|'srcFp', provider)`；S5 中 `generatePluginStamp` 因 SHA 变化而执行 | **是** |
| UP-TO-DATE 时 stamp 是否仍存在？ | A：S2/S5 中 `jar UP-TO-DATE`，jar 里仍有 stamp，但内容是**上一轮**的；B：S2 全部 UP-TO-DATE，jar 里的 stamp 是**同一轮**的 | **A 存在但可能陈旧；B 与本轮输入一致** |

**这条就是 A 的判决点**：`doLast` 的后置改写天然绕开 UP-TO-DATE 账——账上 verifies 的是"jar 未变"，而 stamp 恰好是
唯一应当变的东西。

## 4. 归档元数据完整性（评审担心的第一点）

同一 JAR，A 重建后 vs 未打补丁的 pristine 构建（`pristine.jar`，`sha256=16e9e6d02ed1d3a0…`）：

| 项 | 读数 |
|:--|:--|
| 条目数 | A `29`（含 stamp），pristine `28` |
| 条目名与顺序 | **完全相同**（stamp 追加在末尾） |
| 逐条目比较 CRC / 压缩方式 / 未压缩大小 / 时间戳 / extra / flag | **28 条中 28 条存在差异** |
| 差异的具体字段 | `CRC` 相同、`compress_type` 相同、`file_size` 相同、`extra` 长度相同；**`date_time` 全部不同**、**`flag_bits` 全部不同**（重建时 `ZipOutputStream` 置了 data-descriptor 位） |
| 时间戳变化幅度 | 由原构建时刻变为重建时刻（同一秒内的多条也逐条重写） |

即：A 的"逐字节复制条目"并不保留条目元数据——**28/28 条**被改写。对"归档要靠签名/校验和比对"的下游，
这是实打实的破坏面。

## 5. cache 正确性读数

- **A 的 `jar` 任务不可缓存**：`--build-cache --info` 输出
  `Caching disabled for task ':plugin-mixin:jar' because: Not worth caching`。
  因此**不存在"jar FROM-CACHE 带回旧 stamp"**这条路径；A 的风险走的是 **UP-TO-DATE**（§3 S5 已证）。
  清 `build/` + `--build-cache` 时 `compileJava` 是 `FROM-CACHE`，而 `jar` 仍执行 ⇒ stamp 是当次的（`eb7e940c`）。
- **B 的 cache 行为**：`generatePluginStamp` 在 `compileJava FROM-CACHE` 的那次**仍然执行**（因为 git SHA 是它的
  显式 input，而 SHA 已变），stamp 是当次 SHA；`processResources`/`jar` 随后执行。
  `verifyPluginStamp` 实测输出：`VERIFY stamp.git.sha=246c8bd0fd7c… current=246c8bd0fd7c… match=true`（BUILD SUCCESSFUL）。
- **一处必须点明的局限**：B 的 stamp 含 `stamp.built.at`（墙钟时间）。这使 **stamp 文件内容本身不可复现**：
  即使 input 相同，不同次执行产出的 stamp 字节不同 ⇒ `processResources`/`jar` 的输出永不进入 cache 复用
  （它们每次都得重跑）。本实验观测到的是"任务执行而非 FROM-CACHE"，与这一点一致；**若要求 jar 可复现或可缓存，
  `built.at` 必须移出 stamp**（这一点本批未做实验，见 §9）。

## 6. 签名（适用性）

`./gradlew :plugin-mixin:tasks --all` 输出中**没有**任何签名任务（只有 `jar`、`sourcesJar` 等）。
⇒ **无签名任务，签名顺序问题不适用**。本批不施加任何签名相关结论到该模块。

## 7. B 的可行实现设计（未实施到仓库）

任务图：
```
compileJava → classes ─┐
generatePluginStamp ───┴→ processResources → jar → verifyPluginStamp
```
- `generatePluginStamp`：`inputs.property('gitSha', providers.provider{ git rev-parse HEAD })`、
  `inputs.property('sourcesFingerprint', providers.provider{ … })`、`outputs.dir(build/stamp-resources)`；
  `doLast` 写 `stamp-resources/META-INF/remold-build-stamp`。
- **接线**：`sourceSets.main.resources.srcDir(stampDir)` + **`tasks.named('processResources') { dependsOn 'generatePluginStamp' }`**。
  缺这条 `dependsOn` 时 Gradle 9.7.1 直接失败（实测原文）：
  `Property has implicit dependency … Task ':plugin-mixin:processResources' uses this output of task ':plugin-mixin:generatePluginStamp' without declaring an explicit or implicit dependency` ——
  即"作为普通资源输入"必须显式声明依赖，这正是它比 `doLast` 更**可审计**的原因。
- `verifyPluginStamp`：`dependsOn 'jar'`，从**最终 JAR** 读 stamp，与 `git rev-parse HEAD` 比对；不一致即
  `GradleException`（实测 `match=true` 通过）。
- **为什么不需要重写 ZIP**：stamp 是 jar 的正常输入条目，由 `Jar` 任务自己写入 ⇒ 归档条目元数据由同一个writer 生成，
  不存在"再造一遍元数据"的问题。
- **写序（评审要求的硬约束）**：若同一个 stamp 还要记录 `classes.sha256`，顺序必须是
  **先确定最终字节（生成/重写完成）→ 再算 post 哈希 → 最后写 stamp**；反过来会把旧哈希写进 stamp。
  对 B 而言，"最终字节"就是 jar 内的条目，所以 `verifyPluginStamp` 里从 jar 重算并比对是正确方向；
  **不要**在 `generatePluginStamp` 里预先算 post 哈希（那时 jar 还不存在）。

## 8. B 的阻碍（有则列出）

本批**没有观察到不可行的阻碍**。唯一实测到的坑是接线：缺少 `processResources.dependsOn(generatePluginStamp)`
会以 implicit-dependency 失败（§7 原文）。加上之后六种工况全部 `rc=0`。

## 9. 仍未验证项

| # | 未验证 | 缺什么 |
|:--|:--|:--|
| 1 | A 的"jar FROM-CACHE 带回旧 stamp" | 实测 `jar` 不可缓存（`Not worth caching`），这条路**构造不出**；若将来 jar 变得可缓存，需要重测 |
| 2 | B 在**真实不使用 `--rerun-tasks`** 的 CI 增量场景下是否稳定 | 本批是本地顺序实验，未在 CI runner 上跑 |
| 3 | 移除 `stamp.built.at` 后 jar 是否能真正 FROM-CACHE / 可复现 | 需要一次独立实验（改 stamp 内容 + 产两次比较 sha256） |
| 4 | 两方案在 `plugin-mixin` 之外的模块（如 `core`）上的同一结论 | 本批只测 `:plugin-mixin` |
| 5 | 幂等性（同一 input 连续两次构建 sha256 相同） | **两方案都不通过**：A `e6fd9208 → 9e82d34c`，B `042be2b6 → 3e98bad3`；根因同为 `stamp.built.at` 墙钟时间，属 §5 同一问题 |
