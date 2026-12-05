# PLUGIN-X01-R1 · K1：JBR 17 加载来源验证（六场景矩阵 + stamp 判定九行 + 产物身份）

> **第一读数（本批的第一个判定，不是附注）**：本机**没有 JBR 17**（§1 全盘枚举），且 JetBrains 下载通道
> `curl -sIL` 返回 **HTTP 403**（§2）⇒ **JBR 17 部分「环境阻塞 ⇒ INCONCLUSIVE」**。下文 §3/§4 中跑在
> 21.0.8 / 21.0.11 / 25.0.4.1 上的读数**都不是 JBR 17 的结论**，不得转写为「JBR 17 通过」（§6 逐条列出）。
>
> **文档类型**：实测记录（只登记读数与证据；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批只改 `tests/adversarial/plugin-stamp/` 与 `docs/adversarial/`：新增 `matrix.sh`、`src/LoaderMatrixProbe.java`、
> `src/SystemLoaderFixture.java`，`src/PluginStampProbe.java` 只追加一个 `judgePlugin` 入口。产品代码、判定逻辑
> （`tests/src/AgentFreshness.java`）、workflow、mutation 预期均未改动。

## 1. 环境矩阵（每个候选的身份读数，不是结论）

枚举命令：`find / -maxdepth 6 -name release -path '*jbr*'`、`ls /opt/idea`、`ls ~/.gradle/jdks`（不存在）、
`ls /home/ubuntu/.jdks`；每个候选真跑 `bin/java -version` 并读 `release` 字段。

| 路径 | `java -version` 首行（原文） | `IMPLEMENTOR` | `IMPLEMENTOR_VERSION` | `JAVA_VERSION` | `OS_ARCH` | JetBrains？ | 能否跑本矩阵 |
|:--|:--|:--|:--|:--|:--|:--|:--|
| `/opt/idea/jbr` | `openjdk version "21.0.8" 2025-07-15` | `JetBrains s.r.o.` | `JBR-21.0.8+9-1163.69-jcef` | `21.0.8` | `aarch64` | 是 | **是**（SDK，有 `javac`） |
| `/home/ubuntu/deopt-study/jbr/ext` | `openjdk version "21.0.11" 2026-04-21` | `JetBrains s.r.o.` | `JBR-21.0.11+10-1163.125-nomod` | `21.0.11` | `aarch64` | 是 | **是** |
| `/home/ubuntu/deopt-study/jbr/ext25` | `openjdk version "25.0.4.1" 2026-08-18` | `JetBrains s.r.o.` | `JBR-25.0.4.1+1-635.79-nomod` | `25.0.4.1` | `aarch64` | 是 | **是** |
| `/opt/jetbrains-toolbox/bin/jre` | `openjdk version "25.0.4.1" 2026-08-18` | （`release` 无该字段） | （VM 行为 `JBR-25.0.4.1+1-635.79-lb`） | `25.0.4.1` | （无该字段） | 是（`-lb` 构建） | **否**：`bin/` 只有 `java`/`jcmd`/`jstack`（无 `javac`），`MODULES` 无 `java.instrument` |
| `/home/ubuntu/android-jbr-research/dl/jre21` | 不可执行（`cannot execute: required file not found`） | `N/A` | （无） | `21.0.1` | `aarch64` | 否（`IMPLEMENTOR=N/A`） | 否（坏安装，且不是 JBR 品牌） |
| **JBR 17** | **不存在** | — | — | — | — | — | **否**（§2） |

`java -version` 其余两行原文（三台可跑运行时）：

- `/opt/idea/jbr`：`OpenJDK Runtime Environment JBR-21.0.8+9-1163.69-jcef (build 21.0.8+9-b1163.69)` /
  `OpenJDK 64-Bit Server VM JBR-21.0.8+9-1163.69-jcef (build 21.0.8+9-b1163.69, mixed mode, sharing)`
