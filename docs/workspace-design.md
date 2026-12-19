# 多模块设计草案（workspaces）

状态:**已实现的设计记录(v4)**。四个阶段均已落地:第 1 阶段(抽出唯一的
`ClasspathAssembler`,四个调用点收口)在 0.2.9;`jeno.ws.toml` 与 `init --ws`、
替换生效、根目录编排在 0.2.10。
更新:2026-11-22(v4);实现状态补记于同一日期

v1 的前提错(以为 classpath 只有一处装配);v2 补了 seam 与命令表,但对打包与版本
加了强制;v3 的强制被维护者否决。v4 按维护者定的原则重写:**简单、可组合、概念少,
自主权在用户或 agent 手里。**

---

## 0. 设计原则(维护者 2026-11-22 定,约束后续所有改动)

1. **概念尽可能少。** 能用一个规则表达的,不要两个。
2. **能灵活组合。** 不替用户规定"什么能一起用、什么不能"。
3. **不设防。** 工具提供能力与事实;要不要那样做,用户决定。
4. **打包与发布正交。** 打出来的东西怎么用,不是打包命令该管的事。

由此,v3 里两条强制被撤销:`package`/`bundle`/`publish` 在替换命中时**不再拒绝**;
版本不一致**不再要求精确相等**,也不再需要 `--allow-version-skew` 这种开关。

## 1. 问题

**A. monorepo** —— 一个仓库多个模块,共享依赖,一起构建。
**B. 跨仓调试** —— 依赖的库就在隔壁,想改一行立刻看到效果。

## 2. 目标与非目标

**目标**

1. 同目录树里的模块能被另一个模块**替换**,不需要发布。
2. 根目录能一次跑 `lock` / `build` / `test` / `package` / `bundle` / `clean`,
   按依赖顺序;也能只跑一个。
3. **不改变任何现有文件格式**:`jeno.toml`、`jeno.lock`、描述符、`[repos]` 不动。
4. 模块单独拿出去仍完全可用。
5. 不设工作区时,一切与今天逐字节一致。

**非目标**

- 不做构建图引擎;不做跨模块版本仲裁;不做版本目录。

## 3. 核心决定:替换发生在装配 classpath 时,而且要先把装配收成一处

依赖 `com.acme:core:1.2.0`,工作区里 `libs/core` 产出它:

1. **照常解析、照常锁** —— 锁里写的就是仓库里的 `core:1.2.0`,不含任何本地路径。
2. **装配 classpath 时,把那一行 jar 换成 `libs/core/target/classes`**。

换来四件事不变:锁格式、版本语义、严格可见性、深度预算。

**这不是免费的。** 今天有四个独立的装配点:

| 位置 | 拼的是什么 |
|---|---|
| `BuildCommand:95-102` | 编译 classpath(直接依赖的 jar) |
| `TestCommand:113/119` | 测试编译 classpath + fork 的 runtime classpath |
| `RunCommand:159` | runtime classpath |
| `ClasspathCommand` | 导出的两条 classpath |

实现的第一步是**抽出唯一的 `ClasspathAssembler`**,四个调用点全部经过它,替换只在
这个 seam 里发生。没有这一步,工作区会以四种略微不同的方式生效——那比没有工作区更糟。

打包路径(`package`、`bundle`)单独读取 jar,**也走同一个 seam**,理由见 §4。

## 4. 命令 × 行为

一条规则:**如果某工件由工作区里的模块提供,那么它的字节就来自那个模块的
`target/classes`。所有命令一视同仁。**

| 命令 | 行为 |
|---|---|
| `build` / `test` / `run` | 用替换后的 classpath(这就是工作区的意义) |
| `classpath` | 导出替换后的路径(IDE 因此能看到兄弟模块) |
| `[scripts]` 的 `JENO_CLASSPATH` | 同上;脚本拿到的是本地真实可用的 classpath |
| `package`(普通与 `--uber`) | 用替换后的字节打包。`--uber` 会把本地 classes 嵌进去——这是用户要的,不是错误 |
| `bundle` | 同上:发行目录里带本地 classes,由用户自己决定拿去做什么 |
| `publish` | 上传的始终是普通 `package` 的 jar(只含本项目 classes);描述符写的是**声明里的版本**。工作区的本地 classes 只出现在 `--uber` / `bundle` 的产物里,publish 不会读取它们,因此也不打 note |
| `info` / `tree` / `why` | 展示锁图,命中替换的行加 `(local: <path>)` 标记 —— 图是图,字节是字节,两个都告诉用户 |
| `lock` | 不参与替换(替换不影响解析) |

**唯一的提示**(不是阻断):当 `package --uber` / `bundle` 真的把本地检出的字节
嵌入产物时,打印一行(publish 不在此列:它上传的普通 jar 不含依赖字节):

```
note: libs/core (1.2.1) is a local checkout — this artifact contains unpublished classes
```

一行,不重复。剩下的判断交给用户:这正是 §0 第 3 条。

## 5. 文件

