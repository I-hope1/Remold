# AF-X01：探针新鲜度判「JVM 实际加载的产物」

> **文档类型**：实测记录（只登记读数与口径；实现状态与残余风险以 [`docs/status.md`](../status.md) 风险 39 为准）

本文件记录 AF-X01 的读数：把 `tests/src/AgentFreshness` 的判据从"探针 classpath 副本 vs 构建目录"改成"JVM
实际加载的那份产物 vs 构建目录"，以及为此付出的方案代价。入口：
`bash tests/adversarial/agent-freshness/run.sh --strict`（7 行，每行一个独立子 JVM）。

## 1. 判定语义（三分，不是布尔）

| 判定 | 含义 | 调用方必须怎么用 |
|:--|:--|:--|
| `FRESH` | 实际加载的字节与权威构建产物在**规范文本**上一致（忽略 relocation 改名） | 可以继续 |
| `STALE` | 两侧规范文本不同 —— 真的陈旧或被人替换 | 必须报失败 |
| `INCONCLUSIVE` | 取不到实际加载的产物 / 读不出可比对的两侧 | **不算通过**（`isFresh()==false`） |

取证对象由 `RemoldAgent.class.getProtectionDomain().getCodeSource().getLocation()` 定位：是 jar 就用 `ZipFile`
读同名条目，是目录就用资源流；定位不到直接 `INCONCLUSIVE`。

## 2. 七行读数（`run.sh --strict`，JBR 21.0.8，HEAD `015f7e6` 起）

| 行 | 断言（全部以"行内 check 全过"为 GREEN） | 读数 |
|:--|:--|:--|
| `relocated-jar` | **正常发行 jar 必须判 FRESH**（否则整套方案是假红） | jar 规范文本 `fbd0522522f8b739…` = 构建产物 `fbd0522522f8b739…` → `FRESH`，`checks=1` |
| `source-newer-than-jar` | jar 早于源码（jar 里少一个字段）→ `STALE` | jar `fbd05225…` vs 新侧 `a45bfa82…` → `STALE` |
| `jar-rebuilt-stale-content` | jar 重建过但内容陈旧 → `STALE` | `STALE` |
| `jar-replaced` | jar 被人替换 → `STALE` | `STALE` |
| `wrong-product-loaded` | 实际加载产物能被点名；从**那份产物**读出的类与构建产物一致；换成别的版本 → `STALE` | `loadedProduct=/…/core/build/libs/remold-agent.jar`，`checks=3` 全过 |
| `unknown-product` | 产物不可读 → `INCONCLUSIVE` 且 `isFresh()==false` | `judge(null, built)=INCONCLUSIVE`，`checks=2` |
| `raw-byte-control` | 对照：raw 字节**确实不等**，而规范文本判定不受其影响 | jar raw `0574bd32ef22` vs 构建 raw `6497e4082ba1`；`judge(...)=FRESH` |

退出码：全行匹配声明 → `0`；任一行与声明不符 → `1`；前置不成立（无 JBR / 无产物 / 探针不编译）→ `3`。
`--strict` 下 `INCONCLUSIVE` 不算通过。

## 3. 为什么整段字节归一化不可行（否证过程）

先试的方案是"把两侧常量池里的 `remold/internal/asm` 替换回 `org/objectweb/asm`，再比整段字节哈希"。
读数：`remold/RemoldAgent.class` 归一化后 `c6e37daf…`，构建产物 `0975cda3…` —— **仍然不等**。

原因：`core/build.gradle` 的 `shadowJar` 除了 `relocate 'org.objectweb.asm' → 'remold.internal.asm'`，还会
**重排常量池**、改写 `InnerClasses` / `BootstrapMethods` 等结构。也就是说 relocation 不只是"改名字"，它改变了
字节布局；任何依赖"原始字节顺序"的归一化都补不回来。

因此改用**规范文本**：类名/父类/接口、字段与方法的 `access+name+desc`、排序后的字符串与数字常量（字段常量与
`LDC` 常量），并把重定位包名还原，最后对该文本取哈希。这份文本与常量池编号无关，所以对 relocation 免疫；代价见 §6。

## 4. 两次"假存活"的经过（否证过程同样是交付物）

### 4.1 第一次：`mut-20261201082127-367d`（战役 `battle-20261201081432-0189`）

