# RISK-41 第七批：双版本 Mixin 定义与真实拒绝的可行性

> **文档类型**：实测记录（只登记读数；机制状态与残余风险见 [`docs/status.md`](../status.md)）
>
> 本批要回答的唯一问题：**能否在同一 Mixin 会话里造出「同名不同字节」的 v1/v2 合成类**，从而让闸 1 的字段表差异
> 真实出现。答案是否定的，且原因在 Mixin 0.8.5 的命名实现里：`$Anonymous$<hex>` 的 hex 段是
> **`UUID.randomUUID()`**，既不是 mixin 名也不是任一方的字节。因此本批按 BRIEF 的授权记 `NOT_CONSTRUCTED`，
> 没有用第二个 loader 造"看似相同"的场景。

`VERDICT INCONCLUSIVE`

## 1. 可行性五问（含 hash 后缀来源）

**hash 后缀来源（决定性）**：`InnerClassGenerator.getUniqueReference(String, ClassInfo)` 的字节码（`javap -c -p`）：

```
private static java.lang.String getUniqueReference(java.lang.String, ClassInfo);
   0: aload_0 / lastIndexOf('$') + 1 / substring      // 取原始名的后缀
  13: ldc "^[0-9]+$" / matches                        // 纯数字后缀 ⇒ 换成 "Anonymous"
  25: ldc "%s$%s$%s"                                  // 目标名 $ 后缀 $ 第三段
  41: invokestatic java/util/UUID.randomUUID:()Ljava/util/UUID;
  44: invokevirtual UUID.toString() / "-" 去掉        // ← 第三段是随机 UUID
```

⇒ `Anonymous$839710997e7249e7b6206123aa67f05c` 的 32 位十六进制**是随机 UUID**（去掉连字符），
**不依赖 v1/v2 的字节、也不依赖 mixin 类名或 target 名**（target 名只占 `%s` 的第一段）。

| # | 问题 | 判定 | 依据 |
|:--|:--|:--|:--|
| 1 | 能否用独立 Mixin ClassLoader 提供 v2 定义（不定义第二份 host） | **技术上可以，但没用** | 即使 v2 由另一个 loader 提供，`getUniqueReference` 仍会给出**另一个随机 UUID** ⇒ 合成类 binary name 不同 ⇒ 不是"同名不同字节"，而是"另一个类" |
| 2 | 是否需要独立 config / 独立 `MixinInfo`；`MixinInfo` 的 key 是什么 | **是**，且这正是问题所在 | `innerClasses` 以**原始名**（`mxat/r41/mixin/AnonTargetMixin$1`）为键；v2 换 mixin 类名 ⇒ 原始名不同 ⇒ 新条目 + 新随机名 |
| 3 | **能否维持相同 binary name** | **不能** | 名字里的 hex 段来自 `UUID.randomUUID()`；同一原始名第二次 `generate` 会命中 `innerClasses` 缓存（字节也不会变），换原始名则会得到新的随机名 |
| 4 | 能否沿用同一 `MixinService`/`Environment`/平台 loader | 可以 | R41F 已证明平台侧工作正常 |
| 5 | 能否避免重启/重建会话 | 可以（本批也没重启） | 会话未变；但**可行性与它无关**——卡点在第 3 问 |

**结论**：v1/v2「同名不同字节」在 Mixin 0.8.5 的匿名类命名机制下**天然不成立**（除非直接篡改 JVM 持有的字节，
那是纪律明令禁止的）。本批不做替代构造。

## 2. v1/v2 差异读数表

| 项 | 读数 |
|:--|:--|
| v1 合成类 | R41F 的 `…$Anonymous$839710997e7249e7b6206123aa67f05c`；**本批重跑得到 `…$Anonymous$6e294f2d61b94a429db4a510032a4d14`** —— 同一份 mixin、同一个 target，两次运行的随机段不同，这正是 §1 的实测旁证 |
| v1 已由平台 loader 定义 | 是（`identity.definer=65ae6ba4`，R41F） |
| v2 相同 binary name | **未构造**（随机 UUID，见 §1） |
| v2 字节 SHA ≠ v1 | **未构造** |

## 3. 同一性

沿用 R41F 的读数：`==` identity 成立、loader identity 成立、生产查找命中。本批**没有**新增第二份定义，因此
"生产仍拿 v1 同一个 Class" 这条在 v1 侧成立，在 v2 侧**无对象可比**。

## 4. 真实拒绝与独立 Oracle

**未发生**。会话内两次生产请求（同一候选）都是 `unchanged`：

