# R42 第三批：对抗变异与"四类终局"的区分

> **文档类型**：实测记录（只登记变异读数与判据；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 42）
>
> 批次 R3。前两批的读数分别在 [`15-r42-scan-coverage-readings.md`](15-r42-scan-coverage-readings.md)（五读数）与
> [`16-r42-coverage-fail-closed.md`](16-r42-coverage-fail-closed.md)（三态与拒绝面）。本批**不改产品判定**，
> 只做三件事：把变异打在 R2 的真实落点上、补上 R1 留下的三个断言缺口、把"没扫到"的四种形态在文档里彻底分开。
>
> 载体：`tests/adversarial/r42-reader-coverage/`
> （`run.sh --strict` 七场景；`mutation-check.sh` 六个变异，两者都自带产物新鲜度前置门）。

## 1. 产物新鲜度：变异结果凭什么算数（C8）

变异改变的是 `core/src`，被测产品是 `remold-agent.jar`，所以"测试红了"必须同时意味着"JVM 加载的是**变异后**的那份字节"。
`mutation-check.sh` 在每个 trial 前后各做一次同一判据（AF-X01 build-stamp）：

1. jar 里必须有 `META-INF/remold-build-stamp`；
2. 用 `stamp.sources.fingerprint` 的算法（`api/src` + `core/src` 下每个文件的
   `<repo 相对路径> NUL <内容 sha256> LF`，按路径排序后取 sha256）**从当前树重算**，必须与 jar 里写的一致；
3. 变异应用后重建一次 jar，再比一次——不一致即该行 `INCONCLUSIVE`，**不计 KILLED**。

判据是"产品 = 这些源码的输出"，而不是 `git status` 干净：变异期间树一定是脏的，用脏不脏当判据会把每一次变异都判成不可信。
本批实测（基线，`stamp.git.short=dfa0ac4`）：`stamp.sources.fingerprint=5fea529e…`，从树重算得同值。
这个门在本次跑的**第二轮**就真实拦下过一次：上一轮 trial 的收尾重建还没落盘，新进程读到的是变异期的 jar，
脚本直接判 `INCONCLUSIVE: the jar was not built from these sources`，而不是把那一轮当成"变异未击杀"。

## 2. 六个变异：变异点 → 变红行 → 不变量

每个变异只改一处实现（`paths` 只含 `RemovedMemberScanner.java` / `LayoutDecisionEngine.java`），
测试命令固定为 `R42CoverageFailClosedTest` + `R42CoverageGapTest`，`--rerun` 强制重跑。

| # | 变异点（实现） | 变异语义 | 预期变红行 | 实测 | 不变量 |
|:--|:--|:--|:--|:--|:--|
| MX1 | `RemovedMemberScanner`：`else if (roots.isEmpty())` → `else if (false && roots.isEmpty())` | 空根集被当成可证覆盖 | `landingPointTooShallowForThePackageDepthLeavesNoRoot` | **KILLED** | C7 |
| MX2 | `RemovedMemberScanner`：`else if (!unmappedWithRemovals.isEmpty())` → 恒假 | 带被删成员却没有磁盘落点被当成已覆盖 | `classWithoutDiskLandingPointMakesCoverageUnprovable` + `sameSizeButDifferentMappingSetIsNotCompleteness` | **KILLED** | C7 |
| MX3 | `RemovedMemberScanner`：`else if (!missingFromUniverse.isEmpty())` → 恒假 | 目标类不在读者宇宙里被当成已覆盖 | — | **SURVIVED**（见 §3） | C7 |
| MX4 | `RemovedMemberScanner`：`find(...)` 抛错的 `catch` 里把 `out` 全部改写成 `scanned=true` | 扫描失败折叠成"无读者" | `failedScanIsNotFoldedIntoNoReaders` | **KILLED** | C7 |
| MX5 | `RemovedMemberScanner`：在集合差之前插入 `classToPath.size() >= removedByClass.size() ⇒ 清空 unmappedWithRemovals` | 同数异集被当成完整（数量当集合身份） | `sameSizeButDifferentMappingSetIsNotCompleteness` + `classWithoutDiskLandingPointMakesCoverageUnprovable` | **KILLED** | C7 |
| MX6 | `LayoutDecisionEngine`：`REMOVED_FIELD && !scan.scanned()` → `&& scan.scanned()` | 第三态在决策层被当成安全态（穿透到 liveness） | `readerRootFoundVersusNoRootStillRefusesBothWays` + `landingPointTooShallowForThePackageDepthLeavesNoRoot` + `provableCoverageWithNoReaderStillWaives` + `failedScanIsNotFoldedIntoNoReaders` + `provableCoverageStillAllowsTheNoReaderPath`（5 行同时红） | **KILLED** | C7 |

