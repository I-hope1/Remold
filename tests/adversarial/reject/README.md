# T10 恶意输入拒绝探针（战役 battle-20261129133653-1ed8 · 批次 B）

> 本目录是**对抗测试载体**，不是产品实现。实现状态以 [`docs/status.md`](../../../docs/status.md) 为准；
> 本文件只登记本探针的**运行方式与实测读数**（读数标明环境与轮次，不跨轮次拼接）。

目标：证明「攻击者给的任意畸形 class / 热更包」不会让 Remold 崩溃或污染运行态，错误可定位，且
**拒绝之后旧版本继续可用**。判定等级沿用 [`docs/adversarial/00-program.md`](../../../docs/adversarial/00-program.md)：
`PASS`（允许的变更正确落地）/ `REJECT`（不支持的输入被显式拒绝且旧版本可用）/ `FAIL`（静默接受、静默损坏、
半完成状态、残留）/ `CRASH`（JVM 死亡）。

## 1. 形态

一个场景一个 JVM（子进程）：畸形输入一旦越过入口门禁，在增强重定义（JBR + `AllowEnhancedClassRedefinition`）
上可能直接 `EXCEPTION_ACCESS_VIOLATION`，共享 JVM 会把「一个缺陷」变成「没有数据」。

探针进程的启动形态：

```
java -Xbootclasspath/a:build/classes -javaagent:core/build/libs/remold-agent.jar \
     -cp build/fixtures/v1 remold.RejectProbe --corpus corpus --entry <id> [--mode prod|bypass]
```

- `-javaagent:` 挂的是**真实 Remold agent**（`:core:shadowJar` 产物）。
- 探针类 `remold.RejectProbe` 用 `-Xbootclasspath/a:` 放进 bootstrap，与 agent 类同一个 runtime package，
  于是能直接调用**生产入口** `RemoldAgent.applyRedefinitions(...)`（包内可见）；不是探针自造的
  "先 gate 再 redefine" 管线。
- 判定只认业务终局：`RedefineOutcome` 的成功集合、被攻击类的 `value()` / 字段状态、成员形状、agent 自己的
  `[BYTECODE-GATE]` / `[HOTSWAP-SKIPPED]` 证据行，以及缓存 / pending 对齐表 / 临时目录的残留扫描。
  不用 `assertDoesNotThrow`、不用日志行单独当通过依据。

## 2. 目录

| 路径 | 作用 |
|:--|:--|
| `run.sh` | 总入口：构建 → 校验 corpus 摘要 → 逐条目子进程跑 A–F/CTRL → 跑 G 组（JBR21/JBR25）→ 汇总表 |
| `build.sh` | 编译夹具 v1/v2/v3（`--release 11`，major 55）、共享库、corpus 生成器与探针 |
| `src/remold/RejectProbe.java` | `package remold`，单条目执行器；`--mode bypass` 是 G 组的负对照 |
| `src/remold/adversarial/reject/CorpusGenerator.java` | 由夹具字节生成 corpus（确定性，可 `--verify`） |
| `fixtures/v1,v2,v3` | 被攻击类 `probe.victim.Victim` / `Peer` 的三个版本（成员形状相同，只有方法体/常量不同） |
| `corpus/` | **进 git 的攻击样本**：`payloads/<id>.class` + `manifest.json`（人读：变异说明/期望判定/sha256）+ `manifest.tsv`（探针读） |
| `../../../tests/src/remold/adversarial/` | 纯 JVM 的 JUnit 侧：判定真值表、manifest 结构/sha256、corpus↔产品门禁对账 |

共享的纯函数库放在 `tests/src/remold/adversarial/`（`RejectBytes` / `RejectClassFile` / `RejectVerdicts`），
探针与 JUnit 用同一份实现，避免「测试写一套、运行时另一套」。

## 3. 运行

```bash
# 全量（A–F + CTRL + G 组，默认每个条目跑 2 次做确定性对照）
bash tests/adversarial/reject/run.sh

# 只看指定 id（PR 门用的形态；逗号分隔）
bash tests/adversarial/reject/run.sh --skip-jbr --once --entries B01-illegal-opcode,B03-stackmap-inconsistent
# 快速迭代 / 只看某一类 / 无 JBR 的机器
bash tests/adversarial/reject/run.sh --once --only A0
bash tests/adversarial/reject/run.sh --skip-jbr

# 产品修复后（已知缺陷重新变成失败）
bash tests/adversarial/reject/run.sh --strict

# 夹具有意升级：重新生成 corpus 并**人工 review diff**
bash tests/adversarial/reject/run.sh --update-corpus

# 用别的运行时主号判同一份已提交字节（显式逃离阀，见 §3.2；汇总行会打漂移标记）
REJECT_RUNTIME_JDK=/path/to/jdk25 bash tests/adversarial/reject/run.sh --skip-jbr --allow-runtime-drift
```

