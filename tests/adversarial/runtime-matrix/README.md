# T12 运行时矩阵（战役 battle-20261129154453-fa8d · 批次 O）

> 载体：`tests/adversarial/runtime-matrix/`。每条 acceptance 一个命令：
>
> ```bash
> JBR_HOME=/opt/idea/jbr bash tests/adversarial/runtime-matrix/run.sh
> JBR25_HOME=/home/ubuntu/deopt-study/jbr/ext25 bash tests/adversarial/runtime-matrix/run.sh
> JBR17_HOME=… JDK17_HOME=… JDK11_HOME=… bash tests/adversarial/runtime-matrix/run.sh   # 可选列
> ```
>
> 退出码：所有行都是 `applied|rejected` → 0；出现 `corrupt`（声称生效但业务终局不对）或 `crash`/`no-verdict` → 2。

## 1. 判什么

同一套夹具、同一串场景、**同一组业务终局断言**，在不同运行时上各跑一遍，产出「运行时 × 场景」判定表：

- **每个场景一个独立 JVM**：`Instrumentation.redefineClasses` 的失败/结构变更在会话内不可逆，同 JVM 两次尝试不独立。
- **判定只认业务终局**（C5）：值（`value()/counter()/ticket`）、引用同一性（`values()[i]==Color.RED`、实例不换对象）、
  行为（调用返回业务值 / 抛出的链接错误类型）、反序列化/常量内联读回。日志、计数器、`redefineClasses` 返回与否都不单独作通过依据。
- **版本差异只作为读数**（Lead 口径）：不同运行时给出的 `applied` / `rejected:<错误类型>` 都写进表；**不因版本差异改判**。
  只有「声称生效而业务终局不对」= `corrupt`，以及「进程死掉/无判定」= `crash`，才让载体变红；崩溃与 VM 级拒绝单列，不与 PASS 混算。

## 2. 形态

```
runtime-matrix/
├── build.sh                 # 用 JDK11 javac --release 11 编译夹具与探针，打包 premain agent（无 Gradle 任务）
├── run.sh                   # 发现运行时 → 每（运行时×场景）一个 JVM → 判定表 + 分歧行 + 覆盖表 + 退出码
├── src/matrix/RawAgent.java # premain，只发布 Instrumentation
├── src/matrix/RawProbe.java # 场景序列 + 业务终局断言 + ROW 行输出
└── fixtures/
    ├── v1/…                 # 基线：Host（field/method/static/lambda/enum 面）+ Base/OtherBase + Uses（常量内联调用方）
    ├── v2body … v12sigchange# 逐场景变体（只改一处形态）
    ├── enumv1/enumv2        # 枚举常量集合变化
    └── apiv1/apiv2          # 接口加方法 + 老实现
```

关键形态约束：

1. **夹具与探针都用 `--release 11`（major 55）**：同一份 class 文件要能在 JDK 11~25 全矩阵加载；
   `build.sh` 会打印实测 major 供核对（当前 55）。
2. **探针在默认包 + 自带 premain agent**：本载体只测运行时能力，不加载 Remold agent；One JVM per scenario。
3. **判据写在探针里，表生成在 shell 里**：探针只输出 `ROW runtime=… scenario=… verdict=applied|rejected|corrupt error=<类型> facts=<k:v,…>`，
   shell 负责成表、交叉比较、退出码。崩溃由 shell 通过「无 ROW 行 / hs_err / 退出码」识别。

## 3. 场景（15 个 + JIT 维度）

