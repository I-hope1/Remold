# PLUGIN-X01 · 插件产物身份验证链设计（只设计，不实施）

> **文档类型**：设计规格（方案与验证矩阵；机制状态以 [`docs/status.md`](../status.md) 为准）
>
> 本批**未实施**：未改 `core/build.gradle`、`plugin-*/`、任何 workflow 与测试。

## 1. schema 与 product identity

`plugin-mixin` 必须有**自己的** stamp，不能复用 agent jar 的那枚：

```
meta-inf/remold-plugin-stamp
  schema=1
  product.id=plugin-mixin            # 独立身份；agent.jar 的 product.id=remold-agent
  product.version=<构建版本>
  git.sha=<提交>
  git.dirty=<true|false>
  sources.fingerprint=<sha256>       # 见 §2，范围是本产物自己的源码集合
  classes.sha256=<类名>:<post-relocation sha256> × N
```

**D1 的硬边界**：`product.id` 必须独立，且 `sources.fingerprint` 的范围**只覆盖该产物自己的输入**。
用 agent.jar 的 stamp 为插件背书是错的——两者的源码集合、relocation 结果、构建先后都不同，
拿 A 的身份证明 B 与"没验"等价（只是看起来验过了）。

## 2. fingerprint 范围

必须**枚举入参**而不是"整个仓库"：

| 纳入 | 不纳入 |
|:--|:--|
| `plugin-mixin/src/**` | `docs/**`、`.battle/**` |
| 其直接依赖的 `core/**` 中被 public API 引用的部分（若存在编译期耦合） | `tests/**`（除夹具被产物引用时） |
| 构建脚本中影响该产物字节的部分（`build.gradle` 的 relocation 规则、依赖版本锁） | 时间戳、构建机路径、随机盐 |

**范围必须可复算**：fingerprint 的输入清单要能由构建脚本自身打印出来，否则"对不上"时无法判断是源码变了还是清单变了。

## 3. pre/post relocation 时机

relocation（`shadowJar` 的 `relocate 'org.objectweb.asm' → 'remold.internal.asm'`）会改写常量池、
重排类、改 `InnerClasses`/`BootstrapMethods`。因此：

- **`sources.fingerprint` 在 relocation 之前算**（它描述输入）；
- **`classes.sha256` 在 relocation 之后算**（它必须等于运行时真正加载的那份字节）；
- **两者写进同一份 stamp**，且 **`classes.sha256` 是判定用的那一个**。

反面：用源码 hash 或 relocation 前的类 hash 去判运行产物，会在每次 relocation 规则微调时假红，
而在"构建产物一致但加载了别的副本"时假绿——两头都错。AF-X01 的教训已确认这一点
（`InitFix.class` 构建产物 `8b356510…` vs jar 内 `acf0dca4…`）。

## 4. 两种写入形态（JAR 与目录）

| 形态 | 写入方式 | 读取方式 |
|:--|:--|:--|
| JAR | 在 `shadowJar`/`jar` 的 doLast 里追加 `META-INF/remold-plugin-stamp` 条目 | 从**该 JAR** 读条目 |
| 目录（开发期/宿主内嵌） | 在 `classes` 输出旁写 `META-INF/remold-plugin-stamp` 文件 | 从**该目录**读同名文件 |

两种形态必须产出**同构**的 stamp（只差 `classes.sha256` 的计算输入）。若目录形态缺 stamp，
运行时必须判 `NOT_SCANNED` 而不是"跳过校验"——开发期最容易被跳过，而开发期恰恰是假绿的高发区。

## 5. 运行时定位与字节核验

```
Class<?> probe = MixinHotSwap.class;              // 或任一 plugin-mixin 类
CodeSource cs = probe.getProtectionDomain().getCodeSource();
Path origin = Path.of(cs.getLocation().toURI());   // 可能是 jar 文件、也可能是目录
```

- **`CodeSource` 只给位置，不给内容**。必须从 `origin` **读出字节**再比 `classes.sha256`；
  仅比对路径/文件名是同义反复（加载了两个不同副本但路径相同的情形正是漏洞）。