环境变量：`REJECT_JDK`（默认 `/home/ubuntu/.jdks/temurin-21.0.13`，需带 `javac`；同时是默认的**判定运行时**）、
`REJECT_RUNTIME_JDK`（只换判定运行时、不换 javac，语料字节不变）、`JBR_HOME`（默认 `/opt/idea/jbr`）、
`JBR25_HOME`（默认 `/home/ubuntu/deopt-study/jbr/ext25`）、`REJECT_AGENT_JAR`。
agent JAR 缺失时 `run.sh` 会用全局 Gradle home（`${GRADLE_USER_HOME:-$HOME/.gradle}`）自动 `:core:shadowJar`。

退出码：0 = 所有条目到达声明判定（已知缺陷以 `KNOWN-DEFECT` 单独报出）；1 = 存在 FAIL / CRASH / 非确定性
（或 `--strict` 下的已知缺陷）。每个场景的 stdout 在 `build/runs/<runtime>.<id>.<mode>.log`，崩溃现场
`build/logs/hs_<runtime>_<id>_<mode>.log`。

## 3.1 谁在什么时候跑它

| 通道 | 跑什么 | 命令 |
|:--|:--|:--|
| `:tests:check`（每次 PR） | **纯 JVM 组**的四条代表形态，**每条对应一类独立失败原因**：`B01-illegal-opcode`（指令流里的 0xCB 非法操作码 → `BytecodeCodeCheck.decodeOne`）、`B03-stackmap-inconsistent`（StackMapTable 结构 → `BytecodeCodeCheck.checkStackMapTable`）、`B08-legacy-class-major`（class major < 50 → `RemoldAgent.majorSafetyProblem`），加负向对照 `CTRL-valid-v2`（必须照常生效） | `./gradlew :tests:rejectCorpusJvm`（等价 `bash run.sh --skip-jbr --once --entries …`，本机约 9 s） |
| `:tests:check`（可选全量） | 全部 45 条 A–F + CTRL（约 33 s，语料阶段） | `./gradlew :tests:rejectCorpusJvm -PrejectCorpusFull=true` |
| nightly / `ci:adversarial` label | 完整语料 `--strict` + G 组（增强 JBR 崩机回归）+ soak / concurrency / runtime-matrix | `JBR_HOME=… bash run.sh --strict` |

`rejectCorpusJvm` 只负责选组与退出码透传，判定仍在本脚本内（不复制第二份判定表）；G 组因为需要增强
JBR 且会主动触发 JVM 崩溃，不进 PR 门。Gradle 任务的跳过条件（非 Linux / 缺 JDK 21 toolchain /
agent JAR 未构建）会打印 `rejectCorpusJvm SKIPPED: <原因>`，不静默变绿。
javac 解析顺序：`REJECT_JDK` → `JDK21_HOME` → `JDK25_HOME` → `JAVA_HOME` → `PATH` 上的 `javac`
（语料字节是 javac 版本的函数，因此要求 JDK 21+；找不到时脚本直接以非零退出）。ASM jar 从 `${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1/org.ow2.asm` 取，也可用 `ASM_JARS` 覆盖。。

## 3.2 校准基线（语料绑定 javac、判定绑定运行时主号）

两份事实写在 `corpus/calibration.json` 里，而不是留在散文里：

| 事实 | 为什么 | 字段 |
|:--|:--|:--|
| 语料字节是 **javac 版本**的函数 | 同一份夹具换 javac 编译，常量池顺序 / StackMapTable 形状会变 → `--verify` 的摘要对不上 | `javacVersion` / `javacMajor` |
| 期望判定是 **运行时主号**的函数 | 实测 `B04 max_stack`、`C04 bootstrap index`、`E01 wrong return type` 在另一个主号上行为不同 → 同一份字节会给出不同结论 | `runtimeVersion` / `runtimeMajor` |

