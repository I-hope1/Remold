# CI-BUILD-X03：release.yml 的可复现性发布阻断门

> **文档类型**：实测记录（实现状态、验收证据与残余风险见 [`docs/status.md`](../../docs/status.md)）

本文件登记 **tag 发布路径上的阻断门**：谁必须通过、发布用哪份产物、prerelease tag 如何被隔离，
以及**每条保护自己的负对照**。探针与判据本体见 [`47-agent-jar-repro-fix.md`](47-agent-jar-repro-fix.md)；
PR 侧的按需接线见 [`51-agent-jar-repro-ci.md`](51-agent-jar-repro-ci.md)。

GATE-CONTRACT `agent-jar-repro-release` 在 `push.tags: v*` 与 `workflow_dispatch` 上**无条件**运行（无 `if:`、无 workflow-level `paths`），三轮强制重建并要求 `VALIDATED-SHA == $GITHUB_SHA`；`publish` 的 `needs` 第一位就是它，gate 失败/跳过/取消时 publish 根本不运行

ARTIFACT-SAME-SOURCE publish 不再自己产出可发布的 agent jar：它下载 gate 的 `agent-jar-repro-gate` artifact，把 `gate-out/remold-agent.jar` 的 SHA-256 与 gate record 的 `AGENT-JAR-SHA256` 比对，**再**与本 commit 本地 `assemble` 的 `core/build/libs/remold-agent.jar` 比对，任一不等即 `exit 1`

PRERELEASE-ISOLATION `v*-rc.*`（及 `-alpha/-beta/-preview/-SNAPSHOT`）跑完整 tag workflow 与 gate，但 **Plugin Portal 发布**与**GitHub Release 创建/更新**两步的 step 级 `if:` 都带 `is_prerelease != 'true'`，产物改走 `release-assets-prerelease` artifact

## 1. 现状与外泄风险（改动前实测）

改动前的 `release.yml` 有三处会在**临时 tag 上真的做事**，不是理论风险：

| 位置（改动前行号） | 条件 | 后果 |
|:--|:--|:--|
| `:480` Plugin Portal | `if: github.event_name != 'workflow_dispatch' \|\| !inputs.dry_run` | tag push 无条件为真；版本取自 `gradle.properties`（`0.3.0`）而**不是 tag 后缀** ⇒ 推 `v0.3.0-rc.0` 会把**正式 0.3.0** 发到 Portal |
| `:505` GitHub Release | 同一条 | 会创建/更新 `v0.3.0-rc.0` Release 并上传资产 |
| `:377` `publish.needs` | `[test, test-dcevm, p05-probe, build-native, verify-macos, verify-windows]` | **没有任何可复现性 gate** |
| `:425` 资产装配 | `cp core/build/libs/remold-agent.jar release-assets/…` | 发布用的是本次 `assemble` 的副本，**没有**"发布的就是被验证的那份"的证据 |

删除 tag 不会撤销已发布的 Portal 版本，也不保证清掉 GitHub Release ⇒ 必须先做隔离，再谈真实 tag 验证。

## 2. gate job 契约

```
agent-jar-repro-release
  needs: build-native          # core/libs 原生库与 build-jars 同口径
  （无 if:）                    # tag push / dispatch 都真跑
  steps: checkout(fetch-depth 0) → native libs → JDK25 → gradle
         → selftest.py          # 判据自身的自测，46+ 条
         → release-gate.sh $EVIDENCE $GITHUB_SHA 3
         → 记录写进 job summary（if: always()）
         → 上传 agent-jar-repro-gate（if: always()）
```

`release-gate.sh` 做两段：先跑 `verify-reproducibility.sh`（三轮 `--rerun-tasks`），再由
`judge-release-evidence.sh` 判证据。判据与采集**分成两个脚本**，因为判据要能在**伪造证据**上被测——
只在好证据上跑过的拒绝规则等于没测过（`selftest.py` 的 `release_gate_suite` 就是这样构造的）。

`judge-release-evidence.sh` 的拒绝分支（各自独立，不共用一个 exit）：