读数（同一次运行，`results/mutation/*.log`）：`product sha256=de85ebff857b`、`stamp.sourceFingerprint=5fea529e14fa`、
`stamp.git=dfa0ac4`；退出码 0 = 六行全部与声明一致。`mutation-check.sh` 的退出码语义是**与声明比对**而非"必须全击杀"：
某行 SURVIVED 但声明为 KILLED、或声明为 `SURVIVED-UNREACHABLE` 却变成 KILLED，都判 mismatch（exit 1），
从而既不允许把存活藏起来，也不允许文档里"判据不可达"的结论悄悄过期。

**MX1 的第一次结果是 SURVIVED，原因是真实的、也是有用的**：空 `classToPath` 既让根集为空，也让"带被删成员的类没有磁盘落点"
成立，于是 `unmappedWithRemovals` 这条**兄弟判据**先把它拦下——两条判据在绝大多数输入上等价，删掉哪一条都还有另一条。
要真正区分它们，必须构造"**有落点但推不出根**"的输入：类名 `r42g.deep.more.Victim`（4 段）配一个单段相对路径
（`Path.of("Victim.class")` 没有父目录可剥），此时落点在、根集空，只有根集判据能拦。
`landingPointTooShallowForThePackageDepthLeavesNoRoot` 就是为这条判据写的，MX1 因此从 SURVIVED 变成 KILLED。
**这不是改预期凑击杀**：新增断言与被测语义同源（"落点存在不等于能枚举到读者"），且它在**未变异**的产品上必须是绿的——实测如此。

## 3. MX3 存活：`missingFromUniverse` 目前是不可达的防御判据（如实记录）

`missingFromUniverse` 由 `removedByClass.keySet() − Names.external(post.keySet())` 得到，而 `post` 正是用**同一批 key**
（`internalName(newBatchBytes.keySet())`）播种的，`Names.internal` / `Names.external` 互为逆运算。因此：

- 正常入参（点分类名）下该集合恒空；
- 传入内部名（`r42c/Victim`）时 `Names.external` 确实会得到不同的点分名，但 `getRuntimeBytecode(内部名)` 取不到旧字节，
  该类在 `removedByClass` 里就不存在了，判据仍然空转。

结论：**MX3 无法通过任何可构造输入击杀**，它是一条"以后有人改播种方式时兜底"的防御分支。两种处置都不该由本批决定：
要么删掉它、要么在源码注释里写明"它被播种方式蕴含"，让下一个人知道它不可测。本批只如实登记，不碰产品代码。

## 4. 补洞断言（R1 留下的三个缺口）

| 缺口（R1 §4 结论） | 本批断言 | 读数 |
|:--|:--|:--|
| 根集两形态没有行为对照 | `readerRootFoundVersusNoRootStillRefusesBothWays`：同一份 v1/v2 字节 + 同一份"读者在批次外、已编译"夹具，只换 `classToPath` | 有读者根 → `SCANNED_WITH_READERS` + `REJECT`（并点名 `r42g.Bystander`）；空根 → `NOT_SCANNED` + `REJECT`（reason 含 `could not complete`）。**两半都拒，但拒绝理由不同**——这正是"漏报被钉在行为上"的证据 |
| 拒绝面可能被放大成"一律拒绝" | `provableCoverageWithNoReaderStillWaives` | 可证覆盖 + 无读者 → `SCANNED_NO_READERS` + `WAIVE_NO_READERS`（仍放行，未变成一律拒） |
| `projectClassRoots` 无直测 | `rootSetIsDerivedByStrippingThePackageDepth` + `emptyRootSetMakesEveryLoadedClassNonProject` | 根 = 类文件路径剥掉"包段数"层；空映射/null 落点无根；同目录两类共享一根、两目录两根；`roots.isEmpty()` 时任何已加载类都不是工程类（并给出"有自己的输出根时是工程类"的反向对照） |