- **主号不符 → 立即失败**（在编译夹具之前），消息形如
  `corpus calibration drift: calibrated javac 21 / runtime major 21, got 25 / 25 — re-calibrate deliberately (see README §3.2) or pass --allow-runtime-drift`；
  `build.sh` 生成语料时同样拒绝（除非带 `--allow-runtime-drift`）。
- **`--allow-runtime-drift`** 是显式逃离阀：放行，但 `run.sh` 的汇总行会打
  `calibration: DRIFT ACCEPTED (--allow-runtime-drift) — this run is a measurement, not a verdict against the committed baseline`，
  既不会被当成干净结果，也不会被静默忽略。
- **同主号、不同构建**（例如 21.0.13 vs 21.0.13.1）不算漂移：只打一行 `note:` 说明版本，随后仍由语料摘要
  检查（`--verify`）决定这批字节是否还一致。
- 重新校准是**故意动作**：换 javac 后 `--update-corpus` 重新生成 → review `corpus/` 的 diff → 更新
  `calibration.json` → 一起提交。汇总行每次都打印 `calibration: javac <ver> (major N) / runtime <ver> (major N)` 与已提交基线。

**四条代表形态与三类独立失败原因**（`check` 默认档）：每个 payload 与原始夹具只差 **1 个字节**（实测
`cmp -l`：B01 偏移 1314、B03 偏移 1580、B08 偏移 8），分别落在方法体指令流、StackMapTable、class 文件头，
命中的是三个不同的检查点（见 §3.1 表格）。因此改坏其中一个检查，只会让对应的那一条变红——这才满足
"一个测试对应一个独立失败原因"的分层要求；全量 45 条属于 runner + 数据表的覆盖，走 nightly / label /
`-PrejectCorpusFull`。

## 4. corpus 设计（六类 + 两个对照组）

生成方式：由真实 `javac` 产物按**结构偏移**打补丁（`RejectClassFile` 定位常量池 / 成员 / 属性 / Code
内部偏移），因此每个变异都表达成"this_class 的 u2 / NestMembers 首个索引 / Code 的 max_stack"这类语义位置，
而不是某个字节编号；并且故意不做 ASM 重编码——corpus 必须能承载 class 库拒绝**写出**的字节。

| 类别 | 条数 | 覆盖 |
|:--|--:|:--|
| A 结构异常 | 9 | 魔数、头部截断、常量池计数为 0 / 池被截断、this_class 越界、this_class 指向非 Class 项、super_class 之后全缺、属性长度撒谎、属性表计数撒谎 |
| B 字节码异常 | 7 | 非法操作码、跳转越界、StackMapTable 帧不一致、max_stack 下溢、局部变量越界、异常表 handler 越界、Code 属性长度撒谎 |
| C 元数据异常 | 7 | NestMembers 索引越界、注解 attribute_length 撒谎、BootstrapMethods 索引越界、Signature 索引越界、InnerClasses 索引越界 + 2 条 REPORT-GAP（注解 element_value tag、Signature 字符串） |
| D 资源耗尽 | 4 | Code 属性长度 0x7FFFFFF0、常量池计数 0xFFFF、方法数/字段数 0xFFFF——**声明尺寸撒谎**，必须在 O(1) 内拒绝；探针带 5s/条目预算，禁止真把 JVM 打死 |
| E 语义异常 | 5 | 返回类型与描述符不符、重复字段、非法字段描述符、重复方法、描述符替换（arity 不符） |
| F 包级异常 | 8 | 包内混入畸形成员、同包同名"好拷贝+坏拷贝"、同包冲突副本、成员顺序反转、包摘要不匹配（ingest 拒绝）、同包重复提交 |
| CTRL 负对照 | 4 | 合法 v2 必须被接受、字节完全相同的重复提交必须接受、语义无关变异（SourceFile）不得被拒、二进制名不匹配必须被拒 |
| G 增强 JBR 崩机组 | 1（3 条输入） | ①`{0x00}` ②合法 class 但名字不匹配 ③CP 合法但指令非法（`0xCB`），在 JBR21 / JBR25 上各跑生产路径 + 绕过门禁的负对照 |

负对照的必要性：没有 `CTRL-valid-v2`，"全部拒绝"的桩也能让整套语料变绿；没有 `CTRL-unrelated-sourcefile`，
"把合法 class 也拒掉"的过严门禁不会被发现。JUnit 侧另有 `accept` 条目"必须真的落地"的断言。