| 触发 | 退出码 | record 里的失败行 |
|:--|:--:|:--|
| expected commit 为空/unknown | 2 | `expected-commit-unknown` |
| `record.txt` 缺失 | 2 | `no-record` |
| `VALIDATED-SHA` 缺失 | 2 | `no-validated-sha` |
| **`VALIDATED-SHA` ≠ 发布 commit** | **1** | `validated-sha-mismatch` |
| 缺 `r1/agent.jar` | 2 | `no-round-jar` |
| 读不到 r1 的整包哈希 | 2 | `no-recorded-round-hash` |
| **r1 归档与 record 读数不符** | **1** | `round-jar-hash-mismatch` |
| **promote 后副本变样** | **1** | `promoted-copy-mismatch` |
| **少于 3 轮** | **1** | `rounds-too-few` |

## 3. 产物同源：两处独立比对

`publish` 的 `prepare` 步骤里，agent jar **不再来自本地 `assemble`**：

1. `GATE_SHA`（record 的 `AGENT-JAR-SHA256`）必须等于 `sha256sum gate/gate-out/remold-agent.jar`；
2. 该值还必须等于 `sha256sum core/build/libs/remold-agent.jar`（本 commit 自己的构建）。

只做第 1 条挡不住"gate 验了 A、publish 发了 B"；只做第 2 条挡不住"gate 验的是另一个 commit"。
另外 `prepare` 还会 `grep '^GATE-GATE-PASS true$'`，因此**失败的 gate 即使产物被手工塞进来也发不出去**。

## 4. prerelease 隔离覆盖表（逐个外部写操作）

保护**必须下沉到 step 级**：Plugin Portal 与 GitHub Release 同属 `publish` job，写在 job 级无法分开保护，
"只去掉 Portal 保护"的变异就会存活。

| 外部写操作 | 所在位置 | 改动前 | 改动后 | 负对照 |
|:--|:--|:--|:--|:--|
| Gradle Plugin Portal 发布 | `publish` step `:480` | tag push 即发（读 `gradle.properties` 版本） | `if: (…dry_run) && steps.prepare.outputs.is_prerelease != 'true'` | `release Plugin Portal loses the prerelease guard (Release keeps it)` **rejected** |
| GitHub Release 创建/更新 | `publish` step `:505` | tag push 即建/更新 | 同一道 `is_prerelease` 闸 | 同上的对称变异亦被拒绝（保护缺一即报） |
| 构建资产上传（prerelease 用） | `publish` 新增 step | 无 | `if: steps.prepare.outputs.is_prerelease == 'true'` → `release-assets-prerelease` artifact | 无 artifact 步骤会被 §5 的断言拒绝 |

`is_prerelease` 由 `prepare` 从 **tag 名**判定（`*-rc.*` / `*-rc` / `*-alpha.*` / `*-beta.*` / `*-preview.*` / `*-SNAPSHOT*`），
与版本号无关——这正是漏洞的来源：版本号来自 `gradle.properties`，tag 后缀才是发布意图。

### 4.1 缺凭据不是"少发一个渠道就算了"

`Plugin Portal` 那一步只在**正式发布路径**被执行到（prerelease 与 `dry_run` 在 `if:` 处被拦掉）。所以
"走到这一步却没有凭据"不是可容忍的降级，而是**部分发布**：GitHub Release 会成功，Portal 上没有对应版本，
而整次发布看起来是绿的。改动后：

| tag 类型 | `GRADLE_PUBLISH_KEY/SECRET` 缺失时 |
|:--|:--|
| `v0.3.0-rc.*` | 本步 **skipped**（凭据无关，允许跳过） |
| 正式 `v0.3.0` | 本步执行 ⇒ **`::error::` + `exit 1`**，禁止"只发一半" |

拿不到凭据值也不该由发布流程猜：要么补 secret，要么显式删掉这一步并留下决策记录。仓库当前
两个 secret **均存在**（只核对名称，未读取值）。

## 5. `verify-ci-gate.py` 新增断言（release 层）

新增 `check_release_layer()`，8 条结构断言 + 8 条负对照（总数 23 → **31**）：

