# 专项对抗计划的可校验表（plan-audit）

`plan.tsv` 是 [`docs/testing/EXTREME-ADVERSARIAL-PLAN.md`](../../../docs/testing/EXTREME-ADVERSARIAL-PLAN.md) §2 的机器可读版本；
`check.sh` 是它的门禁。

```bash
bash tests/adversarial/plan-audit/check.sh
```

校验五件事（任一不过即 `exit 1` 并打印 `VIOLATION <id>: ...`）：

1. 每行状态 ∈ `EXISTING / PARTIAL / MISSING / NEEDS_REAL_JBR / UNVERIFIED`；
2. `evidence` 列里每个 `PATH`（`;` 分隔）在仓库内**真实存在**（文件或目录，仓库相对路径）；
3. `EXISTING` 行至少给出一个 `PATH#Class#method` / `PATH#task` 符号，且该符号以 `method(` 或整词形式
   出现在该载体里——截断名、凭空名、以及"README 说已有"都不能过；
4. 数据行数 = 表头 `# COUNT <n>`；
5. **散文与表同口径**：`docs/testing/EXTREME-ADVERSARIAL-PLAN.md` 里引用的行数（审计行的 `rows=`/`declared=`、
   章节标题、行数算式）与五个状态计数，必须等于本次实测值。手写的数字一旦落后于表，门禁直接失败——
   73/74 那次漂移能活到被人工发现，就是因为这一条此前不存在。

只改文档数字而不改表的"顺手对齐"不行：第 5 条读的就是 `check.sh` 自己的实测输出，两边只能一起动。

列定义：`id | direction | attack | status | evidence | gap | env`。
`env` 取值 `stock` / `JBR` / `real` / `stock+JBR`，表示缺口所需的最小执行环境。