另外两组把 R2 的三条可证条件拆开钉住：`classWithoutDiskLandingPointMakesCoverageUnprovable`（有根、但批次类没有落点）、
`sameSizeButDifferentMappingSetIsNotCompleteness`（映射数量与批次相同、集合不同）、
`failedScanIsNotFoldedIntoNoReaders`（根下放一个 `CAFEBABE` 伪 class，判定器解析抛错 → `NOT_SCANNED` + `REJECT`），
以及 `landingPointTooShallowForThePackageDepthLeavesNoRoot`（有落点、推不出根）。

## 5. 最终区分：四件事不要混为一谈

R1 的 `dangling=0` 事件之所以能发生，是因为下面四件事在日志与调用方眼里长得一样。本批把它们拆开：

| 形态 | 判据（可观测） | 三态 | 处置 | `scanned()` 旧口径 |
|:--|:--|:--|:--|:--|
| **已扫描** | 扫过且**可证覆盖**；命中与否决定"有读者/无读者" | `SCANNED_WITH_READERS` / `SCANNED_NO_READERS` | 有读者 → 拒；无读者 → `WAIVE_NO_READERS` | `true` |
| **未扫描** | 本轮没有删除成员，或不进入判定 | `NOT_SCANNED` | 拒或要求重启（不做结论） | `false` |
| **扫描失败** | 判定器抛错 / 缓存缺字节（日志 `coverage provable=false reason=…` 指向失败） | `NOT_SCANNED` | 同上 | `false` |
| **无法证明完整** | 根集为空 / 带被删成员的类没有落点 / 推不出根 / `inst == null` | `NOT_SCANNED` | 同上 | `false` |

要点：**后三种共用一个状态但理由各自独立**——三态的第三态不是"待定"，而是一组失败理由的共用出口（理由进日志，处置相同）；
`scanned()` 只是 `!= NOT_SCANNED` 的兼容别名，**不能**再用它区分"没扫"与"扫了但没证据"。
`WAIVE_NO_READERS` 只允许出现在第一行第一列的"可证 + 无命中"格子里。

## 6. 本批没有改判定

`git diff --stat -- core/src api/src` 为空（本批只加测试、载体脚本与文档）。产品判定分支、返回值与 `scanned()` 语义一字未改；
`carrier run.sh --strict` 七场景与 R2 版本的差异仅为新增的读数行（`coverage provable=…`）。

## 7. 边界

- 变异与补洞断言全部在**裸 JVM**（纯 JVM，无 agent）里跑：`inst == null` 时产品按设计判"不可证"，所以需要"可证"的用例都装了最小
  `Instrumentation` 桩（`swapInstrumentationForTest`）。**真机（JBR + 真 agent）上的同一判据未在本批复测**，属 R2 的证据范围。
- `MX3` 的存活不是覆盖漏洞，而是一条不可达判据的性质；它不会让"漏报"复现（漏报由 MX1/MX2/MX5 三条判据拦）。
- 载体不覆盖"读者在 JDK / 第三方 jar 里"（按设计不在扫描范围内，见 `docs/status.md` 风险 12）。
- `plan.tsv` 的 `MX-X02` / `MX-INV-3` 仍是 `[未真机验证]`：本批没有真机读数，不改判。

## 8. 载体自身的退出清理：`chmod 200` 残留让 worktree 删不掉（同批并入的缺陷）

本载体的两个场景**故意**把权限拿走（`unreadable-root` 拿走目录的读+执行，`unreadable-reader-file` 拿走类文件的读），
否则构造不出"扫描枚举不到 / 读不出字节"的终局。旧实现只在一处"下一次运行之前"做恢复，于是**跑完就留着残留**：合流时
集成分支删不掉，最后只能自底向上手工 `chmod` 才清干净。

### 8.1 残留形态（基线复现）

用基线提交 `826e4ff` 的探针直接跑 `unreadable-root`（一个独立 JVM、一个临时 work 目录）：

```
probe exit                            = 0            # 载体自己是绿的
ls -ld work/broken-root/r42cov        = d-w-------    # mode 200，且目录里有 Victim.class
ls work/broken-root/r42cov            = Permission denied
rm -rf work                           = exit 1        # rm: cannot remove '.../r42cov': Permission denied
                                       survived=yes
chmod -R u+rwX + find -type d -exec chmod u+rwx  -> rm -rf exit 0, removed
```

