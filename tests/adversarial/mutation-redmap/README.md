# 变异红图谱载体（mutation red map）

一次一个**临时**行为变异：改 `core/` → 跑完整 `:tests:test` → 从 JUnit XML 读出变红的用例 →
`git checkout` 还原并断言工作区干净 → 落一行结果。产出见
[`docs/testing/01-mutation-red-map.md`](../../../docs/testing/01-mutation-red-map.md)。

```bash
bash tests/adversarial/mutation-redmap/run.sh              # 全量（串行，可中断续跑）
bash tests/adversarial/mutation-redmap/run.sh --only m06-linkage-isolatable
bash tests/adversarial/mutation-redmap/run.sh --summary    # 只出报告，不碰 core/
```

- `mutations.tsv`：数据表（`id` / `file` / `find` / `replace` / `mechanism`）。`find` 必须**在文件里唯一**，
  `\n`、`\t` 转义可用；锚点解析不到就记 `ANCHOR-MISS` 并跳过，不猜。
- `mutate.py`：逐字节改写 / 计数 / 打印 ≤5 行 diff。
- `collect.py`：读 `tests/build/test-results/test/*.xml`（权威结构化判据），输出 `失败数 执行数 跳过数` + 用例名。
- `analyze.py`：矩阵 + 共红簇 + survived 清单。
- `results/`：`map.tsv`（每变异一行）、`failed/<id>.names`、`logs/<id>.log`、`diffs/<id>.diff`。

判据纪律：变异前 `git diff` 必须为空；每条变异必须**编译通过并真的执行用例**（`Task :tests:test` = `EXECUTED`，
`UP-TO-DATE`/`FROM-CACHE` 记 `NOT-RERUN` 不算击杀）；构建失败但零失败用例记 `INCONCLUSIVE`，不记 survived。
每轮跑前清空 `test-results`，并用 `--no-daemon` 隔离被中断的上一轮。

边界：只覆盖 `:tests:test` 这一档；`e2eProbe` / `initFixOracle` / `p05-probe` / nightly 探针不在本轮红图谱内。
