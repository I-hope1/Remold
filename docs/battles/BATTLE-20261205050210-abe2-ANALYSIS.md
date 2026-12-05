# 战报 · 战役 battle-20261205050210-abe2

> **文档类型**：审计记录（战役实证战报；全局实现状态以 [docs/status.md](../status.md) 为准）

> 生成时间 2026-12-05T05:10:10.613Z · 阶段 reported · 基线 feat/plugin-r1@632a2a0174ca · 证据 20 条（已作废 0）

## 1. 目标
PLUGIN-X01-R1：设计修订前的实骑批（不改生产实现/Gradle 生产配置/CI/mutation 预期）：①A1 对比「jar.doLast 重写 ZIP」与「生成 stamp 资源作为 Jar 输入 + 独立 verify」，重点证明 stamp 影响内容必须是 Gradle 明确输入（不能靠 doLast 在 UP-TO-DATE 时仍然执行），并对比条目名称/顺序/内容 SHA/时间/压缩元数据/签名；②A4 枚举 plugin-mixin 全部 class 与 resource、最终 JAR 全部条目、检查 compileOnly 依赖是否被误打包、给出生产类完整清单并判定 stampedClasses 范围（当前 24 个 class）与是否需要 entries manifest digest；③A5 在 JBR 17/21/25 上用内容不同的 classes/JAR 副本验证实际加载优先级（未装的版本保持未验证，不得改成“两个都接受”），A3 自定义 loader 最小夹具与真宿主分别记账；④A6 向后兼容七行判定表 + 解析器测试，产品 ID 缺失与 manifest 缺失不得合并，schema 不支持⇒INCONCLUSIVE。所有实验在 /tmp 副本上做，仓库内只提交报告。最终另起综述批修订设计文档。

## 2. 批次结果
| 批次 | 标题 | 耦合 | 状态 | 提交数 | 探针(通过/终态) | 红基线 | 变异(击杀/总) | 合流 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| R1A1 | A1 归档生成方式实验：jar.doLast 重写 ZIP vs 生成 stamp 资源 + 独立 verify（在 /tmp 副本上做，不改仓库构建） | low | merged | 1 | 2/2 | 0 | 0/0 | ✓ |
| R1A4 | A4 完整插件产物清点：全部 class/resource 条目、compileOnly 是否误打包、生产类清单、stampedClasses 范围与 entries manifest digest 必需性 | low | merged | 1 | 3/3 | 0 | 0/0 | ✓ |
| R1A5 | A5 + A3：JBR 17/21/25 的 classes-vs-JAR 加载优先级（不同内容副本）+ 自定义 loader 最小夹具，两者分开记账 | low | merged | 1 | 6/6 | 0 | 0/0 | ✓ |
| R1A6 | A6 向后兼容：七行解析判定表 + 解析器测试（产品 ID 缺失 ≠ manifest 缺失，schema 不支持 ⇒ INCONCLUSIVE） | low | merged | 1 | 3/3 | 0 | 0/0 | ✓ |

### 2.1 台账口径
- **终态探针**：`expect_exit=0` 的活跃探针，计入 `通过/终态` 分母；同一 batch+label 只有最后一条是终态。
- **红基线**：`expect_exit≠0`，只证明“期望失败确实发生”（TDD 红基线），单独计数，**不进终态分母**。
- **已作废**：`battle_invalidate` 排除；**SUPERSEDED**：被同 batch+label 的后续证据覆盖，均不计入终态。

### 2.2 结构变更摘要（git diff --numstat，客观事实）
| 批次 | 文件 | +/- | 标记 |
| --- | --- | --- | --- |
| R1A1 | docs/ci/plugin-r1-a1-archive.md | +125 / -0 |  |
| R1A4 | docs/ci/plugin-r1-a4-inventory.md | +189 / -0 |  |
| R1A5 | docs/ci/plugin-r1-a5-loader.md | +225 / -0 |  |
| R1A6 | docs/ci/plugin-r1-a6-compat.md | +114 / -0 |  |

