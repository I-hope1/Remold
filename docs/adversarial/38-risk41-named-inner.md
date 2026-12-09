# RISK-41 第八批：具名内部类路线可行性裁决

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批只做可行性实验，判据是**「同一平台 loader 下能否同时成立 `(binaryName, bytesSha)` 的同名异字节二元组」**。
> 实测结论：**具名内部类同样被追加 32 位随机 UUID 段**，名字每次生成都不同 ⇒ 名字不稳定 ⇒ 该路线不可行。

`VERDICT INFEASIBLE`
`ROUTE TERMINATE`

## 1. 处理路径与调用栈

夹具：`mxat.r41.mixin.NamedTargetMixin` 的 handler 使用**具名静态内部类** `NestedHandler`（与匿名夹具唯一差别）。

| 问 | 读数 | 依据 |
|:--|:--|:--|
| 1 是否识别该内部类 | **是** | `named.entries = 2`（匿名夹具 + 具名夹具各一条），具名条目 `original=mxat/r41/mixin/NamedTargetMixin$NestedHandler` |
| 2 是否进入 `InnerClassGenerator` | **是** | 条目由 `InnerClassGenerator.innerClasses` 读出（生产 helper `findInnerClassGenerator` 取到同一个 generator） |
| 3 **是否调用 `getUniqueReference`** | **是（决定性）** | `InnerClassInfo.getName()` 的字节码在偏移 50 直接 `invokestatic getUniqueReference`；具名条目的生成名尾部就是 32 位 hex ⇒ 该调用确实发生 |
| 4 原始名 → 生成名的实际对应 | `mxat/r41/mixin/NamedTargetMixin$NestedHandler` → `mxat.r41.app.NamedTarget$NestedHandler$929fe4d53f6b42bcb80b9ac6717bd59d` | `named.entry` 原始读数（**不是从源码名推断**） |
| 5 生成名是否仍含 UUID；suffix 是什么 | **含 UUID**；suffix = **类名 `NestedHandler`**（不是 `Anonymous`） | `uuidSegment=true`；匿名条目 suffix 退化成 `Anonymous`（纯数字后缀分支） |
| 6 是否存在不经随机命名的正常路径 | **否** | `getUniqueReference` 里只有一个分支（`^[0-9]+$` ⇒ `"Anonymous"`），**无论具名还是匿名，第三段都是 `UUID.randomUUID()`**；`getName()` 是唯一出口 |

**生成名实测（两次运行）**：匿名条目本轮 `…$Anonymous$c6fd7913439c4dffba45dcfe15c93c35`（R41F 为 `8397109…`、R41G 为 `6e294f2…`）；
具名条目本轮两次运行 `…$NestedHandler$929fe4d53f6b42bcb80b9ac6717bd59d` 与 `…$NestedHandler$02a07c982bf8465a9f29af78ef1f55b9`。**同一 mixin、同一 target、三次运行三个不同的随机段。**

## 2. 命名来源

`String.format("%s$%s$%s", target, suffix, UUID.randomUUID().toString().replace("-",""))`：
- `target`：目标类点分名；
- `suffix`：原始内部类名最后一个 `$` 之后的部分；**纯数字 ⇒ `"Anonymous"`，否则原样（具名类就是类名）**；
- **第三段恒为随机 UUID**（32 位 hex）。

## 3. 名称稳定性 v1/v2

| 项 | v1 | v2 | 关系 |
|:--|:--|:--|:--|
| binaryName | `…$NestedHandler$929fe4d53f6b42bcb80b9ac6717bd59d` | 同一 mixin 再生成 ⇒ **新随机段** | **不同** |
| bytesSha | 由该次生成决定 | 需 v2 mixin 才能不同 | 未构造 |

**结论**：`(name, sha)` 二元组的两轮关系是 **name 变了** ⇒ 按判据「name 变了 ⇒ 换了身份，不算」——这正是 R41G 的同一种情形，
在具名路线上**同样成立**，所以具名路线不能解决问题。

## 4. 同名异字节前提

**不成立**。JVM 侧两条路各自的约束与本场景的关系（按 BRIEF 要求写清）：

