# 残留 stash 评估：TYPE-CHANGED-FIELD 诊断日志 + 探针新鲜度前置断言

> **文档类型**：审计记录（只登记实测读数与判定；实现状态与验收证据以 [`docs/status.md`](../status.md) 为准）

本文件固化批次 SE 的只读评估：`stash@{0}`（2026-11-26，`WIP on main: d748899`）里两处改动的判定。评估全程只读
（`git stash show` / `git show stash@{0}:<path>`，未 `pop`、未 `drop`、未在任何分支提交），基线 `main@8433364`。
可复跑的断言脚本：`/tmp/stasheval/verify.sh`（22 条断言，本文件 §2 的读数即它打印的读数）。

## 1. stash 内容摘要（原始位置）

| 位置 | 内容 |
|:--|:--|
| `core/src/remold/ref/InitFix.java`（stash 版第 1961–1967 行，紧跟 `analyzePatch(...)` 之后、`publish` 之前） | 对 `diff.typeChangedFields` 逐个打印 `[TYPE-CHANGED-FIELD] <cls>.<field>: plan decision = <ABSENT (never reached the plan) \| decided.toString()>`，固定走 `RemoldAgent.log(...)` |
| `tests/src/TypeChangedFieldResetProbe.java`（stash 版第 132–208 行 + `main` 中 `assertAgentFreshFromBuild()`） | 新增 `assertAgentFreshFromBuild()` 与 `readResource` / `findBuiltClass` / `sha256` 三个辅助：拿**探针 classpath 里**的 `remold/ref/FieldValueGuard.class`、`remold/ref/InitFix.class` 的 SHA-256，与 `core/build/classes/java/main/` 下**同名构建产物**逐字节比对；构建产物缺失时 `note` + skip，最后要求 `compared > 0` |

## 2. 判定强度矩阵（实测读数）

用**真实的** `tests/src/AgentFreshness.java`（main 上现行实现）+ 真实 class 文件驱动，五种输入：

| # | 输入形态 | 读数 | 判定 |
|:--|:--|:--|:--|
| a | classpath 就是构建产物（Gradle 探针任务的真实形态），cwd=`<worktree>/tests` | `VERDICT ok=true passed=3 failed=0`，exit 0 | 绿 |
| b | classpath 首位放一份**与构建产物不一致**的 `remold/ref/InitFix.class`（`22bbe082d02f` vs `8b356510ec65`） | `CHECK-FAIL freshness: loaded remold/ref/InitFix.class matches the build output (22bbe082d02f)`，exit 1 | 红（有牙） |
| c | 资源可解析但 cwd 附近找不到构建产物（`cd /tmp`） | `CHECK-FAIL freshness: no agent class could be compared - the probe may be running stale code`，exit 1 | 红（fail-closed，不是静默空断言） |
| d | **`-javaagent` 指向一个装着不一致 `remold/ref/InitFix.class` 的 jar**，构建产物与 classpath 都新鲜 | `STALE-AGENT premain ran` + `VERDICT ok=true passed=3 failed=0`，exit 0 | **绿（盲区）**：这条断言从不读 agent jar |
| e | 真实 `core/build/libs/remold-agent.jar` 里的 `remold/ref/InitFix.class` vs 构建产物 | `8b356510ec65e321`（构建产物） / `acf0dca453bbfc05`（jar）；`remold/RemoldAgent.class` 为 `0975cda34005` / `cae3035f27797c3e` | 两者恒定不同 |

结论：它能证明的是"**探针 classpath 上的那份 agent 类 == 构建产物**"，不能证明"**JVM 实际加载的 `-javaagent` jar 是新的**"。
在 Gradle 任务形态下前者退化为自比对（`tests/build.gradle:55` 的 `implementation project(":core")` 把
`core/build/classes/java/main` 放进探针 classpath，而 `findBuiltClass` 读的正是同一目录），因此 (a) 恒绿。

## 3. 现有防线清单，以及为什么这层比断言层更硬