| 断言 | 对应缺陷 |
|:--|:--|
| gate job 存在 | 删 job |
| gate **无 `if:`** | 让 tag push 静默跳过 |
| gate 无 `continue-on-error` | 允许软失败 |
| gate 真的跑 `release-gate.sh` | 空壳 job |
| gate 钉 `$GITHUB_SHA` / `github.sha` | 验的不是本次 commit |
| gate 上传 `agent-jar-repro-gate` | 无产物可供同源校验 |
| `push.tags` 存在且**无 `paths`/`paths-ignore`** | tag 通道永不产生结果 |
| `publish.needs` 含 gate | 绕过阻断 |
| `publish` 及其任何 step 无 `continue-on-error` / `always()` | 软失败与绕过 |
| `prepare` 引用 `gate/gate-out/remold-agent.jar` | 发布另一份 |
| `prepare` 含 `AGENT-JAR-SHA256` + `sha256sum` | 无机械比对 |
| `prepare` 同时对比 `core/build/libs/remold-agent.jar` | 不证明是本 commit 的字节 |
| `prepare` 含 `GATE-GATE-PASS` | 失败 gate 被绕过 |
| `publish` 下载该 artifact | 同源断裂 |
| `prepare` 产出 `is_prerelease` | 隔离无来源 |
| 两个外部写 step 都检查 `is_prerelease` | 只保护一个 |
| prerelease 有 artifact 上传 | 预演不可观测 |

**灵敏度对照（判据确实有牙）**：把**改动前**的 `release.yml` 交给同一份检查 ⇒
`VIOLATION release.yml: missing the 'agent-jar-repro-release' job`，退出码 **1**。

## 6. 变异结果（逐条 KILLED）

| 变异（施加到实现上） | 施加后 `verify-ci-gate.py` 的第一条 violation | 结果 |
|:--|:--|:--|
| 删 gate job 并修好 `needs` | `missing the 'agent-jar-repro-release' job` | KILLED |
| 从 `publish.needs` 删 gate | `'publish' does not need 'agent-jar-repro-release'` | KILLED |
| gate 加 `if:`（只在 dispatch 跑） | `carries an 'if:', so a tag push can skip` | KILLED |
| gate 加 `continue-on-error: true` | `is allowed to fail softly` | KILLED |
| 外部写 step 改 `if: always()` | `uses always(), which survives a skipped or failed gate` | KILLED |
| **只去掉 Portal 的 `-rc.` 保护** | `external write step 'Publish Gradle plugin…' does not check is_prerelease` | KILLED |
| 发布改用本地 `assemble` 产物 | `the agent jar is not taken from the gate artefact` | KILLED |
| `push` 加 `paths:` 过滤 | `push trigger carries a paths filter` | KILLED |

另有三条**发布路径**的负对照（真实证据上跑，见 §7）：错 commit ⇒ `exit 1` + `validated-sha-mismatch`；
篡改 gate 产物 ⇒ `exit 1` + 哈希不符；record 改成 `GATE-GATE-PASS false` ⇒ `exit 1` + 拒发。
以及 `selftest.py` 新增 **13 条** release-judge 用例（伪造证据，覆盖 §2 表中每条拒绝 + promote 行为）。

## 7. 本批真实读数

| 检查 | 读数 |
|:--|:--|
| `release-gate.sh /tmp/relgate <HEAD> 3`（本 worktree，真跑） | **exit 0**；三轮整包 SHA 全同 `d5c6baa5…7bb6`，`entries=606`，`content_hash_set` 三轮一致；`VALIDATED-SHA == HEAD`；promote `gate-out/remold-agent.jar` 同哈希 |
| 同证据 + 错 commit（`deadbeefcafe`） | **exit 1**，`GATE-FAILURE validated-sha-mismatch validated=edaf417c… expected=deadbeefcafe` |
| 同源校验：本地构建与 gate 产物一致 | **exit 0**，`::notice::agent jar is the gate-validated artefact (sha256=d5c6baa5…)` |
| 同源校验：本地构建被篡改 1 字节 | **exit 1**，`this commit's own assemble produced 27723fb7…, the gate validated d5c6baa5…` |
| 同源校验：gate 产物被篡改 1 字节 | **exit 1**，`the jar about to be published hashes to 1e5e6881… but the gate recorded d5c6baa5…` |
| 同源校验：record 改成 `GATE-GATE-PASS false` | **exit 1**，`the gate record does not read GATE-GATE-PASS true` |
| `verify-ci-gate.py` | **exit 0**，`CI GATE OK (structure + behaviour, 31 negative controls rejected)` |
| `selftest.py` | **exit 0**，**65 用例**（46 → 65：13 条 release-judge、2 条脚本契约、2 条 push 通道、2 条 wiring 变异） |
| 灵敏度：改动前的 `release.yml` | **exit 1**，`missing the 'agent-jar-repro-release' job` |
| `./gradlew check` | 见 §8 与战报（含 doc 守卫） |

