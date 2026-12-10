# R41J：Fabric Mixin fork 同版本命名协议对比

> **文档类型**：审计记录（只登记读数与判定；实现状态与残余风险见 [`docs/status.md`](../status.md)）
>
> **只读**：本轮仅下载一个 JAR 做反汇编对比。**未下载 Minecraft / Fabric Loader / Loom / ModLauncher，未启动平台，未搭建测试载体，未改代码与 Gradle。**

FABRIC-VERDICT B Fabric fork 的 `InnerClassGenerator.getUniqueReference` 与 Sponge 0.8.5 逐指令相同，仍用随机 UUID；差异只在 Guava 重定位与 `ISyntheticClassInfo` 接口形状

RECOMMENDATION 终止 Fabric 同名异字节路线，不搭平台载体

## 1. 两个 JAR 的身份（均为自算）

| 项 | Sponge 上游 | Fabric fork |
|:--|:--|:--|
| Maven 坐标 | `org.spongepowered:mixin:0.8.5` | `net.fabricmc:sponge-mixin:0.13.4+mixin.0.8.5` |
| URL | 本地 Gradle 缓存（历史记录） | `https://maven.fabricmc.net/net/fabricmc/sponge-mixin/0.13.4+mixin.0.8.5/sponge-mixin-0.13.4+mixin.0.8.5.jar` |
| 字节数 | **1 089 277** | **1 458 874** |
| SHA-256 | **`ca15a907e4d1f6b38cefed51d7df96a83347dcfb0bc8ced53111519e991d887d`** | **`90e03d4b5570a2d27b13c9596e88a6bd6f86a7f693131dc1fa7af64c9f523593`** |
| manifest 版本 | `0.8.5+Jenkins-b310.git-155314e6…` | `0.13.4+mixin.0.8.5`（`Created-By: 17.0.2+8-86`） |
| `org/` 下 class 条目 | 613 | 989 |

fork 体积更大是因为它**内置了重定位后的 Guava**（`org.spongepowered.include.com.google.common.*`），
不是因为它多生成了合成类逻辑。

## 2. `InnerClassGenerator.getUniqueReference`：逐指令相同

两边的字节码（`javap -p -c`）在归一化常量池索引后**完全一致**：

```
 2: bipush 36                      // lastIndexOf('$')
14: ldc    "^[0-9]+$"              // 唯一分支：纯数字后缀
22: ldc    "Anonymous"
25: ldc    "%s$%s$%s"
41: invokestatic  java/util/UUID.randomUUID:()Ljava/util/UUID;
44: invokevirtual java/util/UUID.toString:()Ljava/lang/String;
47: ldc    "-"
49: ldc    ""
51: invokevirtual java/lang/String.replace:(...)Ljava/lang/String;   // 去掉连字符
55: invokestatic  java/lang/String.format:(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;
58: areturn
```

⇒ **fork 没有增加任何不依赖随机值的命名出口，也没有把 UUID 换成稳定标识。**

## 3. `InnerClassGenerator` 整体差异：只有 Guava 重定位

把常量池索引与注释归一化后，`InnerClassGenerator` 全类的差异**只有一行**：

```
<   org.spongepowered.include.com.google.common.collect.BiMap<...> getInnerClasses(MixinInfo, String);
>   com.google.common.collect.BiMap<...> getInnerClasses(MixinInfo, String);
```

即 **fabric 把 Guava 重定位进了自己的 namespace**，其余方法（含 `createInnerClass`、`innerClasses: Map` /
`innerClassNames: Map` 两处 put 的 key/value 关系）**逐指令相同**：

```
78: getfield innerClassNames:Map   →  put(originalName, uniqueName)
92: getfield innerClasses:Map       →  put(uniqueName, InnerClassInfo)
```

⇒ **缓存结构也一致**：`innerClasses` 以**随机名**为 key，`innerClassNames` 以**原始名**映射到随机名。

## 4. `InnerClassGenerator$InnerClassInfo.getName()`：仍是纯读缓存字段

两边的 `getName()` 字节码完全相同：

```
0: aload_0
1: getfield name:Ljava/lang/String;
4: areturn
```

⇒ **名字在创建时算一次、之后只读**；fork 没有改成"每次重新生成"或"按内容哈希"。

`$InnerClassInfo` 的**全部**差异（归一化后 39 行）集中在接口形状，**不涉及命名**：

| 变化 | 内容 |
|:--|:--|
| fork **去掉** | `getOwnerName()`、`getTargetClass()`（`ISyntheticClassInfo` 接口收缩） |
| fork **新增** | `mapFieldName(String,String,String)` 覆写（字段映射行为变化） |