| 防线 | 位置 | 覆盖范围 |
|:--|:--|:--|
| 探针任务强制重建 agent | `tests/build.gradle:1513`（`remoldAgentDcevmProbe` 内 `dependsOn project(":core").tasks.named("shadowJar")`） | 每个 DCEVM 探针运行前 jar 必然重建 → "吃旧 jar" 在 Gradle 探针里不发生 |
| agent 由 jar 承载 | `tests/build.gradle:1527`（`-javaagent:${coreAgentJarPath}`） | 说明被执行的字节来自 jar 而非 classpath |
| 发布物无测试缝 | `tests/build.gradle:1968`（`check.dependsOn ... verifyReleaseAgentHasNoTestSeam`） | 另一件事（发布 agent 不含测试钩子），不管新鲜度 |
| 载体自建 agent | `tests/adversarial/*/build.sh`（从 `api/src`+`core/src` 现场编译） | 载体探针的 agent 天然来自当前源码 |
| 探针新鲜度断言 | `tests/src/AgentFreshness.java`，接入 5 个探针（含 `TypeChangedFieldResetProbe:141`） | 只覆盖"classpath 副本 vs 构建产物"，见 §2(d)(e) |

判定：**构建期依赖（重建 jar）比运行期断言更硬**——它让"陈旧"这一状态不可达；断言层只能在"已经拿到一份陈旧字节"之后
做事后判定，而且它拿到的那份字节不是被 `-javaagent` 执行的那份。

## 4. jar 盲区与两种硬化方向（只登记方向，未实施）

- **盲区**：`AgentFreshness.verify` 只做两件事——`getResourceAsStream` 读 classpath、按 cwd 相对路径读
  `core/build/classes/java/main`；代码里没有任何路径读取 `-javaagent` jar（既没有 jar 路径输入，也不解析
  `sun.java.command`）。§2(d) 实测在"运行中的 agent 确实陈旧"时仍报绿。
- **为什么 raw 字节比对不可直接扩展**：`core/build.gradle:97` 的 `relocate 'org.objectweb.asm'` 把 ASM 重定位到
  `remold.internal.asm`，凡引用 ASM 的类在 jar 内外的常量池必然不同（§2(e) 两组读数），逐字节比较恒定不等 →
  直接比 jar 必然假红。
- **方向 A（与 relocate 一致的规范化）**：比对前把两侧类按同一份重定位表规范化（或从 jar 内取类、用同一 shadow
  规则反变换），再比常量池/指令流；代价是要与 Gradle 的 relocate 配置保持一致，配置漂移会导致假红/假绿。
- **方向 B（构建写入 build-stamp，探针校验）**：构建在 jar 内写入一个资源（源码 HEAD、构建时间、参与类的哈希
  清单），探针从**运行中的 agent**（`AgentBootstrap` 侧）读回该 stamp 并与当前 workspace 的 HEAD/哈希比对。
  可同时把"被比较类数 < 期望数"判红（现行实现只在 `compared == 0` 时判红，部分类被 skip 仍可能整体绿）。

## 5. 调试日志那条的结论

main 已有结构化实现：`InitFix.typeChangedState`（`core/src/remold/ref/InitFix.java:291`）、原因枚举
`TYPE_CHANGED_REASONS`（:302）、输出点 `:2519`（decision 为 null → `state=not-candidate reason=key-mismatch`，走 `warn`）
与 `:2525`（rejected → `state=rejected reason=<enum>`，走 `warn`），accepted 走 `log`；格式由
`tests/src/remold/TypeChangedFieldLogFormatTest` 钉死。stash 版打印的是 `plan decision = decided.toString()`（自由文本，
破坏"日志是接口"的口径），且 **ABSENT 分支也走 `log(...)`（默认关闭）**——移植会把 main 已经可见的
`state=not-candidate` 告警降级成默认不可见，属于可见性倒退。判定：无独立诊断价值，重复且更弱。

## 6. 结论

**REDUNDANT**：两处都已被 `main@8433364` 的更强形态取代（结构化三态日志 + 格式测试；`AgentFreshness` 集中入口 + 5 探针接入 +
构建期强制重建 jar）。不 PORT。原 `stash@{0}` 无独有内容，**可删，由 Lead 执行**（本批次未 `pop`/`drop`）。

## 7. 复现

```bash
bash /tmp/stasheval/verify.sh     # 22 条断言：§1 内容、§2 (a)~(e)、§3 防线、§5 日志口径、stash 前后计数不变
```

需要该 worktree 已构建 `:core:classes` 与 `:core:shadowJar`（`/tmp/se-eval/` 下放着不一致的 `InitFix.class`、
stand-in `-javaagent` jar 与驱动 `Harness`）。
