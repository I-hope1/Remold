# agent JAR 字节不可复现：归档差分与归因

> **文档类型**：审计记录（实现状态与风险登记见 [`docs/status.md`](../../status.md)）

FIRST-DIVERGENCE META-INF/MANIFEST.MF — 仅 `date_time`（ZIP 条目时间戳）不同，内容一字未变
DIFF-CLASS 元数据
VERDICT ROOT-CAUSED

## 1. 环境指纹（每次构建）

| 轮次 | git | Gradle | JDK | task | 产物路径 | SHA-256（整包） |
|:--|:--|:--|:--|:--|:--|:--|
| r1 | `bdd7e78` | 9.7.1 | Temurin 25.0.5（JAVA_HOME=`/home/ubuntu/.jdks/temurin-25.0.5`） | `:core:shadowJar :plugin-mixin:jar --rerun-tasks` | `<worktree>/core/build/libs/remold-agent.jar` | `f1f2a177bacaf6d712d31b9fdbde94aa10d5520cc4956a4e8c82fdc71bae5082` |
| r2 | 同上 | 同上 | 同上 | 同上 | 同上 | `438ab0aed912746d820335ffccd5119de67cfde5c11011e86b681bad8aaa5f1b` |
| r3 | 同上 | 同上 | 同上 | 同上 | 同上 | `64c9b941b33efb9bbc778c081956f370fb56e392d1933bd4ad27f985e8b4b819` |

三次都是 `--rerun-tasks`（不是 `--rerun`），所以不存在「UP-TO-DATE / cache 命中」冒充「字节不稳」的可能；
每轮产物**立刻复制**到 `/tmp/jarrepro/r1|r2|r3/agent.jar`，无覆盖。产物路径用**任务输出目录下的精确文件名**
（`core/build.gradle:206` `archiveFileName.set('remold-agent.jar')`），非 glob；并校验包内确实含
`remold/AgentBootstrap.class` 等 606 个条目。

## 2. 三次 SHA 与 plugin 对照

agent 三次 SHA **互不相同**（§1）⇒ 漂移在 `bdd7e78` 上**稳定复现**。
**plugin-mixin 对照本轮未取到**：收集脚本里 `ls plugin-mixin/build/libs/plugin-mixin*.jar` 返回空（`plugin_path=` 为空），
该轮 plugin 读数缺失。**不追认**历史 `17ea7814…`，也不据此下「plugin 可复现」的结论。

## 3. 归档差分

| 层 | 读数 |
|:--|:--|
| 条目数 | 606 / 606 / 606 |
| 条目名称与**顺序** | 三轮**完全一致**（r1==r2==r3） |
| **逐条目解压内容 SHA-256** | **606 个条目全部一致**，无一差异 |
| 原始压缩字节大小（`compress_size`） | 三轮一致，**0 个条目不同** ⇒ 压缩级别稳定 |
| ZIP 元数据（`date_time`/`flags`/`extra`/属性） | **606/606 条目 `date_time` 全部不同**，其余字段一致 |

## 4. 首个差异条目与类别

`FIRST-DIVERGENCE META-INF/MANIFEST.MF`，唯一变化字段是 `date_time`：
r1 `03:05:44` → r2 `03:05:52` → r3 `03:05:58`（即**每轮构建时刻**）。第二个差异条目同样是 `date_time`，
依次是 `remold/AgentBootstrap.class`、`remold/AgentWatchCoordinator.class`……
类别：**`元数据`**（ZIP 条目时间戳），**不是**顺序、**不是**内容、**不是**同内容异压缩、**不是**条目增缺。

## 5. 内容级归因

**无内容差异可归因**：606 个条目解压后字节完全相同。逐项排除：

| 候选 | 读数 |
|:--|:--|
| class 常量池/字节码/调试信息 | **一致**（逐条目内容 SHA 相同） |
| 资源 | **一致** |
| `META-INF/remold-build-stamp` | **存在且一致**；字段为 `stamp.schema=1`、`stamp.product.id=agent`、`stamp.form=jar`、`stamp.git.sha=bdd7e78…`、`stamp.sources.fingerprint=5dc52f9a…`，**`stamp.built.at` 已不存在**（I1 的移除动作已落地），故它不是本次漂移来源 |
| Shadow 插件重写 | 条目名与顺序、内容、压缩大小全部一致 ⇒ **未见 Shadow 侧的非确定性** |

## 6. 任务级归因（**本节的机制判断已被 §11 更正**）

> **更正提示**：本节把写入者判为「归档任务本身」，方向**错误**。经 A2 批实测，Gradle 9.7.1 的
> `AbstractArchiveTask` 默认已是 `preserveFileTimestamps=false` / `reproducibleFileOrder=true`；
> 真正把「现在」写进 606 个条目的是 `shadowJar` 的 `doLast → writeStampIntoJar()` 整包重写。
> 本节原文**保留不删**以便追溯，正确结论见 §11。


`jar` / `shadowJar` 都是 `AbstractArchiveTask`，其 `preserveFileTimestamps` **默认 `true`**，而本仓库
`build.gradle` / `core/build.gradle` 里**没有任何** `preserveFileTimestamps` 或 `reproducibleFileOrder` 设置
（`grep` 无命中）⇒ 每个条目写入时带上源文件的 mtime，`classes` 目录在每轮 `compileJava` 后刚被重写 ⇒ 时间戳即当轮构建时刻。
`reproducibleFileOrder` 默认 `true`，与观测到的「顺序三轮一致」相符。

