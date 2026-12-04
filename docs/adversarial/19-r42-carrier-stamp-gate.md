# R42 载体（`r42-reader-coverage`）迁移到 build-stamp 门：判定差异、四类对照、mutation 重跑

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 42）
>
> 战役 battle-20261204143948-7f8e（M1）。载体 `tests/adversarial/r42-reader-coverage` 的"产物新鲜度"判据从
> **mtime 比较**迁到 **产物自带 build-stamp**，与 `mixin-capture` 同口径（唯一实现在 `tests/src/AgentFreshness.java`）。
>
> 复现：`JBR_HOME=/opt/idea/jbr bash tests/adversarial/r42-reader-coverage/run.sh --strict`、
> `... gate-control.sh`、`... mutation-check.sh`。**产品代码零改动**（`core/src`、`plugin-mixin/src` 本批 0 行 diff），
> 断言与判据本身未改。

## 1. 迁移前后：同一输入在两个门下的结论

判据差异一句话：**旧门问"jar 比源码新吗"，新门问"这份产物自己声称的源码指纹，和我正在看的树一致吗，而我读的是不是它"**。
mtime 只留在 `diagnostic: mtime-gate=…` 一行里，**不参与判定**（没有 `stamp_ok && mtime_ok` 这种写法）。

| 输入 | 旧 mtime 门 | 新 stamp 门 |
|:--|:--|:--|
| 源码未变、jar 刚构建 | pass | `FRESH` → 判 |
| 源码改过但没重建 | `INCONCLUSIVE`（`core/src/… is newer than jar`） | `STALE(sources)` → 拒判 exit 3 |
| 别的构建产物的 jar 被放在期望路径、mtime 很新 | **pass（假阳性：门根本没看产物身份）** | `STALE(sources|build-output)` → 拒判 |
| jar 由这些源码构建、之后被复制/`touch` 成很旧的 mtime | **`INCONCLUSIVE`（假阴性：拒绝合法状态）** | `FRESH` → 判（下两行实测） |
| 行 JVM 实际加载的是另一个 jar（期望路径仍放着好 jar） | **pass（门看不见）** | `STALE(product)` → 拒判 |
| 多个 `-javaagent` 候选 / `CodeSource` 定位不到 | 与产物无关，直接 pass | `INCONCLUSIVE` → 拒判 exit 3 |

**"stamp 独占判定路径"的实测（`gate-control.sh` §A）**：同一个 jar 的原始文件与一份 mtime 被改成 2001 年的副本，
判定必须逐字一致——

```
stamp ok + mtime fresh                 FRESH         FRESH     rc=0  match    code-source
    identity: product.sha256=6120a55da08725f1 stamp.git.sha=e431e9299261d82474873363eeb2eb67c40b4af9 stamp.sources.fingerprint=5fea529e14fac8d36008f366eb6c9c9ca7eb306ef29b81fb807d3c4f3f7c5afa
stamp ok + mtime ancient               FRESH         FRESH     rc=0  match    code-source
    identity: product.sha256=6120a55da08725f1 stamp.git.sha=e431e9299261d82474873363eeb2eb67c40b4af9 stamp.sources.fingerprint=5fea529e14fac8d36008f366eb6c9c9ca7eb306ef29b81fb807d3c4f3f7c5afa
    mtime-gate on the same file: STALE (.../core/src/remold/BatchReportScope.java) - diagnostic only
    verdict lines identical apart from the product path: YES (mtime did not decide anything)
```

第三行正是旧门的读数：**同一个文件旧门会说 STALE**，而新门 FRESH。若写成 `stamp_ok && mtime_ok`，这一行会变成
`STALE` 而与第一行不再一致，脚本会当场打印 `NO <-- mtime still participates` 并非零退出。比较时去掉的只有
`product` 行（两者路径按构造不同），其余逐行 `sort` 后全等。

## 2. 四类产物对照：按「stamp 对不对」×「加载产物是不是磁盘上那份」交叉

`gate-control.sh` §B，逐格一行；`reason` 不同才算打到不同轴。

| 格 | stamp 对？ | 加载产物 = 期望路径那份？ | 观测 | reason | rc | 这一格证明什么 |
|:--|:--|:--|:--|:--|:--|:--|
| ① | ✓ | ✓ | `FRESH` | `match` | 0 | 正常构建：门放行，杆子本身没坏 |
| ② | ✗ | ✓ | `STALE` | `sources` | 2 | 产物在期望路径上，但它自称的源码树不是我这棵树 → 看的是产物，不是路径 |
| ③ | ✓ | **✗** | `STALE` | `product` | 2 | **标记对但读错了产物**：好 jar 仍在期望路径，加载的副本被改过一个字节 → 若门信任期望路径，这里必然 FRESH |
| ④ | ✗ | ✗ | `STALE` | `product,sources` | 2 | 双错仍拒判（两轴独立报出，不是取第一个错就停） |

```
① stamp ok   + loaded = expected     FRESH         FRESH     rc=0  match    code-source
② stamp wrong + loaded = expected    STALE         STALE     rc=2  sources  code-source
③ stamp ok    + loaded != expected   STALE         STALE     rc=2  product  code-source
    (the expected path still holds the real jar: 6120a55da08725f1)
④ stamp wrong + loaded != expected   STALE         STALE     rc=2  product,sources code-source
```

第 ③ 格是本迁移的核心：**"门读对了产物但标记错"（②，修法是重建/重打戳）与"标记对但读错了产物"（③，修法是查
classpath / 期望路径）是两种完全不同的问题**，平铺四个例子会把它们混成一类。②③ 的 `reason` 分别是
`sources` 与 `product`，就是这条区分的机器可读形式。

