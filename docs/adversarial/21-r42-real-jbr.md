# R42 真机 JBR 验证：三态判定在真实 agent + 真实 `Instrumentation` 下的读数

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md) 风险 42）
>
> 战役 battle-20261204151117-f794（J1）。载体：`tests/adversarial/r42-reader-coverage/real-jbr.sh` + `src/remold/RealJbrProbe.java`
> （新增；不改产品代码）。这一轮的问题不是"能不能再绿一次"，而是**三态判定在真 JVM 里是否真的出现**，以及
> **拒绝到底来自扫描结论还是别的门顺手挡的**。
>
> 复现：`JBR_HOME=/opt/idea/jbr bash tests/adversarial/r42-reader-coverage/real-jbr.sh`（退出码 0 = 每一行与声明一致）。

## 1. 环境与产物身份

| 项 | 读数 |
|:--|:--|
| JBR（`java -version` 原文） | `openjdk version "21.0.8" 2025-07-15` / `OpenJDK Runtime Environment JBR-21.0.8+9-1163.69-jcef (build 21.0.8+9-b1163.69)` / `OpenJDK 64-Bit Server VM JBR-21.0.8+9-1163.69-jcef (build 21.0.8+9-b1163.69, mixed mode, sharing)` |
| 基线 main SHA | `8f47b1736de15735825e241083ee80766f76dd64`（= 分支 `agent/batch-j1-20261204151117-f794` 的 base） |
| 载体提交 head | `2b660204668ffb6f44b7dbd28fe424162b6401d0` |
| 产物 | `core/build/libs/remold-agent.jar`，sha256 `20c473c83e4fda39…` |
| 产物自述提交 | `stamp.git.sha = 8f47b1736de15735825e241083ee80766f76dd64` |
| 源码指纹 | `stamp.sources.fingerprint = 5fea529e14fac8d36008f366eb6c9c9ca7eb306ef29b81fb807d3c4f3f7c5afa` |
| 载入方式 | `via=javaagent`（`-javaagent:remold-agent.jar`，`premain` 装的**真** `Instrumentation`；探针经 `-Xbootclasspath/a:` 与 `remold.*` 同 loader，从而同运行时包，才能调包私有扫描入口） |

`instrumentation.kind=real`（`getAllLoadedClasses().length ≥ 500` 才认；桩实现只会给出个位数，因此"拿桩跑出真机结论"这种情形在这一列就会被判成 `INCONCLUSIVE` 并 exit 2）。

## 2. 六场景读数表

每场景独立子进程（扫描读的是**已加载**类，同 JVM 会把上一场景的读者宇宙带进来）。`roots/post/mapped/scanned/unmapped` 与 `coverage provable` 全部取自产物自己的
`[LAYOUT-READERS] coverage …` 两行；`reasonSource` 是判决来自哪个分支。

| # | 场景 | roots | post | mapped | scanned | unmapped | provable | 终局 | 理由来源 |
|:--|:--|:--|:--|:--|:--|:--|:--|:--|:--|
| 1 | 有根 + 有读者（`ReaderA` 读被删字段 `b`） | 1 | 2 | 1 | 2 | 0 | `true` | **REJECT**，点名 `[r42real.ReaderA]` | `LayoutDecisionEngine`「REMOVED_FIELD 且 scan 有发现」分支 |
| 2 | 有根 + 无读者（`ReaderB` 只读 `a`） | 1 | 2 | 1 | 2 | 0 | `true` | **WAIVE_NO_READERS**，`readers=[]` | `LayoutDecisionEngine`「REMOVED_FIELD 且 scan.scanned() 且无发现」分支 |
| 3 | 空根集（整批无磁盘落点） | **0** | 1 | 0 | 1 | 1 | **`false`** | **REJECT**，reason 含 `could not complete` | 「REMOVED_FIELD 且 `!scan.scanned()`」分支（明说 liveness 判据回答的是另一个问题） |
| 4 | 根非空但被删类无落点 | 1 | 3 | **0** | 3 | 1 | **`false`** | **REJECT**，reason 含 `could not complete` | 同上 |
| 5 | 不可枚举的根（见 §3 后的 FINDING） | 1 | **1** | 1 | 1 | 0 | **`true`** | **WAIVE_NO_READERS**（观察行，不是通过行） | 「REMOVED_FIELD 且 scan.scanned() 且无发现」分支 |
| 6 | 扫描失败：产物自己的 abort 占位 | — | — | — | `scanned=false` | — | — | **REJECT**，reason 含 `could not complete` | 同上（`!scan.scanned()`）——**没有折叠成"无读者"** |

第 1 行点名读者类的原文：`scan.readers = [r42real.ReaderA]`。第 2/5 行的 `reason` 是 `(none)`：`WAIVE_NO_READERS`
携带的是结构化判决，没有自由文本；拒绝行才有 reason 文本（如第 3 行的 `field(s) removed but the reader scan could
not complete — the liveness check answers a different question …`）。

## 3. 两条判别性对照

### 3.1 是扫描结论在拦，还是别的门顺手拦了？（成对读数）

同一个 `decideLayout` 入口、同一个真实 JVM、同一批夹具，只改"删没删成员"：