## 3. 不变量证据矩阵
| 不变量 | 声明 | 覆盖证据 |
| --- | --- | --- |
| E1 | A1：两种归档方式的 up-to-date/cache/签名/条目元数据对比有读数；给出「生成资源 + 独立 verify」的可行实现设计与它与 doLast 重写的差异；证明 stamp 信息是否是 Gradle 明确输入 | 202612050509 |
| E2 | A4：插件 JAR 全部条目与全部 class 枚举完整；给出 compileOnly（api/core/mixin/asm）是否被误打包的结论；给出生产类清单与 stampedClasses 范围判定 | 202612050504, 202612050505, 202612050509 |
| E3 | A5/A3：实际定义来源可唯一确定；未安装/未运行的 JBR 版本明记为未验证；自定义 loader 夹具与真宿主结果分开记账 | 202612050509, 202612050509, 202612050509, 202612050509, 202612050509, 202612050510 |
| E4 | A6：七行判定表齐备且解析器测试真跑；missing product.id 与 missing manifest 分开判 | 202612050506, 202612050506, 202612050509 |

### 3.1 变异语义锚点（变异点 → 变红用例 → 不变量）
| 批次 | 变异点 | 变红用例 | 不变量 |
| --- | --- | --- | --- |
| - | 无有效击杀变异 | - | - |

## 4. 实证台账（压缩）
- [ev-20261205050450-d54b] probe 批次 R1A4 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205050502-587b] probe 批次 R1A4 · exit 0 · PASS · stdout 35dd8cfbc3f4
- [ev-20261205050626-c87c] probe 批次 R1A6 · exit 0 · PASS · stdout ace1889b16fa
- [ev-20261205050630-064f] probe 批次 R1A6 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205050906-41d6] probe 批次 R1A1 · exit 0 · PASS · stdout a2a6c64ac08e
- [ev-20261205050922-d658] probe 批次 R1A5 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205050927-371a] probe 批次 R1A5 · exit 0 · PASS · stdout f08f0b9d147f
- [ev-20261205050935-9cf3] probe 批次 R1A5 · exit 0 · PASS · stdout 1ac88eef79d9
- [mrg-20261205050936-ee42] merge 批次 R1A1 · OK · 6d005f4
- [mrg-20261205050937-98c8] merge 批次 R1A4 · OK · 57a660c
- [mrg-20261205050937-4310] merge 批次 R1A5 · OK · b6c7bb4
- [mrg-20261205050937-74d3] merge 批次 R1A6 · OK · 4662b1f
- [ev-20261205050937-38f1] probe 批次 R1A1 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205050937-b453] probe 批次 R1A4 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205050938-5395] probe 批次 R1A5 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205050938-d407] probe 批次 R1A6 · exit 0 · PASS · stdout e3b0c44298fc
- [ev-20261205050943-02fc] probe 批次 - · exit 0 · PASS · stdout 90601871eff8
- [ev-20261205050951-78e1] probe 批次 R1A5 · exit 1 · SUPERSEDED · stdout b61b9994bdb3 · SUPERSEDED（被 ev-20261205050957-6da7 覆盖）
- [ev-20261205050957-6da7] probe 批次 R1A5 · exit 0 · PASS · stdout 61a35b671dfc
- [ev-20261205051004-d9da] probe 批次 R1A5 · exit 0 · PASS · stdout 709b45f7f28b

## 5. 机械缺口与风险 (0)
- 无