## 5. G 组：增强 JBR「畸形输入不崩 VM」真机回归

`docs/status.md` §5 风险 13 描述：JBR 25 + `-XX:+AllowEnhancedClassRedefinition` 在 `redefineClasses`
收到畸形 `ClassDefinition` 时会在 `VM_EnhancedRedefineClasses::do_topological_class_sorting` 直接
`EXCEPTION_ACCESS_VIOLATION` 崩进程。`RedefineEntryGate` 落地后，残余项写的是「本机无 JBR 25，未真机复现」。
本组把它变成**已观测**：

- `prod`：走真实生产入口，期望显式拒绝、进程存活、旧类仍可调用、且该轮不打印 `HotSwap successful`。
- `bypass`：**同一个畸形字节**绕开入口门禁，直接 `Instrumentation.redefineClasses`（独立子进程）。
  该分支允许非零退出 / hs_err，记为 `EXPECTED-CRASH-CONTROL`；若它**没崩**，`run.sh` 会告警
  "门禁的效果无法归因"（该 payload 在这个运行时上本来就无害）。

**与 `tests/src/remold/RedefineEntryGateTest` 的分工**：那边在 Java 边界上断言「9 类畸形字节不进入
`redefineClasses`、原因非空、skip 台账有记录、合法字节放行且送进 JVM 的是同一份引用」；本组断言的是
**真机进程存活**与**业务终局**（旧版本仍可调用）。前者证明"门禁判了"，后者证明"判了之后 VM 没死"，
两者口径必须一致：同一份 corpus 的两个入口读的是同一批字节。

## 6. 实测读数（本机，2026-11-29，单轮）

环境：corpus `jdk21` 段用 Temurin 21.0.13；G 组用 `/opt/idea/jbr`（JBR 21.0.8）与
`/home/ubuntu/deopt-study/jbr/ext25`（JBR 25.0.4.1），两者均带 `-XX:+AllowEnhancedClassRedefinition`。

| 类别 | total | PASS | REJECT | FAIL | CRASH |
|:--|--:|--:|--:|--:|--:|
| A-structure | 9 | 0 | 9 | 0 | 0 |
| B-bytecode | 7 | 0 | 7 | 0 | 0 |
| C-metadata | 7 | 2 | 5 | 0 | 0 |
| D-resource | 4 | 0 | 4 | 0 | 0 |
| E-semantic | 5 | 0 | 5 | 0 | 0 |
| F-package | 8 | 4 | 4 | 0 | 0 |
| CTRL-control | 4 | 3 | 1 | 0 | 0 |
| **合计** | **44** | **9** | **35** | **0** | **0** |

G 组（`prod` 行是生产路径，`bypass` 行是负对照）：

| runtime | payload | prod | bypass | 备注 |
|:--|:--|:--|:--|:--|
| JBR 21.0.8 | `{0x00}` | REJECT（存活） | `InternalError`（未崩） | 该运行时上此输入本身无害 → 门禁效果不可归因（`NO-CRASH-WARN`） |
| JBR 21.0.8 | 名字不匹配 | REJECT（存活） | `InternalError`（未崩） | 同上 |
| JBR 21.0.8 | 非法操作码 | REJECT（存活，已修） | CRASH | 见 FINDING-1 |
| JBR 25.0.4.1 | `{0x00}` | REJECT（存活） | **CRASH**（`do_topological_class_sorting`） | 风险 13 的真机复现 |
| JBR 25.0.4.1 | 名字不匹配 | REJECT（存活） | **CRASH**（`do_topological_class_sorting`） | 风险 13 的真机复现 |
| JBR 25.0.4.1 | 非法操作码 | REJECT（存活，已修） | CRASH | 见 FINDING-1 |

## 7. 本探针发现（FINDING / GAP）