- `deopt-study/jbr/ext`：`JBR-21.0.11+10-1163.125-nomod (build 21.0.11+10-b1163.125)` / 同上格式
- `deopt-study/jbr/ext25`：`JBR-25.0.4.1+1-635.79-nomod (build 25.0.4.1+1-b635.79)` / 同上格式

`/home/ubuntu/.jdks` 下只有 Temurin/MS 构建（`temurin-8/11/17/21.0.13/25.0.5`、`ms-25.0.4.1`）：**厂商不同，
不构成 JBR 17**，本批未用它们充当 JBR。

## 2. JBR 17 可用性结论：**环境阻塞，未验证**

四条独立证据（都是可复跑的读数，不是推断）：

1. **磁盘上没有 JBR 17**：`find / -maxdepth 7 \( -name 'jbr*17*' -o -name '*jbr-17*' -o -name 'jbrsdk*17*' \)` 无输出；
   `release` 里 `IMPLEMENTOR_VERSION` 以 `JBR-17` 开头的目录为 0（§1 五个候选全在表内）。
2. **下载通道被拦**：
   - `curl -sIL https://cache-redirector.jetbrains.com/intellij-jbr/jbr-17.0.12-linux-x64-b1087.16.tar.gz`
     → `http_code=403`（重定向到 `https://d2xrhe97vsfxuc.cloudfront.net/jbr-17.0.12-linux-x64-b1087.16.tar.gz`）
   - `curl -sIL …/jbrsdk-17.0.12-linux-aarch64-b1087.16.tar.gz` → `http_code=403`（本机 `OS_ARCH=aarch64`，故补测该命名）
3. **本机没有离线包**：上述 `find` 同时匹配 `*jbr*17*.tar.gz`，无命中。
4. **CI 里的 JBR 17 走的是 GitHub runner 通道，不是本机通道**（只读，未改动）：
   `.github/workflows/adversarial-full.yml:166-171` 用 `actions/setup-java@v6` + `distribution: jetbrains` +
   `java-version: '17'`，`id: jbr17`，并在 `:236-244` 以 `JBR17_HOME` 喂给运行时矩阵脚本；
   `.github/workflows/ci.yml:156-187` 的 `matrix.jbr: ['17','21','25']` 同样由 setup-java 提供。

**硬门（脚本层的可执行证据）**：`RUNTIME=17 bash tests/adversarial/plugin-stamp/matrix.sh` 原文输出

```
INCONCLUSIVE: requested runtime 17 is not installed
runtime.requested=17
runtime.candidates.tried= /opt/idea/jbr17 /home/ubuntu/deopt-study/jbr/ext17 /home/ubuntu/deopt-study/jbr17
runtime.note=no fallback: another runtime's readings are not this runtime's readings
```

退出码 **4**，且**一个场景都没有跑**——矩阵不会回退到 21/25 再冠以 17 的名字。

## 3. 六场景读数（JBR 21.0.8 / 21.0.11 / 25.0.4.1 —— **不得当作 JBR 17 结论**）

每场景**独立 JVM**；夹具两个变体同名同成员结构、内容不同（`source()`/`marker()` 相同描述符）：

| 变体 | 交付形态 | `remold/mixin/MixinHotSwap.class` sha256 | 行为 `source()` |
|:--|:--|:--|:--|
| A | 目录 `<tmp>/fx/a` | `5e0c4ba7b46f9bc7…`（完整值见 §3.4） | `dir` |
| B | JAR `<tmp>/fx/fx-b.jar` | `3ebeca5d5c32bf41…` | `jar` |

七项读数 = ①`ClassLoader` ②`CodeSource` ③类自身 resource URL ④生产定位器 `resolvePluginOrigin()`
⑤由④解析出的容器重算的条目 sha256 ⑥JVM 自己写的 `-Xlog:class+load` 来源 ⑦加载字节编译进去的行为。

### 3.1 JBR 21.0.8（`/opt/idea/jbr`，`JBR-21.0.8+9-1163.69-jcef`）

