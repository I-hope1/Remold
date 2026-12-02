# R42 排查记录 · `[LAYOUT-READERS] dangling=0` 与真实 `invokevirtual` 读者

> **文档类型**：实测记录（只登记读数；机制状态与残余风险以 [`docs/status.md`](../status.md) 为准）
>
> 本批**只定位不修复**：`core/src`、`plugin-mixin/src` 零改动。探针
> `tests/adversarial/r42-reader-scope/src/remold/R42Probe.java` 直接调用**产品自己的**
> `RemovedMemberScanner.scan(...)`（包私有，探针与其同包同名加载器），不重写判定逻辑。

## 1. 最小复现

固定序列（每次新建工作目录，`javac` 现场编译）：

1. 编译 `r42.Victim` **v1**（含 `int keep()`、`int gone()`）；
2. 编译 `r42.Reader`（`int call(Victim v) { return v.gone(); }`，`-classpath` 指向 v1 产物）——**读者针对旧 API 编译**；
3. 编译 `r42.Victim` **v2**（删掉 `gone()`）；
4. `RemoldAgent.recordRuntimeBytecode("r42.Victim", v1)` 与 `("r42.Reader", reader)` 充作运行期基线；
5. 调用 `RemovedMemberScanner.scan(Map.of("r42.Victim", v2), classToPath)`。

**稳定性**：`roots-empty` 连跑 3 次，三次读数一致——`scanned 1 class(es) … dangling=0`（耗时 52/57ms 量级抖动，
判定与计数不变）。

## 2. 扫描实际覆盖了谁

产品自己在 `RemovedMemberScanner.java:224` 打印 `post.size()`。实测两组：

| 组 | `classToPath` | 磁盘根下的 class 文件 | 产品日志 | 结果 |
|:--|:--|:--|:--|:--|
| `roots-empty` | 空 map | `r42/Reader.class`、`r42/Victim.class` | **`scanned 1 class(es) … dangling=0`** | readers=`[]` |
| `roots-with-reader` | `…/classes/r42/Victim.class` | 同上 | **`scanned 2 class(es) … dangling=1`** | readers=`[r42.Reader]` |

**`scanned 1` 扫的是谁**：`post` 先放入批次类（`r42/Victim`），随后才 `collectClassFiles(root, post)` 枚举根下的
class 文件（`:380-387` 由 `classToPath` 的**类名段数**向上回溯得到根）。`classToPath` 为空 ⇒ 根集为空 ⇒
枚举什么也拿不到，**`post` 只剩批次类本身**，即 `scanned 1` = `r42/Victim` 自己。读者 `r42/Reader` 虽然在磁盘上、
也已加载，但不在 `post` 里。
`roots-empty` 的日志与 PR #116 的读数**逐字同形**（`scanned 1 class(es) … dangling=0`）。

## 3. 假设逐条判定

| 假设 | 实测事实 | 判定 |
|:--|:--|:--|
| **(a)** 扫描范围只含批次内的类、不含已加载读者 | 同一份磁盘内容、同一个已加载读者：`classToPath` 为空 → `scanned 1`/`dangling=0`；给出根 → `scanned 2`/`dangling=1`。范围由**根集枚举出的 class 文件**决定，不由"是否已加载"决定 | **成立** |
| **(b)** `invokevirtual` 的 owner/描述符解析未匹配 | 我构造的 `desc-mismatch` 行实际测到的是"读者调用的是**未被删除**的方法"（`keep()I`，删的是 `gone()I`），因此 `dangling=0` 是**正确**结果，不构成描述符不匹配的证据 | **未判定**（缺实验：同一 owner 上放 `gone()I` 与 `gone(J)I` 两个重载，删 `gone()I`，读者分别调两者） |
| **(c)** 扫描发生在读者类加载之前 | 读者**未加载但文件在根下**时仍被扫到（`roots-with-reader` 走磁盘枚举）；读者**已加载但 CodeSource 为 null**（内存加载器）时也因磁盘枚举被扫到（`reader-outside-roots`：`scanned 2`/`dangling=1`） | **不成立**（就"是否是加载时序导致漏扫"而言；范围由文件位置决定，与加载状态无关） |

## 4. 结论

**不是"匹配算法漏了"，而是"扫描宇宙里没有这个读者"，且这个空宇宙被当成了一次确定性判定。**

`dangling=0` 是一个**肯定性结论**（"没有读者"），但产生它的宇宙在本例里只有 1 个类（批次类自己）。产品在
`RemovedMemberScanner.java:407-409` 的注释里已经写明"范围外的读者是已知边界，不能因此判成没有读者"，但实测显示
**这条意图没有落实**：范围外读者的结果是 `dangling=0`，而不是 inconclusive。`RemovedMemberScan.scanned()` 在
`roots-empty` 时仍为 `true`（实测），所以调用方无法从标志位区分"扫过且无读者"与"没扫到任何人"。

因此：**是漏报（silent under-report），不是"设计如此的已知边界"**——边界本身可以接受，把边界读成"没有读者"不可以。
口径（`AGENTS.md` §1 "批次外读者为空"）与实现的差别在于：口径要求的是"确认没有读者"，实现给出的是"在我的宇宙里没有"。

## 5. 最小修复方向（只登记，不实施）与受影响的既有结论

- **方向**：当根集为空、或 `classToPath` 覆盖不到任何 class 文件时，把结果标成 `scanned=false`（或新增
  `inconclusive` 原因），让调用方退回 liveness 判据；`post.size()` 只有批次类时应视为"宇宙不完整"而不是"无读者"。
  判据建议直接复用已有风格：`post.size() <= newBatchBytes.size()` 即视为不完整。
- **受影响的既有结论**：所有以 `dangling=0` 作为"批次外读者为空"证据的**接受**决定——凡是扫描宇宙不完整的场景
  （根集为空 / 读者与批次类不在同一构建输出 / 载体用自定义加载器且未提供 `classToPath`）都可能是"没扫到"而非
  "没有"。**这不影响已实测到 `dangling>0` 的拒绝结论**（那是阳性证据，方向相反）。
- **对载体的影响**：`docs/adversarial/11-mx-inv3-capture-carrier.md` 与 PR #116 的载体用的是临时目录 + 自定义
  `URLClassLoader`，若未把该目录通过 `classToPath` 传入，其 `dangling=0` 读数不能作为"读者为空"的证据。