## 7.1 真实 tag push 验证（2026-12-11，`v0.3.0-rc.0` → `6932b7e`）

用户专门批准了一次性临时 tag。它跑的是**真实 tag 事件**，不是 `workflow_dispatch`：

| 检查项 | 读数 |
|:--|:--|
| run 事件与 ref | `event=push`、`ref=v0.3.0-rc.0`、`sha=6932b7e7d92030df657084a732fb40404e110273`、**jobs=9**（不是 `total_count=0`） |
| gate job | `Release gate: agent JAR reproducible from this tag's commit` **success**；全部 9 步 success |
| 三轮 | `round r1/r2/r3: 41583e0c…92035` **全同** |
| 提交同一性 | `VALIDATED-SHA 6932b7e7d92030df657084a732fb40404e110273` == tag 指向的 commit |
| gate 记录 | `GATE-GATE-PASS true`、`ROUNDS 3`、`AGENT-JAR-SHA256 41583e0c…92035` |
| artifact | `agent-jar-repro-gate`（2 236 623 B）已上传 |
| publish 前置 | `Prepare Release Assets` **success** ⇒ 本地构建与 gate 产物**一致**，**没有**在 SHA 比对处失败 |
| 同源 notice | `agent jar is the gate-validated artefact (sha256=41583e0c…)` |
| prerelease 判定 | `Preparing a prerelease tag: v0.3.0-rc.0 -> is_prerelease=true` |
| **Plugin Portal** | **skipped** |
| **GitHub Release** | **skipped** |
| prerelease 产物 | `release-assets-prerelease`（6 045 886 B）已上传 |
| GitHub Release 残留 | `gh release view v0.3.0-rc.0` ⇒ **release not found** |
| Portal 0.3.0 | `maven-metadata.xml` 最新为 `0.2.8`；`…/0.3.0/gradle-plugin-0.3.0.jar` ⇒ **HTTP 404** |
| tag 清理 | 远端与本地均已删除；workflow run 与两个 artifact 保留作证据 |

**三种"跳过"必须区分**（用户明确要求）：这里 `Prepare Release Assets` 是 **success**，两个外部写步骤是因为
`is_prerelease=true` **各自跳过**——即 prerelease 隔离条件在真实执行中被分别触发，而不是"前一步失败导致后面
全跳"。后者只能证明 fail-closed 阻断，不能声称条件被验证过。

**副产品**：publish job 的本地构建与 gate artifact 字节一致，且两者跑在**不同 runner** 上 ⇒ 这是
"跨 runner 字节一致"的第一条实测读数（此前只记"跨 JDK/Gradle 未验证"）。范围仍限于本 runner image
与本次工具链，不外推到其它版本。

## 8. 未完成项（不宣称做到）

1. **正式 `v0.3.0` 仍未批准、未打 tag、未发布。** 临时 tag 的验证读数见 §7.1，它只证明
   "tag 路径会把门跑起来并挡住外部写"，不构成正式发行授权。
2. **`workflow_dispatch` dry_run 不能替代 tag push 验证**：它走的是 `inputs.dry_run` 分支，
   与 tag 事件的 `is_prerelease` 分支是两条路径；用它宣称"tag 路径已验证"是错的。
3. `publish` 仍会 `assemble` 出本地 agent jar（用于 §3 的第二处比对），这份**不发布**；
   保留它是为了让"gate 的字节 == 本 commit 的字节"可证。
4. Portal 步骤原有的幂等跳过（版本已在 Portal 上则 `exit 0`）未改动，属既有行为。

## 9. 复现

```sh
# 判据自测（无构建、无网络）
python3 tests/adversarial/agent-jar-repro/selftest.py
python3 .github/workflows/verify-ci-gate.py            # 31 negative controls
python3 .github/workflows/verify-ci-gate.py --controls # 每条的读数

# 真跑发布门（三轮强制重建；需要 core/libs 原生库）
./gradlew --stop        # 隔离 worktree 里旧 daemon 可能在沙箱策略变更后失效
bash tests/adversarial/agent-jar-repro/release-gate.sh /tmp/relgate "$(git rev-parse HEAD)" 3
cat /tmp/relgate/gate-record.txt
```
