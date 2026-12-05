# CI-X01-V3 · schedule 触发的真机验收（run `47455928429`）

> **文档类型**：实测记录（只登记读数；机制状态以 [`docs/status.md`](../status.md) 为准）

## 1. 这次 run 的身份

| 项 | 读数 |
|:--|:--|
| workflow | `Adversarial Full` |
| 触发 | **`event=schedule`**（非 dispatch、非 label） |
| 被验证提交 | `sha=b40c5f2183f8`（当时的 main 头） |
| 结论 | **`success`** |
| 开始时间 | `2026-12-05T00:39:17Z` |

**这一条回答的是"定时层真的会自己跑"**：不依赖任何人工动作，schedule 触发了全量层，并且跑在当时的 main 上。

## 2. job 级读数（实测，含耗时）

| job | 结论 | 起 | 止 | 时长 |
|:--|:--|:--|:--|:--|
| `Build Native Libraries (Linux, Android, macOS & Windows)` | success | 00:39:19 | 00:41:14 | **1m55s** |
| `Adversarial Full (label, not required)` | success | 00:41:32 | 00:52:22 | **10m50s** |

两条 job 名都与设计一致：全量层 job 名带 **`(label, not required)`** 后缀，与 required context 明显不同名（见 §3）。

## 3. required 不受影响（实测）

```
gh api repos/I-hope1/Remold/branches/main/protection -q .required_status_checks.contexts
→ ["Core PR Adversarial Gate (core/** needs a real probe run)"]
```

- **required context 只有一条**，与全量层 job 名（`Adversarial Full (label, not required)`）**不同名**；
- 因此 schedule 跑全量**不会**产生新的 required 结论，也不会把 PR 卡住——这与"全量层不作 required"的设计一致；
- 这次 run 里**没有** `Core PR Adversarial Gate` job（它不是 PR 事件），所以本次运行**不改变**任何 PR 的 required 状态。这是"不污染"的直接证据。

## 4. 五档计数：**已取到**（来自 run artifact，不是日志文本）

上一版这一段把结论写成"未取到"——那是**找错了地方**：五档计数不在 job 日志里，在 **artifact
`adversarial-full-report`** 里。以下读数取自 `gh run download 47455928429 -n adversarial-full-report`：

```
$ sha256sum results/run-report.txt results/probe-states.tsv
43b7aa486792b3ffadc0ba4d4e3e5a091ba85a797c051921dfcd87cc7da8c7ae  results/run-report.txt
04431edd95bf8ebb54d667d55394cb792c2ef774da2069ff0a2af3283fbefa37  results/probe-states.tsv

$ grep -E "^(counts\.|verdict=|validated_sha=|event=)" results/run-report.txt
validated_sha=b40c5f2183f888288f070cf8eed4333700e50178
event=schedule
counts.pass=4
counts.fail=0
counts.inconclusive=0
counts.env_skipped=0
counts.probe_unreachable=0
counts.rate_denominator=4
counts.rate=100%
verdict=PASS
```

`results/probe-states.tsv`（原表四行，无改写）：

| probe | state | outcome |
|:--|:--|:--|
| reject | PASS | success |
| soak | PASS | success |
| concurrency | PASS | success |
| runtime-matrix | PASS | success |

**口径**：`rate_denominator=4` = `pass+fail`；`inconclusive`/`env_skipped`/`probe_unreachable`
三者皆 0 且**不进分母**。所以这次是「4 个探针全部真跑、全部 PASS」，不是「有跳过但被算成通过」。

**报告身份**：`product_sha256=9499c979…`、`stamp.stamp.git.sha=b40c5f21…`（与 `validated_sha` 一致）、
`stamp.stamp.sources.fingerprint=5fea529e…`、`stamp.stamp.form=jar`、`stamp.stamp.git.dirty=true`。
`dirty=true` 不影响 SHA 归属（它记录的是构建时工作区状态），但意味着**该产物不是干净树构建**——
与 W3 的 dispatch 情形同源，已登记。

## 5. 本次验收覆盖了什么、没覆盖什么

| 用户要求 | 本次读数 | 判定 |
|:--|:--|:--|
| 定时在 main 上跑完整 suite | `event=schedule`、`sha=b40c5f2`、全量 job 10m50s、success | **已验证** |
| required 不受 schedule 影响 | required 仅 1 条且不同名；本 run 无 gate job | **已验证** |
| 指定 SHA 验证指定提交 | 属 dispatch 场景，本 run 是 schedule（`sha` 由事件给定） | 不适用（见 W3） |
| 五档计数与通过率分母 | artifact 内 `pass=4 / 其余全 0 / rate=100% / verdict=PASS` + `probe-states.tsv` 四行 | **已验证** |
| Full 失败告警幂等 | 本 run 成功，未产生失败 | 不适用（见 W4） |