谁写的：**归档任务本身**（`shadowJar` → `core/build/libs/remold-agent.jar`），不是某个 `doLast`——`stamp` 由 `jar` 的
`doLast` 写入（本轮 `plugin-mixin/build.gradle` 路径），而 agent 侧的 stamp 在包内且**内容一致**，没有引入时间字段。

## 7. 已证实根因 vs 未证实假设

| 类别 | 内容 |
|:--|:--|
| **已证实** | 漂移发生在 **ZIP 元数据层**，字段为 `date_time`，覆盖 **606/606** 条目；内容层零差异；`preserveFileTimestamps` 未显式关闭（默认 true）与观测一致 |
| **已证实** | `stamp.built.at` **不在** agent stamp 内，排除「时间字段写进 stamp」这一嫌疑 |
| **未证实** | 历史两次 SHA（`0e852b3f…` 与 `f9dddad8…`）与本次机制是否同一：那两次构建若发生在 `built.at` 移除之前，其栈上还多一层原因；**旧产物不在，无法复算**，故两者的可比性**未验证** |
| **未证实** | 为何历史记录里 plugin-mixin 显示为可复现（`17ea7814…`）：本轮该读数缺失，需另测 |

## 8. 是否影响 AgentFreshness 与发行产物可信身份

- **AgentFreshness：不受影响。** 判据读的是产物自带的 stamp（产品 id / git sha / 源码指纹 / 逐类 pre-post），
  本次三轮这些值**完全相同**；漂移只在 ZIP 条目时间戳，不经任何判据。
- **发行产物字节身份：受影响。** 同一 HEAD 无法复算出同一 JAR SHA，因此「按 SHA 校验发行包」在本仓库**当前不成立**；
  能成立的是「内容哈希（逐条目解压后 SHA）稳定」。

## 9. 结论

VERDICT ROOT-CAUSED

范围限定：**在 `bdd7e78` 上**，agent JAR 整包 SHA 漂移的成因是 `AbstractArchiveTask` 的 `preserveFileTimestamps`
未关闭，导致 606 个条目的 `date_time` 每轮取构建时刻；**内容与条目顺序完全稳定**。历史两次 SHA 的跨轮可比性
**未验证**（旧产物已不可得），本结论不外推到那两次。

## 10. 复现

```
bash tests/adversarial/agent-jar-repro/build-and-collect.sh /tmp/jarrepro
python3 - <<'PY'   # 条目清单 / 逐条目内容 / 元数据三层差分
import zipfile
r=[zipfile.ZipFile(f'/tmp/jarrepro/{x}/agent.jar') for x in ('r1','r2','r3')]
print('order same:', [i.filename for i in r[0].infolist()]==[i.filename for i in r[1].infolist()])
print('dates differ:', sum(1 for a,b in zip(r[0].infolist(), r[1].infolist()) if a.date_time!=b.date_time))
PY
```

---

## 11. 机制更正（A2 批实测，取代 §6 的判断）

**§6 说「写入者是归档任务本身、不是 `doLast`」——这是错的。** 正确的是：**唯一把当轮时刻写进 606 个条目的，
是 `shadowJar.doLast → writeStampIntoJar()` 对整包的重写**。

### 11.1 三条独立证据

| 证据 | 读数 |
|:--|:--|
| Gradle 归档默认值实测 | 用一次性临时工程验证：Gradle **9.7.1** 的 `AbstractArchiveTask` 默认 `preserveFileTimestamps=false`（条目时间戳压成 `(1980,2,1,0,0,0)`）；显式设 `true` 才回到真实 mtime |
| 未被本次修改的归档任务 | `:core:jar`、`:plugin-mixin:jar` 三次构建整包 SHA **全同**（plugin 侧 `8e8642c2… ×3`，见 `46-plugin-jar-repro.md`）——它们**没有** `doLast` 重写环节 |
| 重写代码本身 | `writeStampIntoJar` 里 `out.putNextEntry(new java.util.zip.ZipEntry(entry.name))` **未设置 time、未保留 method** ⇒ `ZipOutputStream.putNextEntry` 给它当轮时刻 |

### 11.2 因此 §6 的两处结论作废

1. 「`preserveFileTimestamps` 默认 true 导致漂移」⇒ **作废**：默认已是 false。
2. 「写入者是归档任务本身，不是 `doLast`」⇒ **作废**：写入者正是 `doLast`。

### 11.3 修复与验证（见 `47-agent-jar-repro-fix.md`）
归档任务**显式**钉住两个属性（不依赖 Gradle 默认值，Gradle 9 起默认有变化），并在 `writeStampIntoJar`
里对每个条目（含 stamp 条目）`setTimeLocal(1980-02-01T00:00)` 且保留原 `method`。
修复后三次 `--rerun-tasks` 整包 SHA 全同 `7eb9745e… ×3`，606 条目内容与修复前逐字节相同，仅 `date_time` 归一化。

**这正是「只改一个属性修不好」的原因**：有两个写入者，只钉住归档任务，`doLast` 仍会把全部条目重新打上"现在"。

