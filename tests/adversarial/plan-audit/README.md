# 专项对抗计划的可校验表（plan-audit）

`plan.tsv` 是 [`docs/testing/EXTREME-ADVERSARIAL-PLAN.md`](../../../docs/testing/EXTREME-ADVERSARIAL-PLAN.md) §2 的机器可读版本；
`check.sh` 是它的门禁。

```bash
bash tests/adversarial/plan-audit/check.sh
```

校验四件事（任一不过即 `exit 1` 并打印 `VIOLATION <id>: ...`）：

1. 每行状态 ∈ `EXISTING / PARTIAL / MISSING / NEEDS_REAL_JBR / UNVERIFIED`；
2. `evidence` 列里每个 `PATH`（`;` 分隔）在仓库内**真实存在**（文件或目录，仓库相对路径）；
3. `EXISTING` 行至少给出一个 `PATH#Class#method` / `PATH#task` 符号，且该符号以 `method(` 或整词形式
   出现在该载体里——截断名、凭空名、以及"README 说已有"都不能过；
4. 数据行数 = 表头 `# COUNT <n>`。

列定义：`id | direction | attack | status | evidence | gap | env`。
`env` 取值 `stock` / `JBR` / `real` / `stock+JBR`，表示缺口所需的最小执行环境。