## 5. `UUID.randomUUID` 的全部调用点：两 jar 各 2 处，位置相同

| 类 | 用途 | Fabric | Sponge |
|:--|:--|:--|:--|
| `transformer/InnerClassGenerator.class` | 合成类唯一名 | ✓ | ✓ |
| `transformer/MixinProcessor.class` | `sessionId`（`putfield sessionId`） | ✓ | ✓ |

两个 jar 中**引用 `randomUUID` 的类集合完全相同**（各 2 个），未引入第三个随机源，也未移除任何一个。

## 6. 与 LaunchWrapper 的差异表（生成 vs 加载）

| 环节 | LaunchWrapper（R41A–R41H 已验） | Fabric fork（本轮只读） | 是否改变命名 |
|:--|:--|:--|:--|
| 合成类名生成 | `InnerClassGenerator.getUniqueReference` → `%s$%s$%s` + 随机 UUID | **同一函数、同一指令** | **否** |
| 具名内部类 | 同样带 UUID（`…$NestedHandler$929fe4d5…`） | 同一路径（`name` 由同一 `getUniqueReference` 产出） | **否** |
| 名字缓存 | `innerClasses` 以随机名为 key；`innerClassNames` 原始名→随机名 | 同 | **否** |
| 名字生命周期 | 创建时算一次，`getName()` 只读 | 同 | **否** |
| 字节生成后由谁定义 | 平台：`findClass → defineClass` | 平台：`IClassProvider`（fork 里 `InnerClassGenerator` 对 `IClassProvider` **引用 0 次**） | **否**（属于定义层） |
| 字段映射 | Mixin 原样 | fork 覆写 `mapFieldName` | **否** |

**结论**：fork 改动的是**字节重定位、接口形状与字段映射**，**没有**改「合成类如何获得名字」。

## 7. 判定与路线

**`FABRIC-VERDICT B`** —— Fabric fork 保留 UUID 命名，只修改其他 Mixin 行为与平台定义接口。

按事先约定的停止条件（B）：

- **Fabric 同名异字节路线不投入**，不搭平台载体；
- R41 现有结构性结论的适用范围**不变**：LaunchWrapper 匿名/具名 = **TERMINATED**（R41H）；
- **不外推到 ModLauncher**：ModLauncher 未取 artifact（R41I 记 `D`），其本身也不含 Mixin 生成器，
  含义仍是 `UNKNOWN`，本批对它**不作任何结论**。

### 为什么这不能构成「同名异字节」

需要同时满足三个条件：**同一个 live `Class` 对象** + **新候选字节** + **同一个 binary name**。

fork 保留随机 UUID ⇒ 新一代合成类的名字与上一代**必然不同** ⇒ 生产查找按名字匹配时**找不到同一个
`Class`**（同名异字节的前提不成立）。这与 R41G 在 LaunchWrapper 上实测到的形态一致。

**不能把「fork 能生成/加载合成类」读成「fork 能解决风险 41」。**

## 8. 未覆盖

- **未运行** Fabric 平台、未构造真实 Fabric 会话 ⇒ 本批全部结论仅来自两个 JAR 的静态字节码；
- 未查 `net.fabricmc:sponge-mixin` 其它版本（如 `0.15.x+mixin.0.8.7`）是否另行改动命名；
  若将来要查，须**同版本对齐**（对比 0.8.5 系 fork 才隔离得出 fork 自身修改）；
- 未查 ModLauncher / NeoForge 侧的任何实现（`UNKNOWN` 保持）；
- 判据是**字节码等同**，不是"行为等同"——但命名函数逐指令相同的前提下，行为差异无从产生新名字。

## 9. 复现

```sh
curl -sSL -o /tmp/r41j/fab.jar \
  "https://maven.fabricmc.net/net/fabricmc/sponge-mixin/0.13.4+mixin.0.8.5/sponge-mixin-0.13.4+mixin.0.8.5.jar"
sha256sum /tmp/r41j/fab.jar   # 90e03d4b…3593

javap -p -c -classpath /tmp/r41j/fab.jar \
  'org.spongepowered.asm.mixin.transformer.InnerClassGenerator'      > fab.icg.txt
javap -p -c -classpath <sponge-0.8.5.jar> \
  'org.spongepowered.asm.mixin.transformer.InnerClassGenerator'      > sp.icg.txt

# 归一化常量池索引后比较（应只剩 Guava 重定位一行）
diff <(sed -E 's/^ *[0-9]+: //; s/#[0-9]+/#N/g; s|// .*||' fab.icg.txt) \
     <(sed -E 's/^ *[0-9]+: //; s/#[0-9]+/#N/g; s|// .*||' sp.icg.txt)
```
