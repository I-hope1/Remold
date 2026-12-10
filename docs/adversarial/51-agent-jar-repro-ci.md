# agent JAR 可复现性接入 CI：scope 在 job 内部判定，publish 通道不设门

> **文档类型**：实测记录（实现状态、验收证据与残余风险见 [`docs/status.md`](../../docs/status.md)）

本文件登记两件事：**接线契约**（什么时候真的跑三次强制重建、什么时候只留 NOT-IN-SCOPE 记录）与
**本批的真实读数**。探针与判据本身见 [`47-agent-jar-repro-fix.md`](47-agent-jar-repro-fix.md)、
[`45-agent-jar-repro.md`](45-agent-jar-repro.md)；接线总表见 [`03-ci-wiring.md`](03-ci-wiring.md)。

## 1. 判定契约：为什么不用 workflow-level `paths`

`paths:` / `paths-ignore:` 写在工作流或 job 上时，**命中不到就根本不产生 run**：PR 上这条检查既不是绿也不是红，
而是永远停在 "Expected — Waiting for status to be reported"。本仓库已经因为同一理由把 `core/**` 的判定放进
`core-pr-adversarial-gate` 的 job 内部（`docs/testing/ci-merge-gate.md`），本批沿用同一条纪律：

- 工作流触发**不变**（`pull_request` 的 `types` 仍只有 `opened / synchronize / reopened`，不新增 `paths`）；
- 过滤发生在 job 内部：`tests/adversarial/agent-jar-repro/scope.py` 读 `git diff --name-only base...head`
  （三点、以 merge-base 为基线），输出恰好一行判定，进 `$GITHUB_STEP_SUMMARY` 与 artifact；
- 条件步骤的经典失败形态是"两个分支都没跑、job 却在没有读数的情况下变绿"。因此 job 末尾有一个
  **无条件**的 verdict step（`if: always()`），只读证据目录并 fail-closed（`verdict.py`）。

## 2. 通道矩阵（三条都不带 path filter，也不带标签守卫）

| 通道 | 触发 | 是否强制三次重建 | 判据 |
|:--|:--|:--|:--|
| PR | `pull_request`（opened / synchronize / reopened） | 命中构建输入 → 是；未命中 → 否 | `scope.py` 的规则表；清单不可信（diff 失败 / SHA 缺失）时 **fail-closed 判 IN-SCOPE** |
| push（main） | `push: branches: [main]` | **是**（无条件） | main 上的提交就是发布 tag 的来源，不允许"没改构建文件所以不验" |
| nightly | `schedule: cron '0 18 * * *'` | **是**（无条件） | 独立执行能力，不依赖标签或路径 |
| 手动 | `workflow_dispatch` | **是**（无条件） | 同上 |

构建输入规则（`scope.py` 的 `BUILD_INPUT_RULES`，路径前缀精确匹配，共 6 条）：

| rule id | 覆盖路径 | 为什么算构建输入 |
|:--|:--|:--|
| `release-archive-script` | `core/build.gradle(.kts)`、`plugin-mixin/build.gradle(.kts)` | `shadowJar` 配置与 `writeStampIntoJar()` 都在这里；`plugin-mixin` 的归档是同一次运行重建的对照 |
| `root-build-logic` | `build.gradle(.kts)`、`settings.gradle(.kts)`、`gradle.properties` | 版本号进入归档名与 stamp；模块拓扑影响打包内容 |
| `gradle-wrapper` | `gradlew`、`gradlew.bat`、`gradle/**` | 归档写入器本身（Gradle 版本的默认值就是上一批漂移的潜伏点） |
| `buildsrc` | `buildSrc/**` | 编进构建本身的逻辑 |
| `repro-gate-itself` | `tests/adversarial/agent-jar-repro/**` | 改测量口径必须重跑测量 |
| `ci-wiring` | `.github/workflows/ci.yml`、`.github/workflows/release.yml`、`.github/workflows/verify-ci-gate.py` | 能关掉这道门的改动，必须先把门开起来跑一遍 |

**刻意排除**：`core/src/**`、`tests/src/**` 等源码改动。它们改的是归档**内容**，不是归档**格式**——
内容由 `./gradlew check`（JUnit + `verifyAgentBuildStamp`）覆盖，本门只回答"同样的源码能否产出同样的字节"。
把源码也算进 IN-SCOPE 会让每条 PR 都跑三次重建，且不会多测出任何东西。