- 不是 JAR 也不是目录（如内存/自定义 loader，`CodeSource == null`）→ **`INCONCLUSIVE`**。
- 读到 stamp 但 `classes.sha256` 不含**当前正在使用的那个类**→ **`INCONCLUSIVE`**（stamp 不覆盖该产物）。

## 6. 复用 AF-X01 判定器

插件的判定**不新写一套**，而是把 AF-X01 的判定器参数化：

| 参数 | agent jar | plugin-mixin |
|:--|:--|:--|
| `expectedProductId` | `remold-agent` | `plugin-mixin` |
| `expectedFingerprint` | agent 的 sources 范围 | 插件自己的范围（§2） |
| `anchorClass` | `remold.RemoldAgent` | `remold.mixin.MixinHotSwap` |

判定器的三条出口**必须原样保留**：匹配 → `MATCH`；读不到 → `INCONCLUSIVE`；读到但不等 → `STALE`。
插件侧不得新增"默认放行"分支。

## 7. 状态映射（三态 × 消费方）

| stamp 判定 | 消费方行为 |
|:--|:--|
| `MATCH` | 允许继续（仍需其它证据，stamp 不是唯一 Oracle） |
| `STALE` | 拒绝热更 / 明确要求重启；报告记 **FAIL** 或按既有口径的"不新鲜" |
| `INCONCLUSIVE`（读不到 / 不覆盖 / `CodeSource==null`） | **拒绝或要求重启**；报告记 `INCONCLUSIVE`，**不计入通过率分子与分母** |

**关键**：`INCONCLUSIVE` 绝不折叠为 `MATCH`（那是假绿），也不折叠为 `FAIL`（那会诱使大家去放宽门槛）。

## 8. 验证矩阵与独立 Oracle

| # | 场景 | 期望 | 独立 Oracle |
|:--|:--|:--|:--|
| 1 | 正常构建产物 | `MATCH` | 行为：热更按预期生效 |
| 2 | 陈旧产物（源码已变、产物未重建） | `STALE` | 行为：预期新行为不出现 |
| 3 | 产物被替换成另一份（同路径） | `STALE` | **字节核验**：加载内容 sha ≠ stamp |
| 4 | 目录形态缺 stamp | `INCONCLUSIVE` | 行为无关；看判定出口 |
| 5 | 自定义 loader（`CodeSource==null`） | `INCONCLUSIVE` | 同上 |
| 6 | stamp 存在但未覆盖当前类 | `INCONCLUSIVE` | 同上 |
| 7 | 产物匹配但语义已坏（变异注入） | `MATCH` **且**测试红 | **必须有第二条 Oracle** |

**第 7 行是重点**：stamp 只回答"是不是这份产物"，不回答"这份产物对不对"。因此
**stamp 不能作为测试通过的唯一 Oracle**——独立性来自"行为断言 + 字节观察"两条与 stamp 无关的通道。
若某个探针只有 stamp 断言，它证明的是构建流程，不是产品行为。

## 9. 兼容性与残余面

- **旧产物无 stamp**：首版必须把"无 stamp"判为 `INCONCLUSIVE` 而非 `MATCH`，否则升级期所有旧产物自动放行。
- **宿主内嵌/重打包**：某些宿主会把插件类重新打包进自己的 jar，stamp 条目可能被吞掉 → `INCONCLUSIVE`，
  这是**不可控残余面**，应登记而不是试图在运行时猜。
- **多副本**：同一类被两个 loader 加载时，`CodeSource` 只反映被查询的那个类 → 判定只对该副本有效，
  不能推广为"整个进程用的是这份产物"。
- **性能**：每轮读一次 stamp + 计算一类字节的 sha256 是 O(类大小)，可缓存按 `origin`+`mtime` 为键；
  但**缓存键不能是 mtime 单独一项**（mtime 可被保留地替换），必须带 stamp 内的 `git.sha`。
