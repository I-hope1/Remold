# MX-INV-3 载体读数 · 同会话捕获列表与恢复能力

> **文档类型**：实测记录（只登记读数与口径；实现状态与残余风险见 [`docs/status.md`](../status.md) 风险 41、42）
>
> 载体：`tests/adversarial/mixin-capture`（`bash tests/adversarial/mixin-capture/run.sh --strict`）。一子 JVM 一行，
> 行内**同一 JVM、同一 Mixin 会话**跑完整序列：真 agent（`-javaagent:core/build/libs/remold-agent.jar`）+
> `MixinHotswapPlugin.onAgentInit`（平台插件的真实生命周期入口，注册生产重织入桥）+ 生产捕获入口
> `MixinHotSwap.handleIfMixin`。Oracle = 宿主自己写的 trace；捕获列表 / `BLOCKED` / 闸计数只作辅助证据。

## 1. 三组对照（同一轮运行内读数）

| 组 | 序列 | 读数 |
|:--|:--|:--|
| 合法基线 | 宿主加载 → 捕获 mixin → 生效 | `trace.loaded = v1 \| v1-tag \| enter;body;exit;` → `trace.legal = v1 \| v1-tag \| enter;body;exit;handler@RETURN;` |
| 仅拒绝 | 候选"删宿主方法（载体真调）" | `redefineDynamic=true`（**门没拒**）、redefine 计数 `1 → 2`、`[LAYOUT-READERS] scanned 1 class(es) … dangling=0`、随后 `NoSuchMethodError` → 该组**不可达**，见风险 41/42 |
| 拒绝后合法 | — | 依赖上一组，同样不可达 |

恢复/生命周期轮（`capture-lifecycle` 行，实测绿）：`same.redefinitionsBefore/After = 1/1`（同一份字节不再 redefine）、
`new.redefinitionsBefore/After = 1/2`（一个**真的变了**的候选恰好一次 redefine）、
`trace.second = v1 \| v1-tag \| enter;body;exit;handler@SECOND;`、`pending.after = {}/{}}`（队列排空）。

## 2. 同会话自证

| 读数 | 值 | 意义 |
|:--|:--|:--|
| `session` | `49e202ad/1c72da34`（`MixinService` / `MixinEnvironment` 的 identity hash） | 前后一致 = 同一会话对象 |
| `session.bootCount` | `1` | 本 JVM 只 boot 一次；不靠 hash 单一证据 |
| `plugin.bridgeRegistered` | `true` | 生产重织入桥已注册（否则 `redefineDynamic` 会静默 no-op） |

## 3. 变异（`battle_mutation`，paths 只填实现文件，`plugin-mixin/src/remold/mixin/MixinHotSwap.java`）

产物新鲜度是判定前提：`agent.jar` 须新于 `core/src` 全部文件（本次 `sha256=c607d715915224b3`），
`plugin-mixin`/`tests` 输出须新于各自源码（用 `.class` 哨兵比较，因为目录 mtime 不会因内部文件变化而移动）。
不满足时载体 exit 3（INCONCLUSIVE），不报 KILLED。

| 变异 | 预期失败行 | 结果 |
|:--|:--|:--|
| **M1 队列不排空**（flush 后不 `PENDING.clear()`） | "一个真变了的候选恰好一次 redefine" | **killed**（exit 1，`MIXIN-CAPTURE FAILED`） |
| **M2 同字节被重试**（禁用 `alreadyReloaded` 短路） | "同一份字节不再 redefine" | **survived**（弱测试：重织入产物与已加载字节相同，`redefineDynamic` 在更底层 no-op，所以观测不到） |
| **M3 重复追加**（`batch.addAll(PENDING)`，每个目标两遍） | "一个候选恰好一次 redefine"（delta=2） | **killed**（exit 1） |

**M2 的诚实结论**：这条断言目前不承载因果——去重实际发生在更底层（`[DYNAMIC-REDEFINE] no-op: … equals the baseline`），
把上层短路去掉不会改变可观测行为。要么把断言下沉到"重织入调用次数"，要么承认该层去重不可由行为观测，二者都未做。

## 4. 本载体不能说什么

- 不能判断"拒绝后恢复"：拒绝面在裸 JVM 构造不出来（风险 41），`LAYOUT-READERS` 的作用域问题另见风险 42。
- 不覆盖平台真机（Fabric/Forge）的合成类 define 路径与多加载器场景。
- 不做性能结论。