## 3. 本批的两条真实判定读数

命令：`python3 tests/adversarial/agent-jar-repro/scope.py --event pull_request --status diff --files-file <清单>`，
清单由 `git status --porcelain`（本批工作树）与一份纯文档清单各自生成；HEAD `47fa99b`。

```
NOT-IN-SCOPE reason=no-build-input-change event=pull_request changed_files=2 matched=none
```

```
IN-SCOPE reason=build-input-change event=pull_request changed_files=8 matched=ci-wiring:.github/workflows/ci.yml,repro-gate-itself:tests/adversarial/agent-jar-repro/record.py,repro-gate-itself:tests/adversarial/agent-jar-repro/scope.py,repro-gate-itself:tests/adversarial/agent-jar-repro/selftest.py,repro-gate-itself:tests/adversarial/agent-jar-repro/verdict.py,repro-gate-itself:tests/adversarial/agent-jar-repro/verify-reproducibility.sh,repro-gate-itself:tests/adversarial/agent-jar-repro/wiring_check.py
```

（第一条的 `changed_files=2` 是 `docs/status.md` + `README.md`；`matched=none` 即"没有构建输入命中"。
第二条是本批自己的改动集：它命中 `ci-wiring` 与 `repro-gate-itself`，所以本批的 PR 会真的跑三次重建。）

## 4. 证据形状：record.txt 到底记了什么

`verify-reproducibility.sh` 在每轮 `--rerun-tasks --no-build-cache` 之后把产物复制出仓库，然后写
`comparison.txt`（`compare_archives.py`，逐条目对账）与 `record.txt`（`record.py`，发布记录）：

| 记录项 | 来源 | 本机实测读数（HEAD `f3ef881`，三轮，见 §5） |
|:--|:--|:--|
| `VALIDATED-SHA` | 每轮构建前 `git rev-parse HEAD` | `f3ef8818f4ff455b04e8e2b6d16797b75b6fa666` |
| `ROUNDS` | 实际轮数 | `3` |
| 每轮整包 SHA-256 | `sha256(agent.jar)` | `8222b90b…757` ×3 |
| 逐条目内容哈希 | `sha256(decompressed entry)`，有序对集合的摘要 + `entry-content.tsv` 明细 | `content_hash_set=9e1fc85b…4aea` ×3，606 条目 |
| ZIP timestamp | 每个条目的 `date_time` | `ZIP-TIMESTAMP-VALUES 1 (1980-02-01T00:00:00)`、`differing entries: 0` |
| 条目顺序 | 条目名序列 | `ENTRY-ORDER-SAME yes` |
| compression metadata | `compress_type` / `CRC` / `compress_size` / `flag_bits` | 四个字段各 `0` 差异条目 |

整包 SHA 绑定 HEAD 是设计行为（`stamp.git.sha/short/dirty` 属 provenance，见
[`47-agent-jar-repro-fix.md`](47-agent-jar-repro-fix.md) §3）；跨 HEAD 复算得到不同整包 SHA 不构成漂移，
"内容未变"看的是逐条目解压内容哈希。

`--no-build-cache` 是本批新增的一半判据：`--rerun-tasks` 只关掉 UP-TO-DATE，**不关 build cache**，
而"三次都从缓存还原同一个归档"与"三次真的构建出同一个归档"读数完全一样。

## 5. 本机等效演练（真实三轮构建 + 真实 verdict 链）

| 步骤 | 命令 | 读数 |
|:--|:--|:--|
| 判定逻辑自测 | `python3 tests/adversarial/agent-jar-repro/selftest.py` | `SELFTEST PASS (46 cases …)`，exit 0 |
| 三轮强制重建 | `bash tests/adversarial/agent-jar-repro/verify-reproducibility.sh /tmp/x2-final 3` | exit 0，`RESULT PASS`，16.7 s |
| verdict：IN-SCOPE 分支 | `verdict.py --evidence /tmp/x2-final --head f3ef881… --rounds 3` | `VERDICT PASS verdict=in-scope rounds=3`，exit 0 |
| verdict：NOT-IN-SCOPE 分支 | 同上，证据目录只有 `scope.txt` | `VERDICT PASS verdict=not-in-scope …`，exit 0 |
| verdict：fail-closed | 同 IN-SCOPE，但删掉 `record.txt` | `VERDICT FAIL` + `::error::… left no record.txt`，exit 1 |
| 既有 CI 结构门 | `python3 .github/workflows/verify-ci-gate.py` | `CI GATE OK`（23 条负对照仍全部被拒，required context 名字未动） |
| 接线结构门 | `python3 tests/adversarial/agent-jar-repro/wiring_check.py` | `WIRING OK`（`selftest.py` 内另有 9 条接线负对照） |