## 3. mutation 重跑：旧结论 vs 新门下结果

命令：`JBR_HOME=/opt/idea/jbr bash tests/adversarial/r42-reader-coverage/mutation-check.sh`（每次试验都重建产物、
重打戳，并在改回后核对指纹）。**oracle 是基线为绿的 JUnit 用例**（`remold.R42CoverageFailFastTest` 系列），
不是"裸 JVM 下本来就红"的行，因此击杀可归因。

| # | 变异点 | 旧结论 | 新门下 | 是否变化 | 变红的用例 |
|:--|:--|:--|:--|:--|:--|
| MX1 | 空根集合当作"已证明覆盖" | KILLED | KILLED | 未变化 | `R42CoverageGapTest > landingPointTooShallowForThePackageDepthLeavesNoRoot` |
| MX2 | 批次类无磁盘落点仍记作已覆盖 | KILLED | KILLED | 未变化 | `R42CoverageGapTest > sameSizeButDifferentMappingSetIsNotCompleteness` |
| MX3 | 目标类不在读者全集里仍记作已覆盖 | SURVIVED-UNREACHABLE | SURVIVED | 未变化 | —（用例集保持绿，见下表说明） |
| MX4 | 扫描失败被折叠成"确定无读者" | KILLED | KILLED | 未变化 | `R42CoverageGapTest > failedScanIsNotFoldedIntoNoReaders` |
| MX5 | 同大小异集合被当作完整（集合差之前先比大小） | KILLED | KILLED | 未变化 | `R42CoverageGapTest > sameSizeButDifferentMappingSetIsNotCompleteness` |
| MX6 | 第三态（`NOT_SCANNED`）在决策层被读成安全 | KILLED | KILLED | 未变化 | `R42CoverageGapTest > readerRootFoundVersusNoRootStillRefusesBothWays` |

**旧结论的追认范围**：6 条全部重跑、全部与旧记录一致，因此**没有一条需要撤销**。历史里唯一不可归因的读数已经
在上一批作废：`mut-20261204123112-46f6` 的 MX4 是靠编译错误（`unreachable statement`）"击杀"的，属假击杀，
已 `battle_invalidate` 并以上表中的真实击杀替代。MX3 保留 `SURVIVED`：它声明就是"用例集覆盖不到该变异"
（第三态读取点没有独立用例），属如实登记的技术债，不是本批引入。

## 4. 实际加载产物的身份

| 项 | 读数 |
|:--|:--|
| 被验证的 checkout | `e6d8ad2716ba57aa2eb3c081a77511478fe1a4ff`（载体代码提交） |
| 加载的产物 | `core/build/libs/remold-agent.jar`，sha256 `6120a55da08725f17fd852b87e0672916ac8d088b0ffc8fdea5512c594e99ba1` |
| 产物自述的提交 | `stamp.git.sha = e431e9299261d82474873363eeb2eb67c40b4af9` |
| 源码指纹 | `stamp.sources.fingerprint = 5fea529e14fac8d36008f366eb6c9c9ca7eb306ef29b81fb807d3c4f3f7c5afa` |
| 定位方式 | `via=code-source`（无 `-javaagent`：载体用 `-cp` 把 jar 放进应用类加载器，`CodeSource` 直接指向它） |
| 判定 | `stamp=FRESH`，7 个场景行全部 `GREEN`，`R42-COVERAGE OK`（exit 0） |

`stamp.git.sha`（`e431e92`）与 `checkout.head`（`e6d8ad2`）不同，是**预期**的：stamp 只覆盖它的源码集合
（`api/src` + `core/src`），而本批只改 `tests/adversarial/r42-reader-coverage/**`，产物字节没变。这条差异也说明
"stamp 不覆盖 `tests/`"是已知边界（见 §5），不是漏检。

## 5. 剩余未覆盖边界

1. **stamp 只覆盖产物自己的源码集合**（`api/src` + `core/src`）。改 `tests/`、`plugin-*`、`gradle-plugin/` 不会让
   载体变 `STALE`。载体本身能发现"加载的 jar 不是这些源码的产物"，但发现不了"探针源码与被测 jar 不匹配"。
2. **一个反射跳点**：`AgentFreshness` 在默认包，而探针必须在 `package remold`（它驱动包私有扫描器），Java 禁止
   命名包引用默认包。因此载体加了默认包的两行助手 `StampGate`，探针按类名反射调用它——判定逻辑没有第二份实现，
   但这条调用链**编译期不受类型检查保护**（`StampGate` 改名/改签名会在运行期才炸，届时表现为 `INCONCLUSIVE` 而非
   假绿）。
3. **载体需要 Gradle 缓存里的 `asm-9*.jar`**：`AgentFreshness` 的 canonical-text 诊断依赖 ASM，而 shadow jar 把
   ASM 重定位了。缓存里没有就直接 `INCONCLUSIVE` 退出 3（不降级、不跳过）。
4. **载体不重建产物**：缺少/陈旧时只拒判，不自动 `shadowJar`——构建动作留在调用方，避免探针偷偷改被测字节。
5. **`r42-reader-coverage` 之外还有同类载体未迁移**（`pending-lifecycle` 等属后续批次；本批不碰）。
6. **只在 JBR 21 上跑过**：`JBR_HOME` 默认 `/opt/idea/jbr`；`DCEVM 11` 与真机 Mod 侧未回归。