## 5.1 已接受局限 / 挂账债务 (19)
- **A1 的判决点是读数钉死的，不是推测**：HEAD 从 `7310f0e8` 前进到 `e979c98a`（只变 Git SHA）时，方案 A 的 `jar` 报 **`UP-TO-DATE`** ⇒ `doLast` **不执行** ⇒ stamp 仍停在 `7310f0e8`，jar 与上一轮**逐字节相同**（`660e72f6d702`）。**这就是「门没跑、构建全绿」的原型**，评审的怀疑成立。方案 B 在同一工况下 `generatePluginStamp` 因 **git SHA 是显式 input** 而重跑，`jar` 重建，stamp = `e979c98a`（当次），`verifyPluginStamp` 实测 `match=true`。
- **A 的另一个发现支持否决**：`:plugin-mixin:jar` 在方案 A 下**根本不可缓存**（Gradle 原文 `Caching disabled for task ':plugin-mixin:jar' because: Not worth caching`），所以「jar FROM-CACHE 带回旧 stamp」这条路**构造不出来** —— A 的风险只走 UP-TO-DATE 通道，而已被上面证死。
- **A 重写 ZIP 会改归档元数据：28 条条目中 28 条被改写**（CRC / 压缩方式 / 未压缩大小 / extra 相同，但 **`date_time` 与 `flag_bits` 全变**，ZipOutputStream 重写后置了 data-descriptor 位）。条目名与顺序不变，stamp 追加在末尾。**评审担心的第一点有读数了。**
- **两方案都不幂等 —— 这是本批最该被记住的附带发现**：A 连续两次强制构建 `e6fd9208 → 9e82d34c`，B `042be2b6 → 3e98bad3`，**根因同为 stamp 里的 `stamp.built.at` 墙钟时间**。这同时解释了为什么 B 的 `jar`/`processResources` 每次都得重跑、进不了 cache。**⇒ 若要可复现或可缓存，`built.at` 必须移出 stamp**（或改成可声明的输入），这条要写进实施批的设计。
- **B 的接线有一条硬要求，缺了就红**：`sourceSets.main.resources.srcDir(stampDir)` **必须**配 `processResources.dependsOn(generatePluginStamp)`，否则 Gradle 9.7.1 直接以 **implicit-dependency** 失败（原文已引）。**这恰恰是它比 `doLast` 更可审计之处**：接线错了构建当场红，而不是像 `doLast` 那样静默漏掉。
- **A4：插件产物清点完整，24 个 class（16 顶层 + 8 内部/匿名），资源 0，JAR 28 条目**（24 class + `MANIFEST.MF` + 3 个目录条目）。**JAR 内每个 class 的 sha256 与 classes 目录逐条相同** ⇒ 打包期没有重写插件字节；`classes 目录 − JAR` 为空。
- **A4 的 compileOnly 泄漏检查：0 / 0 / 0**（`remold/` 除 `remold/mixin/*` 外 0 条、`org/spongewered/` 0 条、`org/objectweb/asm/` 0 条）。**一处如实交代**：首轮脚本在 remold 组报了 1 条命中，查证是**目录条目 `remold/` 本身**（size=0、CRC=0），排除目录条目后为 0 —— **这条「脚本自身假阳性」被留在文档里而不是悄悄改数**。
- **A4 的两项判定直接改变设计**：①`stampedClasses` **必须覆盖全部 24 个 class**，不是只 `MixinHotSwap`、也不是只顶层类 —— 内部类承载行为（`MixinBytecodeOverlay$ServiceHandler` 等），只覆盖关键类时「换掉 `MixinReWeaver` 而 `MixinHotSwap` 不变」仍判 FRESH ⇒ 不可接受；且清单**必须由产物自身枚举**，手写常量漏掉新增类正是这个洞的入口。②**需要 `product.entries` manifest digest**：它是唯一能覆盖「条目集合」的判据，能把上述场景变成 STALE，还顺带覆盖新增/删除条目；代价是每次构建多一次全量读取（本插件 28 条 / 0.14 MB），且**必须在 relocation 之后算**。
- **A5：三读数同源才算证明，本批做到了**。场景 D 在 **JBR 21.0.8 / 21.0.11 / 25.0.4.1** 上读数**同形**：`CodeSource` = `file:/tmp/r1a5/fx/a/`（目录 A）、resource URL 指向同一目录、加载字节 SHA `2ef652b9…`、行为返回 `dir`、JVM 自身 `-Xlog:class+load` 来源也是该目录 —— **五项全部指向变体 A**，而 `remold.plugin.jars` 指向的变体 B 的 SHA **没有出现在任何一栏**。
- **A5 的关键发现：赢家由「位置」决定，不是「目录天生优先」**。对照组：D2 证明「追加确实生效」（不是没加载到的假阴性）；**D3 证明 `appendToSystemClassLoaderSearch` 追加在搜索路径末端**（`-cp` 上已有的同名 JAR 仍然赢）；C1/C2 只交换顺序，结论**跟着顺序翻转** —— 说明 §3.1 的「目录赢」是位置效应。**这条直接改进设计里的定位语义**：不能假设 `remold.plugin.jars` 指定的那份就是生效的那份。
- **A5 用真产物复现了同一结论**（场景 P）：`plugin-mixin/build/classes`（33 914 B，`85579cc0…`）与插件 JAR 内那份（33 936 B，`d82803c9…`）**本来就不是同一份字节**，实际加载的是 classes 目录那份，JAR 里那份未被使用。`javap -p` 成员表 `diff` 为空 ⇒ **不能用「成员是否可解析」区分，只能用 SHA**。
- **A5 的机器校验**：`/tmp/r1a5/check-a5.py` 强制「行为→变体、变体→参考 SHA、SHA==参考 SHA、三条来源同源」并实跑 `CHECK OK: 20 scenarios with agreeing readings, 4 NOT-RUN`；4 个 NOT-RUN 全部是 `-lb` JRE 子集缺 `java.instrument`（VM 原文已引），**不是结论分歧**。
- **A5 未验证项诚实登记**：**JBR 17 未验证** —— 全机枚举（`find / -maxdepth 5 -name 'jbr*' -type d` + 逐目录读 `release`）没有 17；**真宿主（Fabric/NeoForge/Sponge）未验证** —— 本机没有宿主，缺什么已列。自定义 loader 夹具（A3）只证明「四种情况可构造且可观测」，**不做判定**（那是实施批的事）。
- **A6：七行判定表用真实实现跑的，不是推演**。被测实现是 worktree 里的 `tests/src/AgentFreshness.java`（sha256 `5d27b579…`）**原样编译**到 `/tmp` 直接调 `parseStamp`/`judgeStamp`；唯一 `SIMULATED` 的是设计拟议、代码里尚不存在的 `product.id` 轴（逐处标注）。
- **A6 的核心读数：「缺 `product.id` ⇒ 四个载体全变 INCONCLUSIVE」今天不成立，加轴之后才成立**。真实 `core/build/libs/remold-agent.jar` 的 stamp 有 13 行、`grep -c '^stamp.product.id='` = **0**、manifest = **0**；该形态按现行判定器 = **`FRESH(match)`**（`judgeStamp` 从不读 product.id，只消费 `stamp.form` / `stamp.class.<res>.pre|post` / `classes.count` / `sources.fingerprint`），按拟议语义 = `INCONCLUSIVE(product-id-missing)`。**⇒ 变 INCONCLUSIVE 的原因是「读到改动前构建的旧 jar」，不是设计让它们红**；实施批在同一提交写 `stamp.product.id=agent` 并重建 `:core:shadowJar` 后即恢复 FRESH，**升级窗口只剩旧 jar**。
- **A6 其余行**：有正确 id 无 manifest → FRESH；值错（`agent` 当插件用）→ 拟议 `STALE(product)`；manifest 一致 → FRESH；**manifest 不一致 → 今天 FRESH、拟议 `STALE(sources)`**（这行是现行的真实洞）；未知可选字段 → FRESH（解析出 15 键，`LinkedHashMap` 全收 + 封闭消费集）；`schema=2` → `INCONCLUSIVE(stamp-unparsable)`。**另加了对照行**：同一份第①行文本只换加载产物字节 → `STALE(product)`，**证明 product 轴没失灵**，②③的 FRESH 是「键没被读」而不是轴死了。
- **A6 的可扩展字段建议**：若改成 schema 严格校验，第⑥行会 INCONCLUSIVE、①②也会 INCONCLUSIVE ⇒ **等于取消加性兼容**；建议「已知键逐个校验、未知键忽略，`schema` 升版作唯一破坏性开关」。`stamp.sources.manifest` **必须做成可选键**（缺失不参与判定），做成必填会再造一次全量假红。
- **一处过程偏差已修复并记账**：A1 用 `cp -a` 复制副本时把 worktree 的 `.git` **指针文件**一并带了过去，导致工况 5 的三次 `git commit --allow-empty` 落进了**批次分支**；执行者已 `git reset --hard 632a2a0` 清除，合并后的分支只含报告提交。**后续同类实验必须用 `git clone` 而非 `cp -a`。**
- **本批没有做的事**：未改生产实现、未改 `plugin-mixin/build.gradle`、未改 CI、未改任何 mutation 预期；所有实验在 `/tmp` 副本上进行；仓库内只新增四份报告。**没有**把「B 更优」写成结论之外的推产品论点 —— B 的优势全部落在可测读数上（UP-TO-DATE 时的 stamp 是否更新、接线错误是否当场红）。

## 6. 下一步
- 可执行 battle_audit 复核；通过后 battle_seal 结案。