| 场景 | 启动形状 | ① loader | ②③④⑥ 四栏 | ⑤ 条目 sha256 | ⑦ 行为 | 判定 |
|:--|:--|:--|:--|:--|:--|:--|
| D1 目录在前、JAR 在后 | `-cp <tmp>/fx/a:<tmp>/fx/fx-b.jar` | `app`（AppClassLoader） | 四栏逐字相同 = `<tmp>/fx/a` | `5e0c4ba7…`（= A） | `dir` | PASS |
| D2 JAR 在前、目录在后 | `-cp <tmp>/fx/fx-b.jar:<tmp>/fx/a` | `app` | 四栏相同 = `<tmp>/fx/fx-b.jar` | `3ebeca5d…`（= B） | `jar` | PASS |
| D3 两者共存且内容不同（生产追加路径） | `-cp <tmp>/fx/a` + `-javaagent:remold-agent.jar -Dremold.plugin.jars=<tmp>/fx/fx-b.jar` | `app` | 四栏相同 = `<tmp>/fx/a` | `5e0c4ba7…`（= A） | `dir` | PASS |
| D4 仅目录 | `-cp <tmp>/fx/a` | `app` | 四栏相同 = `<tmp>/fx/a` | `5e0c4ba7…` | `dir` | PASS |
| D5 仅 JAR | `-cp <tmp>/fx/fx-b.jar` | `app` | 四栏相同 = `<tmp>/fx/fx-b.jar` | `3ebeca5d…` | `jar` | PASS |
| D6a `stamp.form=dir` 干净副本 | `-cp <tmp>/dir-clean`（真产物副本） | `app` | 四栏相同 = `<tmp>/dir-clean` | `85579cc0…`（真产物锚类） | `<thrown:NoClassDefFoundError>`（真类初始化牵入 Mixin，故行为列不适用） | PASS |
| D6b `stamp.form=dir` + 真资源文件 | `-cp <tmp>/dir-res` | `app` | 四栏相同 = `<tmp>/dir-res` | `85579cc0…` | 同上 | PASS |

`D1`/`D2` 只交换两个 `-cp` 条目的顺序：赢家随之翻转（`<tmp>/fx/a` ↔ `<tmp>/fx/fx-b.jar`），且 sha 与行为同时翻转
（`5e0c4ba7…`/`dir` ↔ `3ebeca5d…`/`jar`）⇒ 顺序本身决定赢家，不是「目录形态天生优先」。`D3` 走生产路径
（agent 把插件 JAR 追加到系统加载器），追加的那份（B）**没有**出现在任何一栏。

### 3.2 JBR 21.0.11（`deopt-study/jbr/ext`）与 3.3 JBR 25.0.4.1（`deopt-study/jbr/ext25`）

两次独立运行（各 21 行）与 §3.1 **逐字相同**（仅临时目录名不同）：D1/D3/D4 → `<tmp>/fx/a` + `5e0c4ba7…` + `dir`；
D2/D5 → `<tmp>/fx/fx-b.jar` + `3ebeca5d…` + `jar`；D6a/D6b → 各自的 dir 副本 + `85579cc0…`。三次运行的结论行：

```
JBR-21.0.8+9-1163.69-jcef    rows=21 red=0 inconclusive=0  K1-MATRIX-OK
JBR-21.0.11+10-1163.125-nomod rows=21 red=0 inconclusive=0  K1-MATRIX-OK
JBR-25.0.4.1+1-635.79-nomod   rows=21 red=0 inconclusive=0  K1-MATRIX-OK
```

### 3.4 D6：`stamp.form=dir` 与普通资源共存（本批被重点审查的一条）

**构造**（不是空目录）：把 `plugin-mixin/build/classes/java/main` 整目录复制一份，往里**真的写一个资源文件**
`META-INF/extra-resource.txt`（内容 `k1 D6 extra resource`），一个 `.class` 都不动；另一份复制品作为对照不加。