| 场景 | 变形 | 业务终局断言（不随运行时改） |
|:--|:--|:--|
| `body` | 方法体 1→2、`label()` 改写 | 生效 → `value=2,label=pos`；拒绝 → `value=1` |
| `add-field` | 新增实例字段 `added=21` + 访问器 | 生效 → 老实例 `added=0`（无初始值重放）、`counter=7`；拒绝 → 方法不存在 |
| `field-type` | `counter` int→long | 生效 → `counter∈{0,7}`（0=新槽默认、7=迁移）；拒绝 → `counter=7` |
| `del-method` | 删 `counter()` | 生效 → 老调用点必失败（类型是读数）+ `value=1`；拒绝 → `counter=7` |
| `del-field` | 删 `tag` 字段与访问器 | 生效 → `tag()` 不可用；拒绝 → `tag=v1` |
| `static-field` | 新增 `static int addedHits=5` | 生效 → `addedHits=0`（`<clinit>` 不重跑） |
| `static-final` | `static final int LIMIT` 10→20 | 生效 → `limit()=20`，但 V1 编译期已内联的 `Uses.limit()` 仍为 10（读数） |
| `enum-const` | 枚举加 `GREEN` | 生效 → `values().length` 不变、`valueOf(GREEN)` 抛 `IllegalArgumentException`（`<clinit>`/`$VALUES` 不重建） |
| `superclass` | 父类 `Base`→`OtherBase` | 拒绝 → `base()` 仍为 1 |
| `iface-method` | 接口加抽象方法 | 生效 → 老实现的 `extra()` 抛 `AbstractMethodError`、`value=1` |
| `signature` | 新增泛型字段（Signature 属性） | 生效 → 访问器 NPE 或 0（老实例字段无初值），不得返回错误非零值 |
| `lambda` | lambda 体 `hits++`→`hits+=2` | 生效 → 调用后 `hitsDelta∈{1,2}`（2=新体、1=旧 CallSite），读数 |
| `noop` | 提交与当前完全相同的字节 | 生效或拒绝都行 → `value=1,counter=7` |
| `major-old` | 把 major 改成 45（夹带 50+ 属性 → 非法） | 拒绝 → `value=1,counter=7`，错误类型是读数 |
| `major-future` | major 改成 70 | 拒绝 → `value=1,counter=7`，错误类型是读数 |

**JIT 维度（缺口 #12）**：`body / add-field / static-final / lambda` 四个场景额外以 `-Xint`、`-Xcomp` 各跑一遍，
断言与默认模式完全相同（行名带 `-Xint`/`-Xcomp` 后缀），用来确认"判定不依赖分层编译"。

## 4. 实测矩阵（本机，JBR 21.0.8 + 两个非增强 JDK 对照）

| 场景 | jbr-21.0.8 | **jbr-25.0.4.1** | temurin-17.0.21.1 | temurin-11.0.33 |
|:--|:--|:--|:--|:--|
| body | applied（2） | applied（2） | applied（2） | applied（2） |
| add-field | applied（0） | applied（0） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| field-type | applied（0） | applied（0） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| del-method | applied（NPE，1） | applied（NPE，1） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| del-field | applied（不可用） | applied（不可用） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| static-field | applied（0） | applied（0） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| static-final | applied（同） | applied（同） | applied（同） | applied（同） |
| enum-const | applied（同） | applied（同） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| superclass | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| iface-method | applied（AME） | applied（AME） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| signature | applied（NPE） | applied（NPE） | rejected `UnsupportedOperationException` | rejected `UnsupportedOperationException` |
| lambda | applied（2） | applied（2） | applied（2） | applied（2） |
| noop | applied | applied | applied | applied |
| major-old | rejected **`InternalError`** | **CRASH**（SIGSEGV，见 §5.9） | rejected `ClassFormatError` | rejected `ClassFormatError` |
| major-future | rejected **`InternalError`** | **CRASH**（SIGSEGV，见 §5.9） | rejected `UnsupportedClassVersionError` | rejected `UnsupportedClassVersionError` |

JIT 维度：3 个运行时 × 2 种模式 × 4 场景共 24 行，判定与 facts 与默认模式**完全一致**（见 `build/logs/matrix.tsv` 的 `*-Xint`/`*-Xcomp` 行）。
JBR 25 的 15 个场景中 13 行与 JBR 21 完全一致（含全部业务终局 facts），1 行同为 `UnsupportedOperationException`，2 行畸形输入行崩溃（§5.9）。

## 5. 读数（已观测，同机同序列）

1. **JVM 层没有初始值重放**：新增实例字段在老实例上是类型默认值（`added=0`）；新增静态字段 `<clinit>` 不重跑（`addedHits=0`）；
   枚举新增常量后 `values()` 仍是旧的两个且 `valueOf(GREEN)` 抛 `IllegalArgumentException`。这三条是产品 InitFix / 布局门存在的直接原因，
   也是"为什么不能只靠 `redefineClasses`"的对照基线。
2. **字段描述符变更**（int→long）在 JBR 上放行，老实例读到的是**新槽默认值 0**（不是旧值迁移）；非增强 JDK 直接拒绝该结构变更。
3. **删成员后的旧调用路径**：JBR 上重定义成功，但重定义前已解析的 `Method` 句柄调用时抛 **`NullPointerException`**（不是 JVMS 预期的
   `NoSuchMethodError`）；非增强 JDK 干脆拒绝结构变更。该差异只登记为读数，但它说明"按异常类型区分'合法回退'与'真的删了'"
   在 JBR 上不可靠——产品侧必须自己判读者/扫描，这与批次 D 的旧调用路径结论互相印证。