| 轮 | 候选签名（`stays aborted` 记账用的那一份） | 是否命中抑制 | `notLoaded` | `redefined` | `unchanged` | `fieldTableChanged` | `gateRejected` |
|:--|:--|:--|:--|:--|:--|:--|:--|
| 第 1 轮 | 与 `live` 相同的那份（由已加载 mixin 重生成） | 否（无拒绝可抑制） | `[]` | `[]` | `[…$839710…]` | **0** | **0** |
| 第 2 轮 | 同第 1 轮 | 否 | `[]` | `[]` | `[…$839710…]` | **0** | **0** |

**两个计数分开给**（本批要求）：`fieldTableChanged=0`、`gateRejected=0`，两轮都一致 ⇒ 没有命中闸 1，也没有被
`SyntheticAbortLedger` 抑制（抑制只会在"已有拒绝"之后发生，本批没有拒绝）。

**闸的顺序核对**（源码，不改）：`FIELD_CHANGED.incrementAndGet()` 在 `:597`，紧随其后的 `GATE_REJECTED` 与
`blockHost` 在同一拒绝分支内；与 `<init>` 闸（`:627-630`）相比，字段表闸在前 ⇒ 只改字段表时 `fieldTableChanged`
的归因唯一。本批未构造出差分，故这条只有源码读数。

## 5. BLOCKED 运行期粒度与受影响请求

**无读数**：没有真实拒绝 ⇒ `blockHost` 未被调用 ⇒ `BLOCKED` 未被写入。源码读数仍是：键为 **host 目标类点分名**
（`blockHost:739` 的 `BLOCKED.add(hostDotName)`），合成类名只出现在日志文本里；清除发生在该目标**下一轮 flush 入口**
（`MixinHotSwap:773-774`）。运行期**未证**。

## 6. 四对照

| 对照 | 状态 | 说明 |
|:--|:--|:--|
| A（v1/v2 内容相同 ⇒ 合法） | **已部分取得**：同一候选两次请求都是 `unchanged`、`BLOCKED` 未置位、计数不增（R41F + 本批 §4） | v2 侧不存在，因此"A 的 v1/v2" 只覆盖 v1 |
| B（v1/v2 不同 ⇒ 真实拒绝） | **NOT_CONSTRUCTED** | 卡在 §1 第 3 问 |
| C（候选存在但 JVM 未加载 ⇒ `notLoaded`） | **NOT_CONSTRUCTED** | 需要"generator 有条目但未定义"的第二个 mixin；本批未做（R41F 用不存在的名字不算数，本批没有拿它冒充） |
| D（同名异 Loader，只验 `pickNamed` 不混淆） | **NOT_CONSTRUCTED** | 依赖 A/B 场景存在 |

## 7. 六条负对照

| # | 负对照 | 预期失败行 | 本批结果 |
|:--|:--|:--|:--|
| ① | `blockHost` 被跳过 | 拒绝发生却无 `BLOCKED` 写入 | NOT_CONSTRUCTED（无拒绝） |
| ② | `BLOCKED` 写入被跳过 | `isBlocked(host)` 仍 false 而 `gateRejected>0` | NOT_CONSTRUCTED |
| ③ | 合法请求错误触发 BLOCKED | `unchanged` 却置位 | **SURVIVED**（合法请求未置位，见 §4） |
| ④ | 拒绝没产生 BLOCKED | 同 ① | NOT_CONSTRUCTED |
| ⑤ | 同名不同 Loader 被误选 | `pickNamed` 返回 app loader 副本 | NOT_CONSTRUCTED |
| ⑥ | 未加载候选被误报 live | `notLoaded` 为空且走 `unchanged` | NOT_CONSTRUCTED |

## 8. 五档计数

| 档 | 数量 | 项 |
|:--|:--|:--|
| KILLED | 0 | — |
| SURVIVED | 1 | ③ |
| EQUIVALENT | 0 | — |
| NOT_CONSTRUCTED | 5 | ①②④⑤⑥ |
| INCONCLUSIVE | 1 | B/C/D 主场景与 BLOCKED 运行期粒度 |

## 9. VERDICT

```
VERDICT INCONCLUSIVE
```

卡点：§1 第 3 问——`$Anonymous$<hex>` 的 hex 段是 `UUID.randomUUID()`，同一 binary name 与不同字节无法同时成立。

## 10. 未覆盖与边界

- 真实拒绝、`BLOCKED` 写入与粒度、`fieldTableChanged>0`：全部缺"同名不同字节"的候选。
- 可行的替代方向（供后续批次决定，**本批未做**）：改用**具名**合成类场景（例如把匿名类换成显式静态内部类，
  名字由源码决定而非 UUID），或在真实平台上用 ModLauncher/Fabric 的 `generateClass` 协议；
  两者都**不是**本批可用的"同会话 v1/v2"。
- **本批不等于 M2/M3/M5/M6/M7 与 C2/C3/C8 完成**：拒绝面依旧没有运行期读数，这些项状态不变。
- Fabric/NeoForge、JBR 17、Windows 路径：未执行、未外推。