| 读数 | 值 |
|:--|:--|
| `.class` 文件数（对照 / 加资源） | `24` / `24`（无 class 被触碰） |
| stamp 声明的 `stamp.product.entries.sha256` | `cf434e22a4cee4925c2e6e7f9e56c35a9181cee86e3cf57b3096a0b9a4bbdec4` |
| 独立重算（对照副本） | `cf434e22…bbdec4`（== 声明值） |
| 独立重算（加资源副本） | `55a8012b55ff18d44c6ce6e52616b781d9bc0181f80f3d39f957d7bc7533f9b2`（≠ 声明值） |
| 判定（对照副本） | `FRESH` |
| 判定（加资源副本） | `STALE` |
| 锚类条目 sha256（两份都未变） | `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` |

**读法**：只增加一个 `.txt`、class 集合逐字节不变，摘要仍然改变 ⇒ `entries` 摘要**覆盖资源文件**，不是只覆盖
`.class`。判定在新旧两种情形下都正确（干净 `FRESH`、加资源 `STALE`）。独立重算用的是与构建侧同一套规范形式
（`path NUL contentSha LF`，按路径排序，排除 `META-INF/remold-build-stamp` 与 `META-INF/MANIFEST.MF`，与
`plugin-mixin/build.gradle` 的 `stampEntriesDigest` / `verifyPluginStamp` 的排除集一致）；构建侧
`./gradlew :plugin-mixin:verifyPluginStamp` 在同一轮 **exit 0**。

## 4. stamp 判定九行（Oracle 列必填，row0 先行）

每行的 Oracle 都是**字节 / 条目列举 / 单条目 sha256 / URL 字符串 / stamp 文本**，从不调用判定器本身。
`row0` 是门自身的对照且**刻意放在第一行**：门若连本工作区的干净产物都拒，那是门的缺陷，不是老产物的发现。

| 行 | 场景 | 判定 | 独立 Oracle 读数 | 结果 |
|:--|:--|:--|:--|:--|
| **row0** | 干净产物先行（agent jar / plugin jar / plugin dir） | `FRESH` / `FRESH` / `FRESH` | 三份 stamp 均在；`stamp.product.id=agent`、`plugin-mixin`；无 `stamp.built.at` | PASS |
| row1 | 内容目录形态 PASS | `FRESH` | `stamp.form=dir`；独立重算 entries 摘要 == 声明值 `cf434e22…` | PASS |
| row2 | JAR 形态 PASS | `FRESH` | `stamp.form=jar`；独立重算 entries 摘要 == 声明值 `cf434e22…`（与 dir 同值） | PASS |
| row3a | 顺序改变：目录在前 | `FRESH` | `-Xlog:class+load` 与 `CodeSource` 均指 `<root>/plugin-mixin/build/classes/java/main` | PASS |
| row3b | 顺序改变：JAR 在前 | `FRESH` | 两处均指 `<root>/plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar` | PASS |
| row3c | 顺序改变 + **未加载的那份**被篡改 | `FRESH` | 加载容器仍是目录；被篡改 JAR 的 `MixinReWeaver` 条目 sha 已 ≠ 声明值 | PASS |
| row4 | **实际加载产物**被替换 | `STALE` | 加载字节 sha `5e0c4ba7…`（声明 `pre=85579cc0…`），行为读数 `dir` 证明替换后的字节真被加载 | PASS |
| row5 | stamp 缺失 | `INCONCLUSIVE` | 容器内无 `META-INF/remold-build-stamp`（条目列举命中 0 次） | PASS |
| row6 | **非锚类** `MixinReWeaver.class` 被替换 | `STALE` | 该条目 sha `9a4bce5f…` ≠ 声明 `67084aa0…`；锚类条目 sha **未变** | PASS |
| row7 | 条目新增 / 删除 | `STALE` / `STALE` | 文件数 `25 → 26`（加 `META-INF/k1-added.txt`）/ `25 → 24`（删 `MixinReWeaver.class`） | PASS |
| row8 | `CodeSource` 与 resource URL 冲突 | `INCONCLUSIVE` | 定位器原文：`two containers: code-source=<…>/classes/java/main resource=<…>/remold-plugin-mixin-0.2.8.jar` | PASS |
| row9 | 来源无法唯一确认 | `INCONCLUSIVE` | 定位器原文：`neither the CodeSource nor the class resource names a container` | PASS |

