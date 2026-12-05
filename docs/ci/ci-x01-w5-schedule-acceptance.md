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

## 4. 五档计数：**未取到**

`gh run view 47455928429 --log` 的过滤没有取到 `PASS/FAIL/INCONCLUSIVE/ENV-SKIP/UNREACHABLE` 任一行（job 成功、但日志文本未按预期出现，或日志拉取失败）。

**缺什么**：需要在 run 页面下载该 job 的原始日志（或 `--log` 不带过滤重定向到文件后检索）才能给出五档各自计数与通过率分母。**在此之前不能声称"五档已生效"**，只能声称"全量层跑通且成功"。这一条是本次验收的明确缺口。

## 5. 本次验收覆盖了什么、没覆盖什么

| 用户要求 | 本次读数 | 判定 |
|:--|:--|:--|
| 定时在 main 上跑完整 suite | `event=schedule`、`sha=b40c5f2`、全量 job 10m50s、success | **已验证** |
| required 不受 schedule 影响 | required 仅 1 条且不同名；本 run 无 gate job | **已验证** |
| 指定 SHA 验证指定提交 | 属 dispatch 场景，本 run 是 schedule（`sha` 由事件给定） | 不适用（见 W3） |
| 五档计数与通过率分母 | 日志未取到 | **未验证** |
| Full 失败告警幂等 | 本 run 成功，未产生失败 | 不适用（见 W4） |

## 6. 结论

**"定时层自动跑通、且不污染 required"这条已由真机证明**（run id + 事件类型 + required 列表三者可复核）。
**"五档报告生效"这条本次没有证据**——不因为 run 成功就顺带认账：run 成功只说明探针跑通，不说明报告把
INCONCLUSIVE 与 PASS 分开了。这一条需要日志原文，属于下一批的入口。