变异打 `core/src/remold/ref/InitFix.java`，载体 `pending-lifecycle` 仍 15 行全 GREEN（`PENDING-LIFECYCLE OK`），
于是被记为 survived。核实后判定为**假存活**：那次运行用的是**没重建的 agent jar**，变异根本没被加载。该证据按
"第一次假存活"保留，不作为变异结论；此后该载体的 `run.sh` 增加"`core/src` 比 jar 新就重建"的前置，并支持
`REBUILD=1` 强制重建（AF2 的 m05 重测即用 `REBUILD=1` 跑）。

### 4.2 第二次：改判定实现但跑的是旧的 `tests/build/classes`（本批实测）

探针是拿 `tests/build/classes/java/main` 里的 `AgentFreshness` 编译的；`run.sh` 原来只在 **jar 缺失/陈旧** 时
调 Gradle，于是"只改 `tests/src`"不会触发 `:tests:compileJava`，判定实现改了却仍用旧字节判分：

| 步骤 | 动作 | 读数 |
|:--|:--|:--|
| 1 | 在 `tests/src/AgentFreshness.canonical` 里删掉 relocation 还原（logic 变异） | — |
| 2 | `run.sh --strict --only relocated-jar`（不重编译 tests） | `relocated-jar GREEN OK`，**退出码 0** ← 假存活 |
| 3 | `run.sh` 增加"`tests/src` 比 `tests/build/classes/java/main/AgentFreshness.class` 新就先 `:tests:compileJava`" | — |
| 4 | 同一变异再跑 | `relocated-jar green 1 RED MISMATCH`，**退出码 1** ← 击杀 |
| 5 | 还原变异再跑 | 7 行全 `GREEN OK`，退出码 0 |

这条与 §4.1 是同一个病的两种形态：**判据自己吃到了旧字节**。`run.sh` 里因此显式写了"本载体只消费
`AgentFreshness` 这一个 `tests/src` 类，新增消费点必须同步扩这个检查"。

## 5. 五类失真场景与断言的对应

| 场景（战役目标原文） | 行 | 期望判定 |
|:--|:--|:--|
| relocation 之后的正常发行 jar | `relocated-jar` | `FRESH`（必须绿） |
| 源码改了 jar 未重建 | `source-newer-than-jar` | `STALE` |
| jar 重建但内容陈旧 | `jar-rebuilt-stale-content` | `STALE` |
| jar 被人为替换 | `jar-replaced` | `STALE` |
| 运行期加载了错误版本 | `wrong-product-loaded` | 从实际产物读出的类 `FRESH`；换成别的版本 `STALE` |
| 无法确认实际加载产物 | `unknown-product` | `INCONCLUSIVE` 且 `isFresh()==false` |

## 6. 残余面（已进 [`docs/status.md`](../status.md) 风险 39）

**规范文本不含指令流**，因此**纯方法体改动发现不了**。实测：往 `remold/ref/InitFix.class` 的
`transformNow` 方法体头部插一条 `NOP`（API、常量、签名都不变）：

```
raw.original      = 6497e4082ba1bea6
raw.bodyChanged   = 4bbd8a4230af8aef
raw.equal         = false
canonical.original    = fbd0522522f8b739
canonical.bodyChanged = fbd0522522f8b739
judge(bodyChanged, original) = FRESH
```

即：raw 明显不同，`judge` 仍判 `FRESH`。同工作区内只有"改动落在两个产物之间"时，构建目录比对才能兜住；
若两侧产物都由同一份旧源码构建（源码改了、classes 与 jar 都没重建），判据依然 `FRESH`——它比的是产物与产物，
不看源码时间戳（`gitState()` 只打印 `sha=/branch=/tree=`，不参与判定）。此外 `AGENT_CLASSES` 只列
`RemoldAgent` / `InitFix` / `ClassDiffUtil` 三个类，其它类的新鲜度不在覆盖内。

硬化方向（**未实施**，留作后续）：①构建往 jar 写 build-stamp 资源（源码 HEAD + 参与类哈希清单），探针从运行中的
agent 读回比对，可顺带把"被比较类数 < 期望数"判红；②在规范文本里加入**指令流指纹**（例如按 opcode+operand
规范化的指令序列哈希），把方法体也纳入比较。

## 7. 复现

```bash
bash tests/adversarial/agent-freshness/run.sh --strict                 # 7 行
bash tests/adversarial/agent-freshness/run.sh --strict --only relocated-jar
bash tests/adversarial/agent-freshness/run.sh --list-modes
```

现场：`tests/adversarial/agent-freshness/results/logs/<row>.log`（每行一份 `OBS …` 读数）。§4.2 的复现需要
`tests/src` 有一处未重编译的改动，§6 的读数用一个往方法体插 `NOP` 的小程序（ASM）即可重放。