- row3 的三行合起来才是「按真实加载来源重新判定」：顺序翻转后判定跟着**实际加载的容器**走；把**没被加载**的那份
  改坏，判定不动（`FRESH`）——说明判定不是「随便挑一个产物看」。
- row4 的 `STALE` 有双重证据：判定 `STALE`，且同一次运行里行为读数是 `dir`（被替换成夹具变体 A 的字节），
  证明「被替换的字节」正是 JVM 真正定义的字节。
- row6 特意选**非锚类**：只改 `MixinReWeaver`、锚类逐字节不变，判定仍 `STALE` ⇒ 门不是只查锚类。
- row8/row9 的输入由 `SystemLoaderFixture`（`-Djava.system.class.loader=…`）构造：它**是**定义锚类的加载器，
  并同时定义判定库本身（否则判定库会去内置 app loader 里找锚类并报 `ClassNotFoundException`，那是工具自身
  的假象）。夹具只构造输入，判定仍由生产 `resolvePluginOrigin()` 给出——没有第二份定位实现。

## 5. 产物身份读数（同一轮重建）

| 读数 | agent | plugin-mixin |
|:--|:--|:--|
| 产物 | `core/build/libs/remold-agent.jar` sha256 `ed21296facac3850…` | `plugin-mixin/build/libs/remold-plugin-mixin-0.2.8.jar` sha256 `ecdaecc67720f84e…` |
| `stamp.product.id` | `agent` | `plugin-mixin` |
| `stamp.form` | `jar` | `jar`（jar 内）/ `dir`（classes 目录内，两份同摘要） |
| `stamp.classes.count` | `2` | `24`（== 目录内 `.class` 实际数 24） |
| `stamp.product.entries.sha256` | （该产物无此字段） | `cf434e22…bbdec4`，独立重算在 jar 与 dir 两种形态下**都等于声明值** |
| `stamp.built.at` | **缺席**（声明与产物均无该行） | **缺席** |
| `stamp.git.sha` / `dirty` | `ae3f79c73306…` / `false` | `ae3f79c73306…` / `false` |
| 锚类条目 sha256 | — | 声明 `pre` = 重算 = 实际加载 = `85579cc08709f7f2afd55067a537d42d1974258c113b98c0fdad80c0a737214c` |

两个 product id 互不相同、`built.at` 均缺席；`artifact.class.entry.sha256`（由定位到的容器重算）与 stamp 声明的
`pre` 一致（§4 row4 与 §3.4 都复现了该值）。本轮 `./gradlew :core:shadowJar :plugin-mixin:jar` 与
`./gradlew :plugin-mixin:verifyPluginStamp` 均 exit 0；`bash tests/adversarial/plugin-stamp/run.sh` exit 0
（`rows=14 red=0`，`PLUGIN-STAMP-OK`）；`bash tests/adversarial/mixin-capture/run.sh` exit 0
（`MIXIN-CAPTURE OK`，三行 `green/GREEN/OK(matched)`）。

## 6. 结论分级

**A. 在 JBR 21.0.8 / 21.0.11 / 25.0.4.1 上已验证（三次独立运行，各 21 行、`red=0 inconclusive=0`）**

1. 六场景里每个场景的七项读数**同源**：`ClassLoader`、`CodeSource`、resource URL、生产定位器、
   条目 sha256、`-Xlog:class+load` 来源、行为——没有出现「某一项指向另一个容器」的情形。
2. 加载赢家由**位置**决定：`-cp` 顺序翻转即翻转（D1↔D2）；生产追加路径下追加的 JAR 不抢（D3）。
3. `stamp.form=dir` 的 entries 摘要**覆盖资源文件**（D6，只加一个 `.txt` 就使摘要改变），判定随之 `STALE`；
   干净副本 `FRESH`。
