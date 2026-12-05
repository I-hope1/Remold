# PLUGIN-X01 A6：向后兼容七行判定表与解析器实测

> **文档类型**：实测记录（只登记读数与判定；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 战役 battle-20261205050210-abe2（R1A6）。**本批不改生产代码、不改 `tests/src/AgentFreshness.java`、不改测试**：
> 被测实现是工作树里的 `tests/src/AgentFreshness.java`（sha256 `5d27b579…`）**原样编译**到 `/tmp` 后调用的
> 两个 `public` 纯函数 `parseStamp` / `judgeStamp`——**没有任何拷贝实现**，判定逻辑一行都没有重写。
> 唯一"模拟"的是设计拟议、而当前实现里尚不存在的 `stamp.product.id` 轴，下文一律标 `SIMULATED`。
>
> 复现：`bash /tmp/a6/run.sh`（`javac` 编译工作树源文件 → 驱动 8 行构造 + 1 条对照 → 对每行被判定的
> stamp 文本做 `grep` 级观察）。原始输出留在本批 `battle_probe` 日志里，仓库内只提交本文。

## 1. 被测实现的真实分支（`tests/src/AgentFreshness.java`）

| 分支 | 行号 | 真实行为 |
|:--|:--|:--|
| 空文本 | `:233` | `null`/空串 → 返回 `null`（判定侧落到 `stamp-missing`，`:258`） |
| 逐行解析 | `:234-240` | `split("\n")`；跳过空行；`indexOf('=') <= 0` 跳过（无键或空键）；`LinkedHashMap.put`（同键后者覆盖） |
| schema 闸 | `:241` | **只有** `stamp.schema` 字面等于 `"1"` 才返回 map，否则 `null` → `:260` 判 `INCONCLUSIVE(stamp-unparsable)` |
| 消费的键是**封闭集** | `:261-266`、`:272`、`:283-284`、`:312`、`:319` | 只读 `stamp.form`、`stamp.class.<res>.pre`、`stamp.class.<res>.post`、`stamp.classes.count`、`stamp.sources.fingerprint`；`stamp.git.*` 只进读数、不参与判定 |
| form 轴 | `:269-274` | `stamp.form` 与产物形态（jar→`jar`）不符 → `INCONCLUSIVE(stamp-form)` |
| 类哈希轴 | `:278-311` | 声明键缺失 → `inconclusive += stamp-incomplete`；产物字节不符 → `stale += product`；构建输出不符 → `stale += build-output` |
| 计数闸 | `:312-315` | `stamp.classes.count < 0` 或 `compared < count` → `inconclusive += stamp-count` |
| sources 轴 | `:317-321` | 工作区指纹取不到 → `sources-unavailable`；不符 → `stale += sources` |
| 出口优先级 | `:323-327` | 有 stale ⇒ `STALE`（reason 逗号连轴名）；否则有 inconclusive ⇒ `INCONCLUSIVE`；否则 `FRESH(match)` |

**没有任何一处读取 `stamp.product.id`，也没有一处读取 `stamp.sources.manifest`**——这两个键只会被收进
`LinkedHashMap`，然后无人使用。这一点决定了 §3 的结论。

## 2. 七行判定表

构造基线（`/tmp/a6/rows/*.stamp`）：`stamp.schema=1`、`stamp.form=jar`、`stamp.classes.count=2`、
两个 `stamp.class.<res>.pre/.post` 与产物/构建输出字节一致、`stamp.sources.fingerprint=fp-a6-…`（与"工作区指纹"相同）。
"文本 Oracle"一列是对**被判定的那份文本**做 `grep` 的读数（`存在性:字面值`），不是判定器的自述。