4. **接口加方法**：JBR 放行后老实现调用新方法抛 `AbstractMethodError`（符合 JVMS 5.4.6）；非增强 JDK 拒绝该变更。
5. **常量内联**：`Host.limit()` 重定义后返回 20，但 V1 编译期已内联的 `Uses.limit()` 仍返回 10 —— 重定义不修复内联点。
6. **class-file major 错误的类型不对齐**：JBR 把 legacy(45) 与 future(70) 两种非法 major 都包成 `InternalError`；
   标准 JDK 分别给 `ClassFormatError` / `UnsupportedClassVersionError`。这解释了产品为什么把 major 校验前移到入口门禁（C1），
   也是"不要把 InternalError 当作可归因信号"的直接依据。
7. **`-Xint`/`-Xcomp` 不改判定**：四个场景在两种执行模式下判定与业务终局与默认模式一致（含 lambda 新体可达）。
8. **产物/探针的 class 文件版本（实测，非推断）**。最初我把仓库根 `build.gradle` 的
   `sourceCompatibility = VERSION_21` 当成产物版本，结论（"产物 major 65、JBR 17 装不上"）是**错的**，已按一手测量更正：

   | 产物 | 路径 | 实测 major（`od -An -tu1 -j6 -N2` 等价读法） |
   |:--|:--|:--|
   | 已发布 agent JAR | `core/build/libs/remold-agent.jar`（主仓库） | 568 个 class 条目：**major 55 × 419，major 49 × 149**；`remold/RemoldAgent.class`=55、`remold/RedefineEntryGate.class`=55 → **无 major 65 条目** |
   | 本载体的夹具 | `build/fixtures/v1/probe/matrix/Host.class` | 55（Temurin 11 javac `--release 11`） |
   | 本载体的探针 | `build/probe/matrix/RawProbe.class` | 55（同上） |

   根 `build.gradle` 的 21 是**编译工具链**（`sourceCompatibility/targetCompatibility`），同时给注解处理器传了
   `-AtargetVersion=11`，产物落地是 major 55 —— 因此 **JBR 17 能加载该 JAR**，文档声明的 "JBR 17/21+" 下限与产物不冲突。
   `run.sh` 已改为**直接测量 JAR 里的 major 分布**（`PRODUCT agent-jar=… majors=…`）而不是解析构建文件；探针/夹具侧则固定
   `--release 11`（major 55），若换用更高版本 JDK 编译会打印实际 major，便于发现"探针产物版本抬高"这一类误用。

### 5.9 发现：JBR 25 在「class-file major 与内容不一致」的输入上 SIGSEGV（T12 读数 + 待接力的风险）

- 观测（本载体，raw `Instrumentation.redefineClasses`，每场景独立 JVM）：
  - `major-old`（把 major 改成 45、但文件仍带 50+ 才允许的属性）与 `major-future`（major=70）在 **JBR 25.0.4.1 上均 `exit=134` 崩溃**，
    hs_err：`build/logs/hs_jbr-25.0.4.1-major-old.log`、`build/logs/hs_jbr-25.0.4.1-major-future.log`；
  - 崩栈：`VM_EnhancedRedefineClasses::do_topological_class_sorting+0x178` ← `load_new_class_versions` ←
    `JvmtiEnv::RedefineClasses` ← `InstrumentationImpl.redefineClasses0`（与第一波风险 13 的签名一致）；
  - 同一输入在 **JBR 21.0.8 上是 `InternalError`（不崩）**，在 **Temurin 17/11 上是 `ClassFormatError` / `UnsupportedClassVersionError`**。
- 判定口径：`major-old`/`major-future` 属"故意畸形输入"行（`MALFORMED_SCENARIOS`），它们问的是"运行时对必须拒绝的字节做什么"，
  **VM 级拒绝或 VM 中止都是读数**，因此这几行以 `FINDING` 记入表中并单列计数，不与崩溃/失败混算；其余 13 个场景的崩溃仍判失败。
- 与产品的关系（**未在本载体实测，不得当结论**）：本载体走 raw 层，没有 Remold 入口门禁。批次 B 的 corpus 覆盖了 magic/常量池/属性长度等结构畸形，
  但**没有**覆盖"major 与属性版本不一致"这一形态；major=70 会被门禁的 `major ∈ [45, runtime+44]` 区间挡掉，
  而 major=45（属性却不合法）落在区间内，是否需要门禁追加版本一致性校验（或依赖 ASM 解析直接拒绝）应由批次 B/G 用 T10 corpus 复核。
  本行登记为交接输入：**FINDING-O1**。

## 6. 未覆盖与原因（如实登记，不静默跳过）

