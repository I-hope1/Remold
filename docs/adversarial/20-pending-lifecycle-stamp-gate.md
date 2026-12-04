# pending-lifecycle 载体迁到 build-stamp 门

> **文档类型**：实测记录（只登记读数与判据；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 39 / 42）

## 1. 迁移前后的判定差异

| 环节 | 迁移前 | 迁移后 |
|:--|:--|:--|
| 判定输入 | `find core/src -name '*.java' -newer "$AGENT"` 的**mtime** | 从**运行中实际加载的产物**读 `META-INF/remold-build-stamp`，与当前 workspace 比对 |
| 谁决定"能不能跑" | mtime：新则直接重建并把结果当作新鲜 | **stamp**：`FRESH` 才继续；`STALE` / `INCONCLUSIVE` 一律拒判（exit 3） |
| mtime 的位置 | 判据 | **诊断**（`diagnostic:` 行），只保留"看起来陈旧就重建一次"的性能兜底 |
| 重建之后 | 不重新判定 | **重建后重新读 stamp 再判**；重建只影响"跑了什么产物"，不影响"产物算不算数" |
| 产物定位 | 假定 `core/build/libs/remold-agent.jar` | `AgentFreshness.locateProduct()`：`CodeSource` 优先，唯一 `-javaagent` 候选兜底；定位不到或有多个候选 ⇒ `INCONCLUSIVE` |

**"mtime 是否仍影响判定"的实测口径**：同一份 jar，一次用原 mtime、一次 `touch -d '2001-02-03'`。
两次的判定行必须**逐字相同**（只允许产物路径字段不同）。实测：

- `stamp ok + mtime fresh` → `FRESH`，`reason=match`
- `stamp ok + mtime ancient` → `FRESH`，`reason=match`
- 同一文件上的**旧 mtime 门**：`STALE (core/src/remold/BatchReportScope.java)` ← 它仍然会说"陈旧"，但它**不再是判据**
- 两次判定行（去掉产物路径）比较结果：**identical = YES**

并且**多记一问**：`diagnostic: rebuild.triggered=0` —— 本次运行**没有触发重建**，说明它判的是"别人构建的产物"，
这正是"mtime 没参与决定"的反证；若本行是 `1`，绿只能说明"重建过"，不能说明门有效。

## 2. 四类交叉对照（stamp 对不对 × 加载产物是不是磁盘上那份）

第二维读的是**实际加载产物的内容**（`CodeSource` 定位后取该文件的内容），不是只比路径——只比路径会退化成第一维。

| 格 | stamp | 加载产物 = 期望那份 | 期望 | 实测 | reason | 证明什么 | 触发重建 |
|:--|:--|:--|:--|:--|:--|:--|:--|
| ① | 对 | 是 | `FRESH` | `FRESH` rc=0 | `match` | 正常构建的产品被接受 | 0 |
| ② | 错 | 是 | `STALE` | `STALE` rc=2 | `sources` | 源码改了没重建 ⇒ 拒 | 0 |
| ③ | **对** | **否** | `STALE` | `STALE` rc=2 | **`product`** | 信任"期望路径"的门在这里会假绿：stamp 说的是别处的真相，JVM 加载的是另一份字节 | 0 |
| ④ | 错 | 否 | `STALE` | `STALE` rc=2 | `product,sources` | 双错仍拒 | 0 |

第③格是本批的关键：`reason=product` 说明判据落在**加载产物的字节**上，而不是路径上。

## 3. mutation 重跑（旧结论不追认）

迁移后重跑原有 `mutation-check.sh`（两个探针侧缺陷，注入后必须让已声明为绿的行变红）：

| 变异 | 旧结论（mtime 门时期） | 新门下结果 | 是否变化 |
|:--|:--|:--|:--|
| M1 清扫丢弃补丁却不记未写字段 → `ttl-expired` 变红 | KILLED | **KILLED**（`exit=1 observed=RED`） | 未变（但这是**新门下重新跑出来的**，不沿用旧背书） |
| M2 清扫忽略 TTL 丢掉仍存活的补丁 → `ttl-live-control` 变红 | KILLED | **KILLED**（`exit=1 observed=RED`） | 未变（同上） |

两行基线在新门下均为绿（`green` 声明、实跑 `GREEN`），因此"变红"可归因于变异本身，而不是裸 JVM 本来就红。
`mutation-check: killed=2 survived=0`。

## 4. 实际加载产物身份（本次运行）

```
checkout.head=e431e9299261d82474873363eeb2eb67c40b4af9
stamp.git.sha=e431e9299261d82474873363eeb2eb67c40b4af9
stamp.sources.fingerprint=5fea529e14fac8d36008f366eb6c9c9ca7eb306ef29b81fb807d3c4f3f7c5afa
stamp.via=javaagent  product=<repo>/core/build/libs/remold-agent.jar
stamp.verdict=FRESH  reason=match
jar.sha256=a3432a5307358631…（前 16 位）
```

`checkout.head` 与 `stamp.git.sha` 相同，说明加载的产物就是本 checkout 构建出来的那份。
**只凭 exit 0 不能判通过**：旧版自检在错误产物上同样会 exit 0（上一批实测过），所以上面这四行是判据的一部分。

## 5. 剩余边界

- **重建兜底仍是 mtime 触发的**：它是性能优化，但意味着"源码改了 → 自动重建 → 判定通过"这条链会把
  "你忘了重建"这种错变成一次成功运行。只有在 `rebuild.triggered=0` 的运行里，读数才证明门与 mtime 无关。
- **不做 JVM 之外的产物定位**：多个 `-javaagent`、或产物经自定义 ClassLoader 加载时一律 `INCONCLUSIVE`（宁拒不猜）。
- **`stamp.via=code-source` 与 `via=javaagent` 是两条路径**：本批四格对照走的是 `code-source`，
  载体自身 preflight 走的是 `javaagent`；两条路径都测了，但**没有**在同一运行里交叉验证。
- 本批**不改产品代码**：`core/src`、`plugin-mixin/src` 零 diff。