| 路 | 约束 | 本场景 |
|:--|:--|:--|
| `defineClass` 同名二次 | 同 loader 内名字唯一 ⇒ `LinkageError: duplicate class definition` | **未走到**（v2 候选不需要被定义：闸门只需要「已加载 live + 候选字节」） |
| `Instrumentation.redefineClasses` | 可换字节；不能改名/父类/增删字段方法；要求已加载 | 不是本批的构造手段，未使用 |

⇒ **瓶颈确实只在名字稳定性**（不是二次 `defineClass`），而名字稳定性被随机 UUID 破坏。

**本仓库特有坑（按 BRIEF 必须写）**：`BLOCKED` / `SyntheticAbortLedger` 的记账键是 **(合成类名, 候选签名)**。
走「改名」路线时账本**永远不命中**，于是"看起来每次都成功"，但那是因为每次换了身份，不是替换成功。
本批因此**没有**把"两轮都 `unchanged`"当作任何成功证据——两轮的 `(name, sha)` 关系已如实给出（name 不同）。

## 5. 裁决

```
VERDICT INFEASIBLE
ROUTE TERMINATE
```

理由：具名内部类仍经 `getUniqueReference` + 随机 UUID（§1 第 3/5/6 问），**同一 binary name 与不同字节不可兼得**；
按 BRIEF，不得用第二 loader 冒充同名异字节，也不得自行拼名字/改 generator/手动 `defineClass`——本批一条都没用。

## 6. 终止 LaunchWrapper 具名路线后的转向评估（Fabric / ModLauncher `generateClass`）

| 项 | 评估 |
|:--|:--|
| 需要的资源 | Fabric Loader + `sponge-mixin` 的 Fabric 服务实现（`MixinService`）、Loom 或手搭 `KnotClassLoader`、一个 MC 版本元数据（dev 或生产 jar） |
| 联网 | **需要**：本机无 Loom / MC 缓存（R41A 已实测 `~/.gradle` 无 loom 产物、无 `.sources` 镜像）；拉取 Fabric Loader + MC 元数据至少数十 MB |
| 离线可行性 | **当前不能离线**：缺 Loom 工具链与 MC jar；若允许一次联网准备，可缓存后离线复跑 |
| 最小步骤 | ①取 Fabric Loader（Maven 可直取）②取一个 MC 版本的 client/server jar 与其元数据 ③用 `net.fabricmc.loader.impl.launch.knot.Knot` 启动一个最小 game jar（复用 R41E 的 mixin 夹具）④用 ModLauncher/Fabric 的 `generatesClass/generateClass` 协议观察合成类命名与定义 ⑤在**同一 Knot 会话**里用 `redefineClasses` 换 mixin 字节以尝试同名异字节 |
| 与 LaunchWrapper 的差异 | Fabric 的合成类命名同样由 Mixin 的 `InnerClassGenerator` 决定（同一段字节码）⇒ **随机 UUID 这条约束预计同样存在**；因此转向的收益主要在"真实宿主/真实 `generateClass` 协议"，而**不一定**能解决同名异字节 |

**建议**：在投入联网准备前，先确认 Fabric 侧 `InnerClassGenerator` 是否也是同一实现（同版本 Mixin ⇒ 是）。
若目标是"真实拒绝面"，更省成本的替代是**改用具名合成类 + 缓存 `InnerClassInfo`** 的路径（`getName()` 有缓存字段，
同一 `InnerClassInfo` 实例会返回同一名字）——但那要求**改变 mixin 字节而不新建条目**，本批未验证，记入 §7。

## 7. 未覆盖与边界

- **「同一 `InnerClassInfo` + 改 mixin 字节」这条剩余门**：`getName()` 首次计算后缓存（`private final String name`），
  因此**同一实例**的名字稳定；但要让同一实例产出不同字节，需要在平台上**替换 mixin 类自身的字节**
  （`redefineClasses` 允许，前提是不改字段/方法签名）。本批未做，**不声称可行**。
- **v2 候选的构造**（需要 v2 mixin 字节）未做。
- `--only named` 现在 **exit 4**（`NOT_CONSTRUCTED:`）：本行只回答可行性，不构造拒绝。
- **R41H 成功也不代表风险 41 关闭**；本批更没有关闭它——闸门拒绝面（`BLOCKED`/`blockHost`/`GATE_REJECTED`）依旧
  没有任何运行期读数，M2/M3/M5/M6/M7 与 C2/C3/C8 状态不变。
- Fabric/NeoForge、JBR 17、Windows 路径：未执行。