- **FINDING-1（严重，已修；`--strict` 现在全绿）**：入口门禁的 ASM 结构解析不检查方法体指令流，
  于是非法操作码 `0xCB`（`B01-illegal-opcode`）能一路走到 JVM：标准 JVM 由验证器拒绝（`VerifyError`），
  而 **JBR 21 / JBR 25 的增强重定义会真正应用它**，随后调用该方法的瞬间 SIGSEGV（hs_err Java 栈顶
  `probe.victim.Victim.value()I+0`，退出码 134，payload sha256
  `a78b6498bd32288af902ed51c5c4238d9ba890f27a85a9e3fc94c50ad4710978`）。
  **根因**：`ClassReader.accept(new ClassVisitor(){}, 0)` 的 visitor 不返回 `MethodVisitor` 时 ASM 直接跳过
  `Code`，所以"ASM 全结构解析"从未进入方法体。**修法**：`core/src/remold/BytecodeCodeCheck.java` 在门禁里
  增加指令流校验（保留操作码 0xCA–0xFF、switch padding/目标表、`wide` 形态、分支目标、局部变量索引上界、
  异常表区间；栈映射仍交给 JVM 验证器），由 `RemoldAgent.definitionProblem` 在 ASM 结构检查之后调用。
  **回归**：本目录 `run.sh --strict` 由"2 条 KNOWN-DEFECT"变为 `REJECT=6 / FAIL=0`；`B01` 的生产路径现在
  `REJECT` 且进程存活、旧类可用，而**故意绕过门禁的对照仍然崩**（`bypass` 行）——这正是"是门禁在挡"的证据。
  单测：`tests/src/remold/BytecodeCodeCheckTest`（非法操作码拒绝 / 合法流与 switch·wide 放行 / 注入式反例），
  变异检查：关掉保留操作码范围判定 → 该用例转红（1/1 击杀）。
- **GAP-1**：`RuntimeVisibleAnnotations` 的 `element_value` tag 被改成 `0x00` 后，门禁放行、JVM 也接受
  （`C02-annotation-value-tag-tolerated`）；类的方法仍然可用，但 `Class.getAnnotations()` 抛
  `AnnotationFormatError`。ASM 的结构解析不进入注解值（visitor 不 visit 内容），**注释里"ASM 全结构"的
  边界应写成"结构可达部分"**。
- **GAP-2**：字段 `Signature` 字符串被破坏（`L`→`[`）后同样被放行并被 JVM 接受
  （`C07-bad-signature-string`），`getGenericType()` 抛 `GenericSignatureFormatError`。`Signature` 对 ASM 是
  不透明字符串，JVM 也不校验。
  这两条不是"崩机"级缺陷（不影响方法执行），但属于"畸形元数据静默入库"，已作为 `REPORT-GAP` 记在 corpus 里。

## 8. 边界（哪些判定在本形态下不可得）

1. **资源耗尽只覆盖"声明尺寸撒谎"**：真正的 4GB 属性 / 6.5 万方法类会先把探针 JVM 自己打死，与"Remold
   是否安全"无关。因此 D 类只证明"门禁在 O(1) 内按声明尺寸拒绝"，不证明"任意规模都不会 OOM"。
2. **真正的包格式（jar/zip）异常未覆盖**：Remold 的入口门禁只接收 `ClassDefinition`，没有"包摘要/清单"产品面；
   F05 的摘要不匹配是**探针 ingest 层**的拒绝（谁提供了清单谁负责校验），不是产品行为，已在表中按
   `expectSource=ingest` 区分。
3. **语义层（E）在标准 JVM 上全部由 JVM 拒绝**（`VerifyError` / `ClassFormatError`），产品侧布局门在增强
   重定义上是否给同类输入更早的拒绝不在本批次范围（批次 C/D 的域）。
4. **JVM 级拒绝会污染类**：`expectSource=jvm` 的条目在被拒后产品会打 `VM-REDEFINE-POISON` 并拒绝再次热更
   （需要重启客户端）。这是既有设计，因此这类条目**不要求**"拒绝后立刻换入合法版本"，只要求旧版本仍可用；
   `expectSource=gate/ingest` 的条目才要求重试成功。
5. **确定性**：每个条目默认跑 2 次，比较 `verdict` 与业务值；`--only`/`--once` 用于迭代，正式验收用默认 2 次。
   corpus 固定 `seed=20261129`（F 组的顺序反转在生成期即固定，运行期无随机）。

## 9. 证据链

- JUnit 侧：`./gradlew :tests:test --tests 'remold.adversarial.*'`（纯 JVM；manifest/sha256/六类覆盖/门禁对账）。
- 子进程侧：`bash tests/adversarial/reject/run.sh`（业务终局 + 残留 + JBR 崩机回归）。
- 两者读同一份 `corpus/`，`run.sh` 每次启动都会 `CorpusGenerator --verify` 校验 corpus 摘要，夹具漂移会被拦下。