| # | 构造（关键差异） | 文本 Oracle | 现行实现出口 | 拟议语义出口 `SIMULATED` |
|:--|:--|:--|:--|:--|
| 1 | 旧字段 + `stamp.product.id=plugin-mixin`，**无** manifest 字段 | `product.id=1:plugin-mixin`、`manifest=0:`、13 行 | **`FRESH(match)`** | `FRESH(match)` |
| 1b | **今天真实 jar 的形态**：无 `product.id`、无 manifest | `product.id=0:`、`manifest=0:`、12 行 | **`FRESH(match)`** | `INCONCLUSIVE(product-id-missing)` |
| 2 | 有 manifest、**缺** `product.id` | `product.id=0:`、`manifest=1:2:9f2c` | **`FRESH(match)`** | `INCONCLUSIVE(product-id-missing)` |
| 3 | `product.id=agent`（**值错**，期望 `plugin-mixin`） | `product.id=1:agent` | **`FRESH(match)`** | `STALE(product)` |
| 4 | manifest 存在且一致 + `product.id=plugin-mixin` | `manifest=1:2:9f2c`、14 行 | `FRESH(match)` | `FRESH(match)` |
| 5 | manifest 存在但**不一致**（`2:0000`） | `manifest=1:2:0000` | **`FRESH(match)`** | `STALE(sources)`（reason 点名 manifest） |
| 6 | 未知可选字段 `stamp.future.optional=whatever` + id + manifest | 15 键被解析、`future.optional` 字面可读 | `FRESH(match)` | `FRESH(match)` |
| 7 | `stamp.schema=2`（不支持） | `schema=2` | **`INCONCLUSIVE(stamp-unparsable)`** | `INCONCLUSIVE(stamp-unparsable)` |
| 对照 | 与第 1 行同文本，**只换加载到的产物字节** | 文本不变 | `STALE(product)` | —（既有 product 轴仍然有效） |

读法：第 3/5 行"现行实现 FRESH"不是 product 轴失灵——对照行证明同一份文本在产物字节一变就 `STALE(product)`；
它说明的是**新键当前根本没被读取**。第 7 行是唯一今天就与设计一致的兼容性出口。

## 3. 「缺 `product.id` ⇒ 四个载体全变 INCONCLUSIVE」：今天不成立，加轴之后才成立

| 读数 | 值 |
|:--|:--|
| 真实 agent jar 的 stamp（主仓库 `core/build/libs/remold-agent.jar`，只读） | 13 行、`stamp.schema=1`、`grep -c '^stamp.product.id='` = **0**、manifest = **0** |
| 同一形态按现行判定器判（第 1b 行） | **`FRESH(match)`** |
| 同一形态按拟议语义判（第 1b 行，`SIMULATED`） | `INCONCLUSIVE(product-id-missing)` |
| 有 `product.id` 且正确（第 1/4/6 行） | `FRESH(match)`（现行与拟议一致） |

- **今天不会**：判定器不读 `stamp.product.id`（§1 封闭键集），所以旧 stamp 照样 `FRESH`。四个载体现在不会因为
  "缺这个键"变成 `INCONCLUSIVE`。
- **加轴之后会**：一旦实施批按设计在判定器里加 `product.id` 轴且**只加读取、不重建产物**，第 1b 行就是
  `INCONCLUSIVE(product-id-missing)`——即"升级期四个载体（`agent-freshness` / `mixin-capture` /
  `r42-reader-coverage` / `pending-lifecycle`）从 FRESH 变 INCONCLUSIVE"这一判断成立，**但它成立的原因是
  "读到的是改动前构建的旧 jar"，不是"设计让它们变红"**。
- 因此实施批的唯一硬要求是：**同一个提交里给 `core/build.gradle` 写入 `stamp.product.id=agent`
  并重建 `:core:shadowJar`**。此后载体读到的是带新键的新 jar（第 1/4 行形态 ⇒ `FRESH`），升级窗口只剩
  "CI 缓存 / 本地 `build/libs` 里的旧 jar"这一段，且表现为 `INCONCLUSIVE` 而非 `STALE`。
