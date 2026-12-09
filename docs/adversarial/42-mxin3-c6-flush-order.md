# MX-INV-3-R3 · C6：一次 flush 的目标处理顺序（最小组装）

> **文档类型**：实测记录（读数与判定见 [`docs/status.md`](../../status.md)；机制状态只在那里登记）

VERDICT INCONCLUSIVE

本文件记录 C6B（最小组装）这一轮的实际读数。**本轮没有装配出三 host 同一次 flush 的读数**，因此下面每一项
都是 `NOT_MEASURED`，不是 0，也没有任何一项被写成「通过」。

## 1. 最小组装读数

| 读数 | 值 | 说明 |
|:--|:--|:--|
| `hosts.woven` | NOT_MEASURED | 未装配三 host 载体 |
| `flush.count` | NOT_MEASURED | 同上 |
| `targets.inOneFlush` | NOT_MEASURED | 同上 |
| `DECLARED` | 未生成 | 夹具侧常量顺序尚未写入（生成它不依赖产品，但本轮未写） |
| `OBSERVED` | 未采集 | `classBeingRedefined != null` 观察器尚未接线 |
| `match` | 未比较 | 两侧都缺，无从比较 |

**OBSERVED 的口径声明（沿用上一批）**：C6 的 OBSERVED 只能是 flush 快照的**实际执行顺序**（`classBeingRedefined`
回调的到达先后），**不冒充**直接读取 `PENDING` 内部顺序，也不从 redefine 日志反推。

## 2. 卡在哪一步（具体到同步点）

三 host 织入需要一个能在**同一平台会话**里同时持有 agent 与 `plugin-mixin` 产物、并让三个 host 都被真实 redefine 的
载体。现状：

| 缺件 | 现状 |
|:--|:--|
| 真实平台启动 | **已有**：`tests/adversarial/risk41/run.sh` 能启动真实 LaunchWrapper 平台（`/tmp/lw.jar`） |
| 多 host 装配 | **缺**：该载体的 `--only` 行（`platform` / `main` / `counter-a|b|c`）各自独立起停，是**单 host 单场景**，没有「三个 host 同时存在」的装配 |
| 轨迹记录器 | **缺**：没有在 `classBeingRedefined != null` 时按到达顺序记录「类名 + Class identity」的 `ClassFileTransformer` |
| 单次 flush 的同步点 | **缺**：三次捕获必须全部落在 `PENDING` 被取走**之前**；现有载体没有这个同步点，捕获与 flush 的先后不可控 |

也就是说：**不是顺序结论不成立，而是采集装置不存在**。把「没凑成一次 flush」写成 `match=false` 会是假读数。

## 3. 下一步（按依赖排序）

1. 在 `tests/adversarial/mxin3-r3/c6/` 内建三 host 夹具（A/B/C 各自 mixin 配置与 mixin 字节，同一会话加载）；
2. 接一个 `ClassFileTransformer`：`classBeingRedefined != null` 时记录 `(到达序号, 类名, identityHashCode)`；
3. 把三次捕获压在同一个 flush 窗口内（捕获完成后才允许 flush 取走快照），再由轨迹读出 OBSERVED；
4. 与夹具写死的 `DECLARED`（不读 `PENDING`）比较，得出 `match`。

## 4. 复现

```
bash tests/adversarial/mxin3-r3/run.sh --only c6     # 本轮退出码 5（INCONCLUSIVE）
bash tests/adversarial/mxin3-r3/run.sh --list
```