两点读数值得记下来：①**空目录删得掉**（`rmdir` 只需要父目录可写），残留只在"目录里已经有文件"时才咬人——而这个场景恰好会写
`Victim.class`；②`chmod -R u+rwX` 单独不够：它遍历到那个目录时就 `EACCES`，所以还需要一遍"对每个目录显式 `u+rwx`"
（脚本里的 `find … -type d -exec chmod u+rwx`）。这就是"调用了 chmod"与"真的可删"之间的差别。

### 8.2 三条退出路径各自怎么清

| 退出路径 | 清理机制 | 位置 |
|:--|:--|:--|
| 正常结束 / 场景判定失败 / 未捕获异常 | `runScenarios()` 返回后显式 `teardown.run()`；异常分支先 `teardown.run()` 再抛 | `CoverageProbe.main` |
| `System.exit`（含"扫描抛错"的提前返回） | JVM shutdown hook（显式 teardown 用 `AtomicBoolean` 置位，hook 只跑一次） | `CoverageProbe.main`（`r42cov-cleanup`） |
| `SIGINT` / `SIGTERM` | 同上 shutdown hook | 同上 |
| `SIGKILL` / 脚本被外部杀掉 | `run.sh` 在**每个场景之前与之后**都 `restore_all`（`chmod -R u+rwX` + 目录 `u+rwx`） | `run.sh` |
| 脚本自身退出/被中断 | `trap 'restore_all' EXIT`、`trap 'restore_all; exit 130' INT TERM` | `run.sh` |

还原顺序是有讲究的：**先直接还原被登记的路径本身，再遍历**。一个自身不可读的目录无法被 `walk` 枚举，所以"只遍历还原"永远
拿不回它的权限位——旧实现正是这样静默失败的。`cleanup()` 只动 work 目录、它的直接父目录与被登记的路径，**绝不向上 chmod**
（还原 `/tmp` 或 checkout 不是本载体的职责）。

### 8.3 自检：必须有一次真的删除成功

| 层级 | 断言形式 | 失败读数 |
|:--|:--|:--|
| 探针 | `deleteTree`：`Files.walk` 逆序 `deleteIfExists`，两轮；仍未消失则 `chmod -R` 兜底再删；输出 `cleanup=ok removal=absent|already-absent` | `cleanup=failed removal=still-there problems=[…]` |
| `run.sh`（每场景） | 日志里必须有 `cleanup=ok …`，且 `[ ! -e "$work" ]` | `RESIDUE-CHECK: … survived / printed no cleanup reading` |
| `run.sh`（收尾） | 把整个 `results` **复制**一份再 `rm -rf` 删掉：拷贝保留 mode，所以残留会让 `cp -a` 或 `rm -rf` 失败 | `DELETABLE: FAIL - cannot copy … / survived rm -rf` |

### 8.4 三条退出路径的实测读数

| 路径 | 怎么造 | 读数 |
|:--|:--|:--|
| ① 正常 | `bash run.sh --strict` | exit **0**；7 场景全 GREEN，每行 `cleanup=ok removal=absent`；`DELETABLE: ok - a copy of results was removed with rm -rf` |
| ② 断言/异常 | 临时在 `unreadable-root` 硬化之后注入一次 `IllegalStateException`（跑完按 sha256 还原源码） | 该行 **RED**；载体 exit **1**；日志仍有 `cleanup=ok removal=absent`；`results/work/unreadable-root` 不存在；`DELETABLE: ok` |
| ③ 中断 | A：给探针 JVM 发 `SIGINT`（先轮询确认"不可读目录已存在"再打断；临时注入 6s 窗口以便观测，跑完还原）；B：`run.sh` 正在残留窗口内时发 `SIGINT`；C：`timeout -s INT 6 bash run.sh --strict` | A：`probe exit=130`，hook 打印 `cleanup=ok removal=absent`，work 目录消失；B：`run.sh exit=130`，无残留，`DELETABLE: ok`；C：`exit=124`（timeout 触发），`DELETABLE: ok` |

方法学备注：中断证据必须 `set -m`（作业控制）后再把 JVM/脚本放到后台，否则非交互 shell 的后台子进程继承 `SIG_IGN`，
`kill -INT` 是空操作——第一版证据脚本就因此得到 `probe exit=0`（"看起来通过"，其实什么都没测）。

### 8.5 同类问题的登记

`grep -rn 'setReadable(false\|setExecutable(false\|setWritable(false' tests/adversarial/*/src` 只命中本载体
（`CoverageProbe` 的两处硬化）；其余载体不触碰权限位，**未发现同类残留**。本条只登记，不改其它载体。