- **缺失与不符必须分开判**（第 2 行 vs 第 3 行）：缺失 ⇒ `INCONCLUSIVE`（无法区分"旧产物"与"字段被削掉"，
  不放行）；不符 ⇒ `STALE(product)`（能确定"这份字节属于另一个产品"）。合并这两行会把一次正常升级窗口
  判成一串 `STALE`，也会让"字段被削掉"的产物伪装成"旧产物"。

## 4. 可扩展字段的解析策略

- **代码依据**：`parseStamp`（`:234-240`）把每一行 `key=value` 收进 `LinkedHashMap`，只对 `stamp.schema`
  做值检查（`:241`）；`judgeStamp` 只消费 §1 那张封闭键集。⇒ **未知字段天然不破坏解析**。
- **实测确认**：第 6 行塞入 `stamp.future.optional=whatever`，解析得到 15 个键、判定仍是 `FRESH(match)`。
- **若将来改成 schema 严格校验**（键白名单 / 必填键校验）：第 6 行会变 `INCONCLUSIVE`（未知键被拒），
  第 1b/1/2 行也会变 `INCONCLUSIVE`（缺 manifest / product.id 被拒）。等于**取消加性兼容**：任何字段演进
  都先破坏旧产物。评估：**不要做严格校验**；要约束时保持"已知键逐个校验、未知键忽略"，把 `stamp.schema`
  升版作为唯一的破坏性开关（升版即 `INCONCLUSIVE`，第 7 行已验证这条出口可用）。

## 5. `stamp.sources.manifest` 的兼容要求（= 第 1 行的具体形态）

- 设计要求（`docs/ci/plugin-x01-stamp-design.md` A6 行）：旧 stamp（**无** manifest 字段）必须仍可判 `FRESH`。
- 实测：第 1 行（有 `product.id`、无 manifest）= `FRESH(match)`；第 1b 行（两者都无）= `FRESH(match)`。
  ⇒ 只要把 manifest 做成**可选**键（缺失时不参与判定），兼容性成立；做成**必填** ⇒ 第 1/1b 行变
  `INCONCLUSIVE`，等于再造一次全量假红。
- 第 1 行的完整形态（实施批应把它写进验收说明）：

  ```
  stamp.schema=1
  stamp.product.id=plugin-mixin
  stamp.form=jar
  stamp.git.sha / stamp.git.short / stamp.git.dirty / stamp.built.at
  stamp.classes.count=2
  stamp.class.<res>.pre / .post     （两个类，jar 形态判 post）
  stamp.sources.fingerprint=<fp>
  —— 不含 stamp.sources.manifest
  ```

- manifest 与 fingerprint 的关系：manifest 是 **sources 轴的细化**（"对不上时能区分源码变了还是清单变了"），
  不一致时应落在 `STALE(sources)` 并让 reason 点名 manifest（第 5 行的 `SIMULATED` 列），**不要**做成第四根轴；
  否则同一份源码会同时由两条轴给出可能互相矛盾的读数。

## 6. 未取到项

- **插件侧真实 stamp 未取到**：本工作树未构建 `:plugin-mixin:jar`，本报告的"旧 stamp"读数取自 agent 侧真实 jar。
  插件侧字段形态须由 A4/实施批补一条 `unzip -p` 读数。
- **载体级读数未取到**：本批只有纯函数读数，没有在真 JBR 上跑四个载体；"加轴后载体变 INCONCLUSIVE"是按第 1b 行
  推得，未实测（实施批必须实测并写进验收）。
- **`stamp.form=dir` 形态未覆盖**：本批 8 行全部按 jar 形态构造（`judgeStamp(..., jarProduct=true, ...)`）。
- **manifest 的算法未实现**：本批只验证"键存在/缺失/不一致"的解析与判定出口，不验证清单哈希怎么算（A4 范围）。
- **严格校验的影响是推断**（§4 第二段）：未真的改代码跑一遍，属"若改成严格校验会破坏什么"的评估，不是读数。
