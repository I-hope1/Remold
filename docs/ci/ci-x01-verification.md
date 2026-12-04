# CI-X01 验证对账：8 项承诺的静态与真机证据

> **文档类型**：实测记录（只登记读数与证据位置；机制状态见 [`docs/status.md`](../status.md)）

本批次（C3B）只做实现与自检，**没有任何 GitHub Actions 真机运行**。因此下面每条都分成
**静态证据**（文件:行 / 负对照编号，可在本地复现）与**真机证据**（`有 / 无`，无则写缺什么）。
静态证据证明"workflow 里写的就是这样"，**不**证明"GitHub 上跑起来就是这样"。

| # | 承诺 | 静态证据 | 真机证据 |
|:--|:--|:--|:--|
| 1 | 普通 PR 只跑 Fast | `ci.yml` 的 `fast-probes.if` 只按事件类型（无 label、无 `paths:`）；`core-pr-adversarial-gate.needs=[fast-probes]`；负对照「fast producer with a job-level paths filter」「fast producer skipped on the labelled run」 | **无**。缺：真实 PR run 的 job 列表（需 push 到远端仓库触发） |
| 2 | `core/**` PR 跑 Fast + 核心轻量探针 | `ci.yml` `fast-probes` 步骤含 `:core:verifyAgentBuildStamp` 与 `tests/adversarial/agent-freshness/run.sh --strict`（`FAST_STEPS` 断言，负对照「fast producer without the artefact-freshness step」） | **无**。缺：同 #1 |
| 3 | `ci:adversarial` 只额外跑全量、不阻塞 required | `adversarial-full.yml` 的 `pull_request.types` 含 `labeled`，`adversarial-full.if` 只认 `label.name == 'ci:adversarial'`；它不在 `ci.yml` 的 `needs` 链上；负对照「the required gate depends on the full layer」「full workflow starts on any label」 | **无**。缺：给真实 PR 打标签的 run |
| 4 | 定时在 main 跑完整 suite | `adversarial-full.yml` 的 `on.schedule`（每日 18:00 UTC）；负对照「full workflow without the nightly schedule」 | **无**。缺：至少一次定时触发的 run（`schedule` 的 `github.sha` 取值也未被真机确认） |
| 5 | 手动指定 SHA 验证指定提交 | `on.workflow_dispatch.inputs.sha`；checkout 用 `inputs.sha || pull_request.head.sha || github.sha` 且校验 HEAD 等于它（负对照「full workflow without a pinned SHA」） | **无**。缺：一次 dispatch 且 `sha` 与 `github.sha` 不同的 run |
| 6 | Full 失败不污染 required，但告警/报告确实产生 | 告警步骤 `if: always() && (failure() || cancelled() || verdict == 'FAIL')`，先 `gh issue list` 再写；`permissions` 只 `issues: write`；报告与 `probe-states.tsv` 走 `if: always()` 上传；负对照「full workflow without the failure alert」 | **无**。缺：一次真失败的全量 run，以及 Issue 权限在真实 `GITHUB_TOKEN` 下的效果 |
| 7 | Fast 失败仍无法合并 | gate 的 verdict 把 `skipped / failure / cancelled / unknown` 全部判红；负对照「verdict accepts a skipped fast probe as pass」 | **无**。缺：一次 fast 失败的真实 PR |
| 8 | required job 不得意外 skipped | gate 的 `if: always() && github.event_name == 'pull_request'`，无 `paths:`、无步骤级 `if:`（结构断言 + 负对照「gate if: without always()」「workflow-level paths filter」） | **无**。缺：真实 PR 的 checks 列表截图/API 读数 |

**required context 未被改动**：`ci.yml` 的 `core-pr-adversarial-gate.name` 仍是
`Core PR Adversarial Gate (core/** needs a real probe run)`，job id 不变；本批次**没有**改分支保护
（`gh api .../protection` 未调用），也没有在本地宣称其状态。

**未真机验证清单**（逐项）：`actions/setup-java` 的多 JDK 行为、`upload-artifact` 的路径是否存在、
`schedule` 事件下 `github.sha` 的取值、`gh issue list/comment/create` 在 `issues: write` 下的实际权限、
`GITHUB_STEP_SUMMARY` 的渲染、`vars.ADVERSARIAL_ENV_UNCOVERED` 未设置时的行为（按代码应为空 ⇒ 所有 skip 判
`PROBE_UNREACHABLE`，这条**是最需要真机确认的一条**：它意味着任何一次环境缺档都会立刻把全量 run 判红）。

**本地可复现的自检**：`python3 .github/workflows/verify-ci-gate.py --controls` —— 23 条负对照逐条被拒
（其中 6 条是本批新增：gate 不再消费 fast producer、core-scope 判定被弱化、fast producer `continue-on-error`、
全量 context 与 required 前缀可混、告警步骤被删、全量 `schedule` 被删）。