| 项 | 状态 | 原因 / 处置 |
|:--|:--|:--|
| **JBR 17** | 未覆盖 | 本机没有 JBR 17 发行包（`/opt/idea/jbr` 是 21.0.8，`deopt-study/jbr/ext` 是 21.0.11）。`JBR17_HOME` 支持但需真实 JBR 17；`run.sh` 会打印 `RUNTIME JBR17_HOME ABSENT` |
| **Trava/DCEVM JDK 11** | 未覆盖 | 本机只有 Temurin 11（无 DCEVM 补丁），`Unsafe.defineAnonymousClass` 路径无法运行；用 Temurin 11 列代替"非增强 JDK 11"读数 |
| **JBR 25** | 待跑（Lead 放行后） | 第二轮 acceptance：`JBR25_HOME=/home/ubuntu/deopt-study/jbr/ext25 bash run.sh`，与批次 K 的 soak 测速窗口错开 |
| **JBR 21.0.11（`ext`）** | 未跑 | 与 21.0.8 同族；按并发纪律未在测速窗口内跑，可用 `JBR17_HOME=/home/ubuntu/deopt-study/jbr/ext` 补列（注意它其实不是 17，行 id 会写实际版本） |
| **产品门禁列**（走 `RemoldAgent.applyRedefinitions`） | 未跑 | 需要启动带 `-javaagent` 的实机进程（agent JAR 已在主仓库存在且 major 55，可在 JBR 17/21/25 上加载）；本批次按 Lead 的并发纪律限定为"JVM 层矩阵"，产品决策矩阵由批次 G/H/J 的实测覆盖 |
| **JBR 25 的畸形输入崩溃面** | 已测出，未定位/未修 | `major-old`/`major-future` 两行在 JBR 25 上 SIGSEGV（§5.9），raw 层无门禁；产品门禁是否覆盖该形态未实测 → FINDING-O1 交批次 B/G |
| **JDK 8** | 未覆盖 | 产品运行时下限不含 8（产物 major 55），夹具也按 11 编译 |

## 7. 复现与排障

```bash
# 单个运行时（默认含 -Xint/-Xcomp 维度）
JBR_HOME=/opt/idea/jbr bash tests/adversarial/runtime-matrix/run.sh
# 只跑一个场景（build 已生成时）
/opt/idea/jbr/bin/java -XX:+AllowEnhancedClassRedefinition -javaagent:build/raw-agent.jar \
  -cp build/probe:build/fixtures/v1 matrix.RawProbe --runtime jbr-21.0.8 --scenario body --fixtures build/fixtures
```

- 运行时发现：`JBR_HOME`（必填）、`JBR25_HOME`、`JBR17_HOME`、`JDK17_HOME`、`JDK11_HOME`、`JDK25_HOME`；未提供或没有 `bin/java` 的会打成 `ABSENT` 行。
- 增强重定义能力检测：**不带** `-XX:+IgnoreUnrecognizedVMOptions` 试跑 `-XX:+AllowEnhancedClassRedefinition -version`，
  避免普通 JDK 误判成"支持增强模式"（该误判会在普通 JDK 上造成 30 个 no-verdict 假崩溃，已修）。
- 现场：`build/logs/<runtime>-<scenario>.log`（每场景原始输出）、`build/logs/matrix.tsv`（机器可读全表）、
  `build/logs/hs_<runtime>-<scenario>.log`（若有崩溃）、`build/logs/matrix.log`（表 + 分歧 + 覆盖汇总）。
- 环境变量：`MATRIX_JDK`（编译夹具/探针的 JDK，默认 Temurin 11）、`WATCHDOG`（默认 120 s/场景）。
- 并发纪律：本载体是短跑（15~23 个 JVM/运行时，单场景 < 1 s），但不要与全量 `:tests:test` 或 soak 测速窗口重叠跑。

## 8. 证据链

- 战役 `battle-20261129154453-fa8d` 批次 O；分支 `agent/batch-o-20261129154453-fa8d`。
- 验收 #1：`JBR_HOME=/opt/idea/jbr bash tests/adversarial/runtime-matrix/run.sh`（证据台账 label `accept-matrix-jbr21`）。
- 验收 #2：`JBR25_HOME=/home/ubuntu/deopt-study/jbr/ext25 bash …`（label `accept-matrix-jbr25`，等 Lead 放行）。
- 本文件只登记读数与判据；实现状态归口 [`docs/status.md`](../../../docs/status.md)，矩阵项归属
  [`docs/adversarial/00-coverage-map.md`](../../../docs/adversarial/00-coverage-map.md) 的 T12 行与
  [`docs/adversarial/02-gap-backlog.md`](../../../docs/adversarial/02-gap-backlog.md) #12/#13/#16。