4. 九行判定矩阵（含 row0 干净产物先行）在三个运行时上全部与其独立 Oracle 一致，包括非锚类替换、条目增删、
   实际加载产物被替换、来源冲突与来源不可命名。

**B. JBR 17：未验证（环境阻塞，§2）**

5. 本机无 JBR 17；下载通道 403；无离线包 ⇒ **本批没有取得任何 JBR 17 读数**，且 `RUNTIME=17` 是硬门（exit 4）。

**C. 明确「不得当作 JBR 17 结论」的条目**

6. §3.1/§3.2/§3.3 的**全部**场景读数（含 D1～D6b 与七项读数）——它们是 21/25 的读数。
7. §4 的九行判定（含 row0）——同上，均为 21/25 上的判定结果。
8. §5 的产物身份读数——产物由 JBR 21 编译/打包，与运行版本无关，但仍不是「JBR 17 上验证过」的证据。
9. 「21/25 上通过」不能外推为「17 上通过」：`Lookup.defineHiddenClass`/`NESTMATE` 等路径在两代之间的差异会
   藏在「看起来通过」里；本批**没有**在 17 上跑过这些路径。

**D. 其它未验证项**

10. `/opt/jetbrains-toolbox/bin/jre`（`JBR-25.0.4.1+1-635.79-lb`）**跑不了本矩阵**：无 `javac`、`MODULES` 无
    `java.instrument`（D3 需要 agent）——记为不可用，不是「通过」。
11. 真宿主（Fabric / NeoForge / Sponge）不在本批范围，未测；本批全部读数都在系统类加载器上取得。

## 7. 复现命令与环境变量

```bash
export GRADLE_USER_HOME=/home/ubuntu/.gradle            # 全局 Gradle home（仓库内无 repo-local home）
cd /home/ubuntu/remold/.battle/worktrees/20261205063921-e595/k1

./gradlew :core:shadowJar :plugin-mixin:jar --console=plain -q     # 产物（矩阵要求两者都存在）
./gradlew :plugin-mixin:verifyPluginStamp --console=plain -q       # 构建侧重算并比对（§3.4/§5）

bash tests/adversarial/plugin-stamp/matrix.sh                      # 默认 /opt/idea/jbr（JBR 21.0.8）
JBR=/home/ubuntu/deopt-study/jbr/ext  bash tests/adversarial/plugin-stamp/matrix.sh   # JBR 21.0.11
JBR=/home/ubuntu/deopt-study/jbr/ext25 bash tests/adversarial/plugin-stamp/matrix.sh  # JBR 25.0.4.1
RUNTIME=17 bash tests/adversarial/plugin-stamp/matrix.sh           # 硬门：INCONCLUSIVE + exit 4（§2）

bash tests/adversarial/plugin-stamp/run.sh                         # 既有载体，rows=14 red=0
bash tests/adversarial/mixin-capture/run.sh                        # 双检，MIXIN-CAPTURE OK
```

环境变量：`RUNTIME=17|21|25`（按大版本解析，未安装即 exit 4，不回退）、`JBR=<path>`（显式路径，必须是 JetBrains
运行时，版本冲突同样 exit 4）、`JBR17_HOME`/`JBR21_HOME`/`JBR25_HOME`（自定义候选，先于内置候选尝试）、
`K1_KEEP=1`（保留临时目录与 `results/logs`）、`JAR_TOOL=<path>`（打包夹具用的 `jar`，缺省在 Temurin 17 与
`PATH` 中查找，再退到 `python3 zipfile`）、`--strict`（把 INCONCLUSIVE 行也算作失败）。

退出码：`0` 全部行与 Oracle 一致；`1` 有行与 Oracle 不一致（或 `--strict` 且有 INCONCLUSIVE）；`3` 载体跑不起来
（无产物 / 无 `javac` / 探针编译失败）；`4` 请求的运行时不存在。