## 6. 结论

**"定时层自动跑通、且不污染 required"这条已由真机证明**（run id + 事件类型 + required 列表三者可复核）。
**"五档报告生效"这条已由 artifact 证明**（`counts.*` + `probe-states.tsv`，见 §4）：
`inconclusive`/`env_skipped`/`probe_unreachable` 三者单独计数且不进分母，`rate_denominator=4`。
**注意这不等于"失败时也分类正确"** —— 那一条由 W4 的失败 run 证明（当时 `fail=1`、
`probe_unreachable=3`、`env_skipped=0`）。两者合起来才是完整的一对证据。

## 7. run 清单：把 schedule 与 dispatch / pull_request 分开

`adversarial-full.yml` 到本报告写作时共 **5 次**运行，全部列出（`gh run list --workflow=adversarial-full.yml`）：

| run id | event | conclusion | headSha | 起于 | 用途 |
|:--|:--|:--|:--|:--|:--|
| `47455928429` | **`schedule`** | success | `b40c5f21` | 2026-12-05T00:39:17Z | **本报告验收对象** |
| `47469923281` | `pull_request` | success | `ddae9215` | 2026-12-05T02:51:02Z | 标签触发正向（W2） |
| `47470980094` | `workflow_dispatch` | success | `ff6348c4` | 2026-12-05T03:02:21Z | 指定旧 SHA 正向（W3） |
| `47471001631` | `workflow_dispatch` | failure | `ff6348c4` | 2026-12-05T03:02:35Z | 不存在 SHA 负对照（W3，间隔 14s） |
| `47475034693` | `pull_request` | failure | `14538b52` | 2026-12-05T03:45:54Z | Full 失败隔离负对照（W4） |

**只有第一行是 `schedule`。** 本次验收不使用其余四次中的任何一次，也不存在"用 dispatch 冒充 schedule"
的可能——两者的 `event` 字段在不同 run 上直接可读。

## 8. 时间线对账（`validated_sha` 是否真的是当时 main）

- `b40c5f2` 提交时间 `2026-12-04T15:37:27Z`（PR #126 合并）；
- `git log b40c5f2..main` 中**没有任何提交早于** `2026-12-05T00:39:17Z`（schedule 触发时刻）；
- 之后第一条 main 提交是 `c3f2349`（风险 43 修复），`2026-12-05T01:16:52Z`；
- 产物内 `stamp.stamp.built.at=2026-12-05T00:42:20Z`，落在 `00:39:17Z → 00:52:22Z` 这次运行的窗口内。

⇒ `validated_sha == 调度触发那一刻的 main 头`，成立。

## 9. 剩余边界（逐条）

1. **runner 范围**：只在 `Linux X64 ubuntu24` 上跑过；其他 runner 标签的行为未观察；
2. **`started_at=unknown`**：报告脚本没有取到该字段，如实保留为 `unknown`（job 级时间与 run 级
   `createdAt` 可用，见 §7/§8）；
3. **只验证当次 main**：`c3f2349`（及之后）的提交**没有再经过 Full 层**，本次结论不外推到那些提交；
4. **`stamp.stamp.git.dirty=true`**：说明该产物不是干净树构建；`dirty` 的**具体文件清单未观察**
   （报告里没有 `git status` 明细），所以只能说"不影响 SHA 归属"，不能说"脏改动无害"；
5. **下一次 schedule**：`cron` 为每日 **18:00 UTC**，即 `2026-12-05T18:00Z`。**本次验收不依赖下一次**
   —— 若下一次失败，那是新的证据，不会推翻本报告的读数。

## 10. required 无关性的第二份证据

除 §3 的保护规则对照外，另有一次实测：`gh pr checks 135` 列出 **11 条** context，
**`Adversarial Full` 出现 0 次**；其中 required 那条是
`Core PR Adversarial Gate (core/** needs a real probe run)  pass  10s`。
并且该 schedule run 的 `headBranch=main`、gate job 的条件含 `github.event_name == 'pull_request'`、
全量 job 不在任何 `needs` 里——三条独立事实指向同一结论：**定时层不可能改变任何 PR 的 required 状态。**