```toml
# jeno.ws.toml —— 工作区根目录
[ws]
modules = ["libs/core", "libs/util", "apps/web", "tools/cli"]

[ws.tasks]
verify = "jeno lock --check && jeno test && jeno package"
```

- 路径相对工作区根;必须是目录且含 `jeno.toml`。
- 查法:从当前目录向上找,取最近的一层;也可由 `JENO_WS_FILE` / `-Djeno.ws.file`
  显式指定一个 workspace 文件(根为该文件父目录,优先于向上查找)。没有就是单模块(今天的行为)。
- 工作区根目录不能同时是模块(既有 `jeno.toml` 又有 `jeno.ws.toml` → 报错)。
- **`modules` 之外只增加 `[ws.tasks]`**,没有任何策略/放宽字段(§6.2)。
- **可提交、可由 CI 生成或指定。** git 归用户管,Jeno 不写 `.gitignore`、不检查它是否被跟踪;
  提交进仓库即可被 CI 直接读取,也可在 CI 里用 `jeno init --ws` 生成,或用 `JENO_WS_FILE` 指向其他路径。
- **生成方式**:`jeno init --ws [--force]`
  - 无参数时,从当前目录向下扫(深度上限 3,跳过 `target`/`.git`/`node_modules`),
    凡是含 `jeno.toml` 的目录都列进去;
  - 也可以显式给路径:`jeno init --ws libs/core apps/web`;
  - 已存在时需 `--force` 才覆盖;
  - 生成的顺序按路径字典序,不尝试推断拓扑序(那是运行期的事)。
- **任务**:workspace 根目录下 `jeno run <task> [args...]` 经 `sh -c` 执行 `[ws.tasks]` 条目,
  cwd = workspace 根,注入 `JENO_WS_ROOT` 与 `JENO_WS_FILE`;参数按 `$1`… 传入,退出码透传。

## 6. 语义

### 6.1 替换规则

模块 id 来自 native coordinate：`[project].group + "/" + [project].name`(无 group 时用
`name`,与原生工件约定一致)。`group` 是逻辑 namespace,不强制反向域名。
消费者解析出的某个工件命中映射时:

| 检查 | 不通过 |
|---|---|
| `target/classes` 存在 | 报错 `run jeno build in <path> first` |
| `target/classes/META-INF/jeno/version.properties` 里的版本 == 该模块 `jeno.toml` 的版本 | 报错:classes 是旧版本构建的,提示重新 build |

第二条不需要新文件:`jeno build` 本来就会写这个资源。它比 mtime 可靠(git checkout
会刷新 mtime)。

**前提一:模块的 id 必须等于它被引用时的 native coordinate。** 替换按 `id` 匹配,而
`id` 是 `group/name`(无 group 时只有 name)。从旧版或 Maven 迁来的模块如果只写了
`name`,它的 id 是 `freeway-http`,而 grouped 依赖声明的是 `jujin8/freeway-http` ——
两边对不上,替换**静默不生效**,拓扑排序也会因为没有边而退化成字母序。迁移时统一
补上 `group = "jujin8"` 后,替换与排序同时恢复正常。

**前提二:兄弟模块的坐标仍必须可解析。** 替换发生在装配阶段,解析照旧——所以兄弟模块的
`id + version` 必须能被 `[repos]` 里某个仓库解析出来(`jeno.lock` 里要有那一行)。一个
从未发布过的新模块,第一次被当作依赖引用时会卡在 `unable to fetch the pom`,而不是
"工作区里明明有它"。

这是设计的必然结果(锁记录事实,工作区只改字节来源),不是缺陷。绕法:**先把它发布一次到
你自己的仓库**(任何静态 http 主机或 `local:` 布局都行),加进 `jeno.ws.toml`,此后迭代
就不再需要发布。

### 6.2 版本:不要求相等

不同模块的迭代频率不同。要求精确相等会把"改一行看效果"变成"先改版本号、再改所有
消费者声明"的全局操作——那与 §0 第 2 条相反。

因此:

- 本地模块版本与锁里的版本**可以不同**,替换照常发生。
- 开发时给一行**信息**(不是警告、不是错误):`core: local 1.2.1, locked 1.2.0`。
  只在两者不同时出现,每次运行一行。
- **不提供** `allow-version-skew` 这类开关:没有需要放宽的规则,就不需要放宽的开关。

代价(记录下来,不隐藏):本地字节与锁里声明的版本可能不一致;`package --uber` /
`bundle` 的产物会把这种不一致带出去,由 §4 的那行 `note` 提示。`publish` 上传的是
普通 `package` 的 jar(只含本项目 classes),既不含依赖字节,也不受替换影响。

### 6.3 根目录的编排

```
jeno lock / build / package / bundle    逐模块(拓扑序);遇错即停
jeno test / coverage                    逐模块;遇错继续(或按命令语义),末尾汇总
jeno clean                              逐模块;遇错继续,汇总
```

- `--jobs N` / `-j N`(1–64)按依赖 DAG 并行执行独立模块;每个 worker 持有自己的项目根
  作用域与模块 stdout 缓冲,完成后整块输出;JSON 输出保持拓扑顺序串行(不支持 `--jobs`)。