**没做的事**：`.github/workflows/ci.yml` 的新 job **没有在真实 GitHub runner 上跑过**（本地无法触发）。
上面所有读数来自本机能真跑的部分：判定脚本、三轮构建、verdict 三态、两道结构门。CI 上的 yaml 语义
（`if:` 求值、artifact 上传路径）属推断，不是已观测。

## 6. publish 不可绕过：做到了哪一层，缺哪一层

- **已做到**：`push: main` 与 `schedule` / `workflow_dispatch` 上**无条件**跑三次强制重建；
  main 上的提交就是发布 tag 的来源，因此"发布用的提交"必然带着一次完整可复现性验证的读数，
  且任何失败都在 main 上先红。判定口径不依赖标签、不依赖路径、不依赖人记得去打标签。
- **未做到（本批写作用域之外）**：`release.yml`（tag `v*` 触发发布）**没有** `needs` 到这道门。
  跨 workflow 文件无法表达 `needs`，所以真正的 publish 阻断需要在 `release.yml` 里加一步
  `bash tests/adversarial/agent-jar-repro/verify-reproducibility.sh "$RUNNER_TEMP/jar-repro" 3`
  （或把 `record.txt` 作为发布前置证据）。本批的边界只允许改 `ci.yml`，因此这一条如实挂在这里，
  不宣称"publish 已被阻断"。
- 同理：`.github/workflows/verify-ci-gate.py` 尚未把本 job 的接线纳入它的结构断言（该文件不在本批
  写作用域）；当前用它的是 `tests/adversarial/agent-jar-repro/wiring_check.py`，由 `selftest.py`
  在每条 PR 的 job 内执行——它能挡住"job 还在但被改哑"，挡不住"job 被整段删掉"（那需要
  `verify-ci-gate.py` 侧的断言，属后续批次）。

## 7. Required Check 语义：未改动

- `core-pr-adversarial-gate` 的 context 名（`Core PR Adversarial Gate (core/** needs a real probe run)`）、
  它的 `needs: [fast-probes]`、`if: always()`、无 `paths`、步骤无 `if:` —— 全部未动；
  `python3 .github/workflows/verify-ci-gate.py` 的 `CI GATE OK` 与 23 条负对照是本条读数的证据。
- 新 job 的名字是 `Agent JAR Reproducibility (build inputs / publish / nightly)`，与既有 required
  context 不共享前缀，不会被误当成 required check；Fast Gate（`fast-probes`：`verifyAgentBuildStamp`
  + `initFixOracle`/`tests:test` + `agent-freshness --strict`）未删除、未放宽、未改名。
- 新 job `needs: build-native`：三次重建打包的是同一次运行的 `native-libraries` artifact，
  "验证的 jar"与"要发布的 jar"同源。

## 8. 复现

```
# 1) 判定逻辑 + 记录/verdict/接线四层自测（无构建、无网络）
python3 tests/adversarial/agent-jar-repro/selftest.py

# 2) 单条 scope 判定（清单可用 git diff --name-only base...head 生成）
python3 tests/adversarial/agent-jar-repro/scope.py --event pull_request --status diff --files-file changed.txt

# 3) 三轮强制重建 + 逐条目对账 + record.txt / entry-content.tsv
bash tests/adversarial/agent-jar-repro/verify-reproducibility.sh /tmp/jarrepro 3

# 4) CI 里的最终判定（只读证据目录）
python3 tests/adversarial/agent-jar-repro/verdict.py --evidence /tmp/jarrepro --head "$(git rev-parse HEAD)" --rounds 3

# 5) 接线结构门（本批新增）与既有 CI 结构门
python3 tests/adversarial/agent-jar-repro/wiring_check.py
python3 .github/workflows/verify-ci-gate.py
```