```
harmless update (no member removed): PASS    <- LayoutDecisionEngine nothing-to-judge 分支
member removal with a reader:        REJECT  <- LayoutDecisionEngine REMOVED_FIELD && scan.hasFindings() 分支
```

**只有成对出现才可归因**：如果只看 REJECT，那可能是 `LayoutGate`、`StartupGate` 或任何别的门挡的；现在"该放行的被放行
（`PASS`）"与"该拒的被拒（`REJECT`）"同时出现在同一条路径上，且各自打印了产出它的分支，拒绝才算落到扫描结论上。
注意 `PASS` 不等于"扫描后放行"——它表示本轮**没有成员被删**，扫描根本没启动（`stage=absent`），这也是为什么第 2 行
的放行必须另行自证（下节）。

### 3.2 「可证无读者仍放行」必须由"扫描完成且无读者"支撑

```
scanned=true readers=[] coverage provable=true verdict=WAIVE_NO_READERS
```

三个读数**同时**出现才允许把这行算作放行证据：若扫描没跑（`scanned=false`）或覆盖不可证（`provable=false`），
放行就退回"没发现读者是因为没看"——那正是风险 42 的原始病。脚本对这两条做了硬断言（缺任一即 `MISMATCH` 并 exit 1）。

## 4. 与裸 JVM（桩）结果的差异

| 结论 | 裸 JVM + 桩（`run.sh`） | 真机（本轮） |
|:--|:--|:--|
| 扫描入口能被驱动到 6 种状态 | 是（映射由探针控制） | 是（读者宇宙由真实已加载类提供） |
| `WAIVE_NO_READERS` 真的会放行 | 是 | **是**，且 `scanned=true` + `provable=true` 双读数支撑（新增证据强度） |
| 空根集/无落点 → 拒 | 是 | 是（**被加强**：现在能指认 `provable=false` 的具体集合差） |
| 读者类被点名 | 是（构造的类名） | **被加强**：点名的 `r42real.ReaderA` 是 JVM 真的加载过、`CodeSource` 落在根下的类 |
| 扫描失败不折叠成"无读者" | 是（异常路径） | 是（abort 占位 → 同一拒绝分支） |
| `via` | 无（无 `-javaagent`） | `via=javaagent` |
| 不可枚举的根 | 桩下 `unreadable-root` 只断言"探针不崩" | **发现真问题，见 FINDING** |

**没变**的：判决分支、reason 文本、`WAIVE_NO_READERS` 的触发条件、六态集合本身。**被加强**的：放行行的
`scanned`/`provable` 双读数、读者类的真实身份、`reasonSource` 可指认到分支。

### FINDING（本批发现，未修：改它就是改产品代码）

第 5 行（`unreadable-subtree`）：把一个子目录置成不可枚举后，扫描**没有**中止，而是把它**静默跳过**，
`post` 只剩批次类（`post=1`），`coverage provable=true`，读者集合为空，于是 `WAIVE_NO_READERS` 放行。

```
unreadable-subtree   real   WAIVE_NO_READERS  scanned=true  readers=[]  provable=true
  reasonSource: LayoutDecisionEngine REMOVED_FIELD && scan.scanned() && !hasFindings() 分支
```

这与风险 42 的形状一致：**"没看到读者"被当成"没有读者"**，只是这次的漏看发生在文件系统枚举层而不是扫描未启动。
成因在 `RemovedMemberScanner.collectClassFiles`（`:513-535`）：单个文件读失败被显式吞掉（注释即写明"不影响整体"），
而遍历异常在这条路径上也没有被计入 `coverage`。本批**按纪律不改产品、不放宽任何断言**，故此行只记录、并在脚本里
标记为 `FINDING`（不进入通过列）；修复应作为独立批次（把"枚举未完成"计入三轴判定，使这类根落到 `NOT_SCANNED`）。

## 5. 剩余边界

1. **只在 JBR 21 上跑过**；DCEVM/TravaJDK 11 与 JBR 17/25 未回归。
2. **没有真正做 `redefineClasses`**：本轮判的是"布局门给什么结论"，不是"重定义之后现场是否炸"。真机端到端重定义属于
   风险 42 的下一层验证（需要补丁现场 + 存活实例），本批不含。
3. **`decision-unscanned` 是合成占位**：它证明判决层拒绝，不证明某次真实的中断会把占位送进来——真实中断路径（torn
   batch / 未缓存字节）从载体输入不可构造，需另设探针。
4. **第 5 行的 FINDING 未修**（见上），因此"不可枚举的根"目前**不是** fail-closed。
5. **`-Xbootclasspath/a:`** 是让探针与 `remold.*` 同 loader 的手段；JDK 后续版本若移除该选项，需要改用 agent 侧
   加载探针的方式。当前 21.0.8 实测可用。
6. **容器内文件权限**：本环境以 `ubuntu` 运行，但 `chmod 000` 对同一用户仍可被 `Files.walk` 绕过/静默跳过（第 5 行的
   现象即部分由此暴露），所以"权限位"不能当作扫描失败的构造手段；脚本已改用真实目录枚举失败而非权限假设。