- 拓扑序由模块间依赖推出;环 = 错误并列出环。
- `--module <path>` 只处理一个(相对工作区根)。可与其他命令组合,例如
  `jeno bundle --module apps/web`。
- 非事务:`build` 中途失败时已成功的模块保留产物,重跑会复用;末尾报
  `built: X, failed: Y`。
- 单模块目录里执行时,一切照旧(不编排,只处理当前模块)。

### 6.4 需要参数的命令

`add` / `remove` / `run` / `info` / `tree` / `why` / `classpath` 在根目录需要
`--module <path>`(它们缺一个"针对谁"的输入,不是被禁止)。

### 6.5 模块目录里

一切照旧,唯一区别是替换生效。`jeno add` 不感知工作区:按仓库解析;若兄弟模块从未
发布,解析会失败并给出正常的依赖错误。

## 7. 错误与边界

| 情形 | 行为 |
|---|---|
| `modules` 里路径不存在 / 没有 `jeno.toml` | 报错并列出 |
| 两个模块产出同一个 id | 报错(不能让顺序决定胜负) |
| 两个模块 realpath 相同(符号链接绕一圈) | 报错 |
| 根目录同时有 `jeno.toml` 与 `jeno.ws.toml` | 报错 |
| 模块间成环 | 报错并给出环 |
| 被替换模块未构建 | 报错 + `run jeno build in <path> first` |
| classes 的版本戳与模块 `jeno.toml` 不一致 | 报错:旧版本构建产物 |
| 本地版本与锁不同 | **正常**:一行信息,不阻断 |
| 嵌套 `jeno.ws.toml` | 取最近的一层,忽略外层 |
| 运行中 `jeno.ws.toml` 变了 | 不缓存,每次运行重新读取 |
| 模块被移出 `modules` | 立即回到仓库版本;不改 lock;不警告 |
| 兄弟 `target/classes` 比源码旧 | 不检查 mtime;版本戳是唯一依据 |

## 8. 与既有机制的关系

| 机制 | 影响 |
|---|---|
| `jeno.lock` | 不变,每模块一份,照旧提交 |
| 项目锁 `~/.jeno/locks/<sha(realpath)>` | 不变;编排时逐模块取锁 |
| 严格可见性 | 不变(替换只改字节来源) |
| `--offline` | 语义不变;兄弟模块少一次网络需求 |
| `--locked` | 关闭本地替换;build/test/run/classpath/package/bundle/verify 只消费 lock + store,info/tree/why 也隐藏 local 标记 |
| `jeno cache` | 不变;工作区不产生新的全局目录 |
| 深度预算 | 不变;看锁里的图,与字节来源无关 |
| `[scripts]` 的 `JENO_CLASSPATH` | 跟随替换 |

## 9. 为什么不是另外两种做法

**Cargo 式:工作区共享一个锁** —— 语义更好(全工作区单版本),但锁的粒度从"每项目"
变成"每工作区",模块独立可用性下降。留作以后的可能性。

**把 `path = "../core"` 写进 `jeno.toml`** —— 拒绝:`jeno.toml` 是提交进仓库的,
路径会变成机器相关,正是 F1 刚修掉的病。

## 10. 已决问题(维护者 2026-11-22)

| # | 结论 |
|---|---|
| Q1 版本是否必须相等 | **不要求**。不同模块各自迭代;相同或不同都允许,只在不同时给一行信息 |
| Q2 根目录是否编排打包 | **允许**,也允许 `--module` 只打包一个。打包与发布正交,不做强制 |
| Q3 work 文件是否提交 | **不提交**(本地文件)。git 由用户管;Jeno 提供 `jeno init --ws` 生成它 |
| Q4 版本目录 | **不做**。概念越多越难用 |

## 11. 验收标准(实现时照此写测试)

1. A→B 声明;B 构建后,A 的 `jeno classpath` 含 `B/target/classes`,不含 store 里的 B jar。
2. B 未构建 → A 的 `build` 报 `run jeno build in <path> first`,exit 1。
3. B 的 classes 版本戳与 `jeno.toml` 不一致 → 报错(旧产物)。
4. 本地版本与锁不同 → 构建成功,输出含一行 `core: local 1.2.1, locked 1.2.0`。
5. 根目录 `build` 按拓扑序;成环 → 报错并列出环。
6. 根目录 `package` / `bundle` 一次处理全部模块;`--module apps/web` 只处理一个。
7. `publish` 上传普通 `package` 的 jar(只含本项目 classes),不受替换影响,也不打 note。
8. `tree` / `info` 对命中的行显示 `(local: <path>)`。
9. 根目录 `add` / `run` 无 `--module` → 报错要求给一个(而不是"禁止")。
10. 无 `jeno.ws.toml` 时,所有命令的输出与今天逐字节一致。
11. `jeno init --ws` 能扫描出子目录里的模块并写出文件;已存在时需 `--force`。
