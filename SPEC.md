# Jeno 规范（SPEC）：文件与 CLI 契约

状态:现行;最后核对 2026-11-24

**SPEC 是规范;DESIGN 是理由;冲突以 SPEC 为准。** 本文定义文件格式、CLI 契约、发行物布局与
Maven 解码范围,是实现与验收的依据;取舍与替代方案见 [DESIGN.md](DESIGN.md)。

总原则:**拒绝式解析**。任何未在本 spec 中定义的节、键、值形态、语法糖 → 立即报错。
schema 封闭,拼写错误(`[dep]` ≠ `[deps]`)不会静默失效。

---

## 0. 四个文件

**名称**：本工具曾用前一代名称；旧文件、旧 manifest 前缀与旧 `[repos] type` 不被读取，命令会给出改名/重发布提示（集中实现见 `LegacyNames`，行为见 §6）。旧 lock 版本仅作为一次性迁移输入。

| 文件 | 谁写 | 谁读 | 提交版本库 |
|---|---|---|---|
| `jeno.toml` | 人 | Jeno | 是 |
| `{artifact}-{version}.jeno.toml`(描述符) | `jeno publish` 生成 | Jeno(消费方解析时) | 随发布物 |
| `jeno.lock` | Jeno | Jeno | 是 |
| `jeno.ws.toml` | `jeno init --ws` 或人 | Jeno | **否**(本地文件,§5) |

---

## 1. TOML 子集文法

> 唯一实现:freeway-commons `com.jujin.freeway.commons.toml`(DESIGN D14)——jeno.toml、描述符、jeno.lock 与 freeway 的 `application.toml` 共用一份解析器。

```
document      = *( ws / comment / table / array-table / keyval )
comment       = "#" *( 任意非换行字符 )
table         = "[" dotted-key "]"                  ; [deps] [deps-dev] [deps-api] [limits] …
array-table   = "[[" dotted-key "]]"                ; 仅 jeno.lock 使用
keyval        = key ws "=" ws value
key           = bare-key / quoted-string
bare-key      = 1*( A-Z / a-z / 0-9 / "_" / "-" )
quoted-string = 基础字符串(作键时容纳 "group:artifact" / "group/name")
value         = basic-string / integer / boolean / string-array
string-array  = "[" ws basic-string *( "," ws basic-string ) [","] ws "]"
```

支持与限制:

- 基础字符串转义:`\b \t \n \f \r \" \\ \uXXXX`
- **不支持**(出现即报错):多行字符串、字面字符串(`'...'`)、内联表、点键 keyval(`a.b = 1`)、日期/时间类型
- integer:十进制,64 位
- 同一 key 重复定义 → 报错;同一 key 同时出现在普通表与数组表 → 报错

---

## 2. jeno.toml

### 2.1 节与字段(closed schema)

**[project]**

| 字段 | 类型 | 必填 | 规则 |
|---|---|---|---|
| `name` | 字符串 | 是 | `^[a-z][a-z0-9-]*$`(用作 Jeno 原生发布的 artifact 名) |
| `group` | 字符串 | 否 | Jeno native namespace,不承载 Maven groupId 语义;不强制反向域名,`jujin8` 与 `com.jujin8.freeway` 都合法。设置后 native 坐标是 `group/name`:group 进入仓库路径、descriptor 坐标和 lock id;未设置时保留裸名坐标。点号在物理路径中转为目录分隔符。Jeno 只发布 native 布局,不生成 Maven 坐标或 POM |
| `version` | 字符串 | 是 | Jeno 原生发布时必须 semver(§2.4) |
| `main` | 字符串 | 否 | 主类全名。`jeno run` 缺参时的入口;`jeno package` 写进 MANIFEST 的 `Main-Class`;`jeno bundle` 写进 launcher |
| `summary` | 字符串 | 否 | 一句话说明。写入发布描述符,由 `jeno info` 展示 |
| `homepage` | 字符串 | 否 | 项目主页,**必须 `https://`**。写入描述符 |
| `license` | 字符串 | 否 | SPDX 标识符(`Apache-2.0`、`MIT`)。写入描述符 |

**[java]**

| 字段 | 类型 | 必填 | 规则 |
|---|---|---|---|
| `version` | 整数 | 否 | 目标 major 版本。编译:`javac --release N`(主码与测试码同目标);要求当前 JDK major **>= N**,否则构建失败。缺省 = 不设限 |

> 注:Jeno 自身基于 Freeway(JDK 25+),运行 Jeno 需要一个 ≥25 的 JDK;用户项目可通过 `--release` 目标更低版本。

**[deps]**

依赖节统一使用 **deps 前缀 + 后置限定词**:

```text
[deps]       生产依赖(主语)
[deps-dev]   测试依赖(限定词在后)
[deps-api]   导出 API 的直接依赖(限定词在后)
```

这是命名规则,不是嵌套关系。`[dev-deps]` 已不再接受,解析器会给出改名到
`[deps-dev]` 的迁移错误。旧的仓库分组表 `[deps.<repo>]`、`[deps-dev.<repo>]`
也已移除;仓库来源用值形态 `repo:version` 表达。

key = 坐标,value 形态决定物种:

| 值形态 | 物种 | 要求 |
|---|---|---|
| `"1.2.3"` | central | 版本字符串非空、无空白;**禁止 version ranges**(`[1.0,2.0)`)。key 为 `group:artifact` 或 `group:artifact:classifier`(classifier 形如 `tests`、`linux-x86_64`);classifier 是身份的一部分(`group:artifact:classifier`),URL 为 `artifact-version-classifier.jar`,metadata 仍用主 `artifact-version.pom`。Maven `<type>test-jar</type>` 映射为 jar + classifier `tests`;生产方 test scope 依赖不传递 |
| `"corp:1.2.3"` | 命名仓库 | 只查 `corp` 这个仓库,**不回退**;`corp` 必须在 `[repos]` 里声明(否则报错并列出可用仓库名);版本规则与 central 相同(非空、无空白、禁 ranges/snapshot)。若 `corp` 是 Maven 布局 → 读 pom;若是 Jeno layout 仓库 → 读描述符(见下) |
| `"gh:owner/repo@tag"` | Jeno 原生 | tag 为可选 `v` 前缀 + semver;展开规则见 §2.2 |
| `"https://<jeno-repo-base>/@1.2.3"` | 绝对 Jeno 原生 source | key 是 native coordinate(`group/name`;未分组时是裸名),URL base 必须是网络 Jeno 仓库,末尾 `@version` 是 semver;不需要消费者声明同名 alias。私有网络 `http://<literal-ip>/…/@1.2.3` 同样允许 |
| `"maven:https://<maven-repo-base>/@1.2.3"` | 绝对 Maven source | key 是 `group:artifact[:classifier]`,URL base 必须是网络 Maven 仓库,末尾 `@version` 是 semver;descriptor-safe,不需要 repository alias。网络私有 `http://<literal-ip>/…/@…` 同样允许;`maven:local:` 不允许写进 descriptor |
| `"https://…/x.jar"` | 裸 URL(叶子) | 必须 https、以 `.jar` 结尾 |

**Jeno 原生 `:tests` 伴生变体**:key 为 `<native coordinate>:tests`(例如
`"widget:tests"` 或 `"jujin8/widget:tests"`),value 形态与对应 Jeno 原生物种相同
(`gh:owner/repo@tag`、命名 Jeno 仓库的 `repo:semver`、绝对 native source)。仅允许出现在
`[deps-dev]`;id 为 `<coordinate>:tests`,下载 jar 为 `<name>-<version>-tests.jar`,metadata
复用同版本主描述符 `<name>-<version>.jeno.toml`(gh: 为 release 的 `repo-<version>.jeno.toml`)。
解析时隐式带入同版本主 jar 作为伴生兄弟根(同 scope, depth = 1,不算 declared);tests jar 与
主 jar 都在测试 classpath 上(MAIN 若另行声明则主 jar 为 MAIN)。生产方 `[deps-dev]` 不传递。
描述符 `[deps]` 不允许该变体。Maven `group:artifact:tests` 语义保持不变,两者靠 value 形态区分。

**Jeno-native 仓库**(推荐结构化):
`[repos.mine]` 省略 `type` 即 Jeno layout,`url = "https://repo.example/"` 或本地 `url = "../vendor"`。
仓库声明只接受结构化 `[repos.<name>]` 表;旧字符串声明(`mine = "https://…"`、
`mine = "jeno:local:…"` 等)已移除,读到即报可执行的迁移错误。
发布物三件套位于 `<base>/<group path>/<name>/<version>/` 下(`<name>` = 发布方
`[project].name`;group 中的点号转为路径分隔)。设置 `[project].group` 后 native 坐标是
`group/name`;未设置时保留旧的 `<base>/<name>/<version>/` 裸名布局。传输可以是 HTTPS、
字面私有网络 HTTP(LAN 专用)或本地目录
(`~` 展开、相对路径相对项目根;`jeno publish local:<dir>` 直接写入)。
依赖写成 `"<group>/<name>" = "mine:<semver>"`(未分组时是裸名)；元数据取自同目录的
`.jeno.toml` 描述符,key 的短名和 group 必须与描述符 `[project].name` / `[project].group` 一致
(由 `DescriptorReader` 校验)。描述符里的裸名+裸版本
指向同一仓库的兄弟工件(描述符只写事实,不写仓库规则)——**这条兄弟规则仅适用于从 Jeno layout
仓库取到的描述符**;从 `gh:` 取到的描述符里写裸名不会变成同仓库,仍按 Central 坐标报错。
`http://` 只接受**字面私有网络地址**(localhost/127/8、10/8、
172.16-31、192.168/16、169.254/16、IPv6 ::1/fc00::/7/fe80::/10),公网 http 与主机名一律拒绝;
store 索引与 `--offline` 行为不变。

**absolute native source** 用于 descriptor/消费方无法共享发布方 `[repos]` alias 的场景：

```toml
[deps]
"jujin8/freeway-commons" = "https://dzb.github.io/freeway/@2.0.2"
```

这不是一个字面 GET 的 URL；实际布局仍是：

```text
https://dzb.github.io/freeway/jujin8/freeway-commons/2.0.2/
  freeway-commons-2.0.2.jeno.toml
  freeway-commons-2.0.2.jar
  freeway-commons-2.0.2.sha256
```

最后一个 `@` 前的部分是 repository base，之后是 semver version。裸 URL 叶子（`.jar`）和这一形态不会混淆。
本地 Jeno 来源(`[repos]` 的本地目录)不能作为 absolute native source 写进 descriptor；
它仍只能在发布方 manifest 中通过 `[repos]` alias 表达，或作为同仓库 sibling。

Native coordinate（`group/name`，未分组时是裸名）在一个解析闭包内唯一；两个不同 source
提供同一 coordinate 是硬冲突。短名相同但 group 不同可以共存。Native descriptor 的依赖是硬依赖,不表达 Maven
exclusions/optional/classifier/platform variant;需要这些语义时应使用 Maven 依赖或
从发布源修正 native descriptor。

**歧义规则**(无例外):

1. `gh:`、`maven:` 与 `https://` 前缀**先**匹配。`maven:https://…/@version` 是 absolute Maven source;
   `https://` 值再按形状区分:以 `.jar` 结尾是裸 URL 叶子;最后一个 `@` 后是 semver 且 URL 部分是
   网络 Jeno repository 时,是 absolute native source;其余 `https://` 值报错。私有网络 `http://`
   只接受 absolute native/Maven source 形状。
2. 其余值,若冒号前是**已声明**的仓库名(且冒号后非空),按「命名仓库」解析;声明了却没写对名字、
   或名字未声明 → 报错并列出可用仓库名(不默默当成 central 版本)。不匹配仓库名形式的(例如
   `1.2.3`)仍是 central 版本。

`gh` 与 `gitee` 是保留的仓库名:`[repos.gh]` / `[repos.gitee]` 直接报错。
`gh:` 是物种前缀;`gitee:` 虽已移除,但它的值必须继续产出迁移错误,不能被一个同名仓库静默接管。
`local` / `http` / `https` / `file` 不保留。

> **`gitee:` 已移除(2026-11-22)**:Gitee 的 release 附件即使匿名下载也要令牌,违反“零配置”原则。
> 替代写法:直接写 release jar 的 `https://…jar` 叶子,或发布到自己的主机并在 `[repos]` 声明后用
> 值形态引用。遇到 `gitee:` 会报错并给出这两种写法。

- 仓库分组表 `[deps.<repo>]` / `[deps-dev.<repo>]` 已移除;出现即报错并提示改用 `repo:version`
- 命名仓库必须先在 `[repos]` 中声明,值形态中的仓库名未声明 → 报错

**[deps-api]** — 导出的 API 依赖标记(可出现在 jeno.toml 与 Jeno-native 描述符)

`[deps-api]` 不是另一张依赖声明表,而是对 `[deps]` 中已有直接依赖的**API
可见性标注**:

- 每个条目必须与 `[deps]` 中的同 id 声明逐字段完全一致(相同 source/species/version/tag)
- `[deps]` 必须在源文件中物理地出现在 `[deps-api]` 之前;没有前置 `[deps]` 直接报错
- 不允许把 `[deps-dev]` 或 processor 标成 API;API 只表达消费者编译可见性
- 发布的描述符携带同样的 `[deps-api]` 标记
- 消费者编译 classpath = 自己的 MAIN 声明 + 沿显式 API 边可达的闭包;
  普通 transitive implementation 依赖仍只进 runtime classpath
- Maven POM 没有 API/implementation 区分,不会自动推断;需要导出的 POM 依赖由作者
  在自己的 Jeno manifest/描述符中显式声明

**[deps-dev]** — 仅测试可见的依赖(Cargo `dev-dependencies`、uv `[dependency-groups]` 先例)

独立顶层节,命名遵循“依赖在前、修饰在后”。声明规则与 `[deps]` **完全一致**
(同样的物种形态、同样的值形态来源、同样的精确版本约束),差别只在可见性:

| 面 | `[deps]` | `[deps-dev]` |
|---|---|---|
| 编译可见性(strict visibility) | ✅ | ❌ 从不出现在 javac 参数 |
| `jeno run` 运行时 classpath | ✅ | ❌ |
| `jeno package` / `jeno bundle` 产物 | ✅ | ❌ |
| 发布描述符(传播给消费者) | ✅ | ❌ **绝不外泄** |
| `jeno test` 编译与运行 classpath | ✅ | ✅ 这就是它存在的理由 |
| jeno.lock | ✅ 行无 scope | ✅ 行带 `scope = "dev"` |
| 深度预算 / 跨 major 冲突检测 | ✅ | ✅ 同等对待 |

- 同一个 id 同时出现在 `[deps]` 与 `[deps-dev]` → 报错(一个声明一个作用域)
- 传递性作用域:仅从 `[deps-dev]` 可达的工件一律 `dev`;既能从 `[deps]` 也能从 `[deps-dev]` 可达的
  工件为 `main`(**生产用途胜过测试用途**——同 Cargo 规则)
- 读兼容:jeno.lock 中缺省 `scope` 即 `main`,所有 `[deps-dev]` 之前的锁文件原样可读

**[repos]**

每个仓库是一张子表,**类型决定布局**:

```toml
[repos.corp]          # Maven 是显式例外
type = "maven"
url = "https://nexus.corp/"

[repos.mine]          # 缺省 type = jeno;同一台静态主机也可以是 Maven
url = "https://my.host/"

[repos.vendor]        # 裸路径 = 本地目录(~ 与相对项目根均可);缺省 Jeno
url = "vendor"
```

| 字段 | 规则 |
|---|---|
| key | 仓库名,`^[a-z][a-z0-9-]*$` |
| `type` | `maven` \| `jeno`(封闭枚举;**缺省 `jeno`**) |
| `url` | `https://…`、私有网络内的 `http://<literal-ip>…`(不做 DNS;公网/主机名 http 拒绝)或文件系统路径。以 http 开头即 URL,否则即目录 |
| `insecure` | 可选布尔,缺省 false。仅允许 `type = "jeno"` 且 `url` 为私有网络 `http://…`;显式允许 `JENO_PUBLISH_TOKEN` 发往这一仓库的明文连接。HTTPS/本地目录/maven 布局不得设置 true |

| 布局(由 `type` 决定) \ 位置(由 `url` 决定) | 网络(https 或私有 http) | 本地路径 |
|---|---|---|
| **`type = "maven"`** | `https://host/…` 或 `http://192.168.1.39/…` | `url = "vendor"` |
| **`type = "jeno"`** | `url = "https://host/"` 或私有 `http://…` | `url = "vendor"` |

布局是声明的属性,不是 URL 的属性:同一台 https 主机可以装任一布局,所以结构化表用 `type`
表达布局,不能从 URL 前缀猜。**未写 `type` 时默认是 Jeno-native layout;Maven 必须显式写
`type = "maven"`。** 子表里只允许 `type`、`url`、`insecure` 三个键,未知键报错(带
`file:line:column`)。`insecure` 是仓库级写入策略,不进入锁的 `source` 声明原文。

旧字符串声明已移除。现在只接受结构化 `[repos.<name>]` 表;`type` 缺省为 Jeno,
Maven 必须显式写 `type = "maven"`。

查找顺序:**互不回退**——值形态 `repo:version` 只查对应仓库,裸版本只查 Central。
`local:` 仓库是活动路径源:jar/POM/描述符按当前磁盘文件读取,build/classpath 直接使用本地文件;v5 锁的本地行必须省略 `sha256`/`meta-sha256`,因此重新打包本地 jar(时间戳/顺序变化)不会改写任何消费方的 `jeno.lock`。远程仓库仍逐字节钉定;需要锁字节能审计的发布应使用远程仓库。

**[limits]**

| 字段 | 规则 |
|---|---|
| `max-depth` | 整数,可选,范围 1–255,**缺省 2**(默认即哲学)。0 与负数 → 报错 |

**[overrides]**

- key = 依赖 id(引号字符串:Maven `group:artifact`、Jeno native `group/name`、GH/repo name 或 URL name),value = 版本字符串
- central 物种:任意 Maven 版本字符串;Jeno 原生物种:必须 semver;URL 物种无版本概念 → 其 id 出现在此 → 报错
- 语义:MVS 之上的显式钉定——收敛时该 id 直接取 override 版本,忽略其他来源的版本约束;跨 major 硬冲突在 override 应用**之后**检查(它是合法出口)
- 解析后闭包中不存在该 id → 告警(提示清理残留声明)
- 被 override 的 id 必须在 `jeno tree` / `jeno why` 输出中标注：人类行追加 `, pinned`，JSON 为布尔 `pinned`（与版本无关，同版本 override 也标）
- 可与 `[deps]`/`[deps-dev]` 中的 id 同键,但版本必须**逐字节相同**;不一致报
  `declared at X but pinned at Y in [overrides] — make them the same`;同版本时 override
  负责把该版本统一到所有传递路径
- value 为 version ranges → 报错(与 deps 一致)

**[exclusions]** — 声明级排除(Maven `<exclusions>` 等价物)

```toml
[exclusions]
"com.alipay.sdk:alipay-sdk-java" = ["dom4j:dom4j", "org.bouncycastle:bcprov-jdk15on"]
```

- key = 已在 `[deps]`、`[deps-dev]` 或 `[build].processors` 中声明的依赖 id(必须存在于声明中,否则报错并列出已声明 id)
- value = 字符串数组;每项是 `group:artifact`,任一侧可写 `*` 通配(如 `*:slf4j-api`、`org.example:*`、`*:*`);不写 classifier(排除该 artifact 的全部 classifier)
- 语义:与 Maven 在依赖上声明 `<exclusion>` 相同——从该根依赖的整棵传递子树上移除匹配的坐标;按路径生效,其他路径仍可引入同一库
- 根依赖本身被 `[replacements]` 替换时,排除集仍按键(用户写下的声明 id)作用于替换目标的子树;匹配对象是替换后的有效坐标
- 归解析规则,只属于消费方 `jeno.toml`,不进入发布描述符

**[replacements]** — 坐标替换(换 artifactId / groupId,而非仅换版本)

```toml
[replacements]
"dom4j:dom4j" = "org.dom4j:dom4j:2.2.0"
"org.bouncycastle:bcprov-jdk15on" = "org.bouncycastle:bcprov-jdk18on:1.87"
# 可选:前缀是 [repos] 中 type = "maven" 的仓库名
"com.example:old" = "corp:com.example:new:1.2.3"
```

- key = 被替换的 Maven 坐标 `group:artifact[:classifier]`;value = `group:artifact:version`(缺省 Central)或 `repo:group:artifact:version`(`repo` 必须是 `[repos]` 中声明的 `type = "maven"` 仓库)
- 语义:图中任何需要 `key` 的边(直接声明或传递依赖)都替换为 value 声明的坐标与固定版本;**旧坐标不再进入图、锁文件或 classpath**,新坐标的 POM 原样展开(其自身依赖、深度预算、排除集照常生效);位置与深度沿用被替换的边
- 被替换的直接声明仍视为直接依赖(进入编译 classpath);替换链会展开到最终坐标,成环报错
- 固定版本一致性:target id 同时被 `[deps]`/`[deps-dev]`/`[build].processors` 声明或被 `[overrides]` 钉定时,版本必须逐字节相同,否则报 `make them the same`;`[replacements]` 的旧 key 不能再出现在 `[overrides]`(应钉替换目标);`key` 与 target 坐标相同时报错并提示改用 `[overrides]`
- 多个旧坐标指向同一 target 时版本/来源必须一致;解析后不存在的旧坐标不报错
- 被替换进入图的 artifact 在 `jeno tree` / `jeno why` 中人类行追加 `, replaced`,JSON 为布尔 `replaced`(由替换进入时为 true),并可带 `replacedFrom` 数组列出旧坐标;`jeno why <旧坐标>` 提示已被替换为哪个坐标
- 归解析规则,只属于消费方 `jeno.toml`,不进入发布描述符

**[scripts]**

- key = 任务名,value = 命令字符串
- 执行方式:经系统 shell(`sh -c`),工作目录 = 项目根,与 npm scripts 一致
- `jeno run <script-name>` 优先于 `<main-class>`:先查 [scripts],命中则执行脚本;未命中才走 java 主类路径
- **注入环境变量**(脚本据此启动项目,无需自己拼 classpath):

  | 变量 | 值 |
  |---|---|
  | `JENO_CLASSPATH` | `target/classes` + 闭包中所有 MAIN jar,path-separator 连接。缺 build 产物或 jeno.lock 时不设置(脚本仍运行) |
  | `JENO_HOME` | 项目根目录的绝对路径 |

  例:`launch = "java -cp \"$JENO_CLASSPATH\" com.example.Main"`
- **额外参数**以位置参数传入:`jeno run task a b` → `sh -c "<command>" task a b`,命令里用 `"$1"` `"$2"` 取值(第一个操作数是 shell 的 `$0`,被脚本名占位)
- 脚本退出码即 `jeno run` 的退出码

**[build]**

| 键 | 类型 | 规则 |
|---|---|---|
| `parameters` | 字符串数组 | 追加到 javac 的旗标,如 `-parameters`(freeway 系 BeanIntrospector 依赖参数名) |
| `processors` | 字符串数组 | 注解处理器坐标 `group:artifact:version`(版本必填——处理器是构建工具,不是由消费者选版本的库)。解析进同一张锁图;处理器根的**完整闭包**都标 `processor = true`,只进 `javac -processorpath`,不进编译 classpath、运行闭包或发布描述符。共享工件(同时被 `[deps]` 引用)仍保持 main scope,照常留在编译 classpath,同时进入 processor path |
| `resources` | 表(目标前缀 → 源目录) | 额外构建输入目录(如外部生成的前端 `dist`),声明为 `[build.resources]` 子表:key 是产物内相对目标前缀,value 是相对项目根(或绝对路径)的源目录。构建时源目录下的普通文件按原相对路径并入同一 staging,与 `src/main/resources` 一起原子发布到 `target/classes`(声明顺序在标准资源之后,冲突时后者覆盖);源目录不存在或目标前缀含 `..`/绝对路径/非法字符 → 构建/解析失败。源目录内的删文件会在下次构建时从产物消失。`jeno build --json` 的 `resourceCount` 同时统计标准资源与声明资源 |

缺省 = 空数组/空表;未知键 → 报错

**[test]**

| 键 | 类型 | 规则 |
|---|---|---|
| `include` | 字符串数组 | 只编译/运行匹配的测试源;`*` 匹配任意字符;空 = 全部 |
| `exclude` | 字符串数组 | 跳过匹配的测试源;排除优先于包含 |
| `jvmArgs` | 字符串数组 | 追加到 fork 测试 JVM 的 `java` 命令行(`-cp` 之前),用于 `-javaagent`、`-D`、内存等 JVM 参数 |
| `env` | 表(字符串→字符串) | 注入 fork 测试 JVM 的环境变量;名称非空、不含 `=` 或控制字符;空值合法 |
| `includeTags` | 字符串数组 | 只运行带其中任一 JUnit `@Tag` 的 Jupiter 测试;空 = 不过滤 |
| `excludeTags` | 字符串数组 | 跳过带其中任一 JUnit `@Tag` 的 Jupiter 测试;排除优先于包含 |
| `rerunFailing` | 整数 | 失败测试最多重跑次数,0–10,缺省 0(不重跑)。只重跑失败的用例;重跑通过后该用例按通过记录一次,重跑耗尽仍失败则失败一次 |

`include`/`exclude` 匹配对象是文件名或相对路径(surefire 的 `*Slow*` 写法可用)。

`jeno test` 支持以下筛选/重跑参数(会透传到每个模块;`--json` 同样适用):

- `--test <pattern>`(可重复):只运行匹配的测试;`pattern` 为测试类名或类名 glob(`*`),或 `ClassName#method` 精确到方法(`#` 后支持 `*`)。由 fork 内的测试过滤器同时作用于 `@JenoTest` 与 Jupiter;多个 `--test` 为并集
- `--exclude-test <pattern>`(可重复):跳过匹配的测试;优先级高于 `--test`
- `--tag <tag>`(可重复):只运行带任一标签的 Jupiter 测试;给出时覆盖 `[test].includeTags`
- `--exclude-tag <tag>`(可重复):跳过带任一标签的 Jupiter 测试;追加到 `[test].excludeTags`
- `--rerun-failing <count>`:失败测试最多重跑次数,0–10;给出时覆盖 `[test].rerunFailing`
- 未知选项或非法参数 → exit 2;`--test`/`--exclude-test` 的类名匹配接受全限定名,也接受不含 `.` 时的简单类名

`jvmArgs` 按声明顺序原样放在 fork 测试 JVM 的 `java` 命令行中、`-cp` 之前(JVM 旗标,
不是程序参数);`env` 在继承的进程环境上覆盖注入,`JENO_COLOR=never` 仍由 Jeno 在最后
设置以保证机器输出稳定。Jeno 不内建字节码插桩/报告引擎,但提供原生 `jeno coverage`
命令驱动配置好的外部工具(见 `[coverage]`),也保留这两个键作为其他外部测试工具的通用接缝;
相对路径继承 Jeno 进程的工作目录解析(单项目在项目根目录运行时即项目根目录,
workspace 根目录编排时为该根目录)。例:用 `-javaagent` 挂
JaCoCo 并在 `[test.env]` 注入测试环境(如 `JJ_HOME`):

```toml
[test]
jvmArgs = ["-javaagent:tools/jacoco/org.jacoco.agent-0.8.16-runtime.jar=destfile=target/jacoco.exec"]

[test.env]
JJ_HOME = "target/test-home"
```

**[coverage]** — `jeno coverage` 原生命令的配置

| 键 | 类型 | 规则 |
|---|---|---|
| `agent` | 字符串,必填 | JaCoCo agent jar 路径(相对项目根或绝对路径) |
| `cli` | 字符串,必填 | JaCoCo CLI jar(`org.jacoco.cli-...-nodeps.jar`)路径 |
| `exec` | 字符串,可选 | 覆盖率数据文件,缺省 `target/jacoco.exec` |
| `report` | 字符串,可选 | 报告输出目录,缺省 `target/coverage`(生成 `jacoco.xml`、`jacoco.csv`、`html/`) |
| `minLines` | 整数百分比,可选 | 行覆盖率门限 0–100,缺省 0 |
| `minBranches` | 整数百分比,可选 | 分支覆盖率门限 0–100,缺省 0 |

`jeno coverage` 先删除旧 `exec` 并在 `target/classes` 存在前提下运行项目测试(通过
`TestCommand` 附加 `-javaagent:<agent>=destfile=<exec>`;若 `[test].jvmArgs` 已挂同一 agent
jar,则替换其参数避免重复挂载),再用 `java -jar <cli> report ...` 生成报告,最后由 Jeno 自己
解析 XML 报告的 report-level `LINE`/`BRANCH` 计数器并执行门限:`--skip-tests` 跳过测试步骤
(复用已有的 `exec`,CI 中可接在 `jeno test` 之后)。任一测试失败、报告生成失败或低于门限
→ exit 1;通过 → exit 0;`--json` 输出 `lines`/`branches` 的 covered/missed/percent/min、
`passed` 与报告路径。

**[toolchain]**

标签过滤通过 JUnit Platform `TagFilter` 作用于 Jupiter 测试(`@JenoTest` 不受标签过滤影响);
`includeTags` 与 `excludeTags` 同时存在时两者都生效(先包含过滤,再排除),被过滤掉的测试
不进入 JUnit XML 报告。

**[toolchain]**

| 键 | 类型 | 规则 |
|---|---|---|
| `jars` | 字符串数组 | 测试/构建工具链工件的 id 清单。每个 id 必须已出现在 `jeno.lock` 的闭包中;不得重复。 |

这是**packaging metadata,不是依赖作用域**:

- 不参与 `Resolver`,不改变 strict visibility、`[deps-dev]` 语义或 lock 解析;
- `jeno bundle` 永不把这些 id 合并进 launcher jar;
- `jeno bundle --toolchain` 把它们原样复制到 `lib/toolchain/`(本地 workspace 替换时打包对应 classes),默认不带;
- `jeno lock` 后发现 id 不在锁图 → `bundle` 报错并提示重新 `jeno lock`;
- 清单里的工件可以来自 MAIN、DEV 或 PROCESSOR 的锁闭包;PROCESSOR 不会被合并进 launcher jar,但列入清单且带 `--toolchain` 时会复制到 `lib/toolchain/`。

未知节、未知键 → 报错。

### 2.2 值形态展开(Jeno 原生)

```
gh:{owner}/{repo}@{tag}
  → https://github.com/{owner}/{repo}/releases/download/{tag}/{repo}-{version}.jar
  → 及同名 .jeno.toml 与 .sha256
```

`{version}` = tag 去 `v` 前缀。

> `gitee:` 曾在 2026-11-21 按同样的形状实装,2026-11-22 移除:附件匿名下载返回 403(需 Bearer
> 令牌),与“声明即用”相悖。需要 Gitee 上的构件时,写裸 URL 叶子或在自建主机上用 `[repos]`。

### 2.3 深度预算(语义,细节见 DESIGN.md §4.2)

- compile/runtime 闭包计入预算；`test-scope` 指 **Maven pom 的 test/provided/system scope**(解码时即丢弃,不进图)
  Jeno 自己的 `[deps-dev]` **同等计入预算**(它就是 `[deps]` 的另一个可见性分组,不是 scope 豁免)——见 §2.1 对照表
- MVS 收敛后的最终图上计数;**深度 = 从声明根出发的最长引入路径**(预算的真意是暴露最深的链——最短路径会被旁路掩盖);**依赖环 = 硬错误**(环让"最深链"无定义,与根治依赖地狱同向)
- 超限 → 硬错误;出口 = 替换库 / exclude / 调大 max-depth;**无豁免机制**

### 2.4 版本规则与排序(语义感知 MVS)

- central 物种:任意 Maven 版本字符串;排序采用 Maven `ComparableVersion` 语义
- Jeno 原生物种:tag 去 `v` 前缀后必须 semver(`X.Y.Z`,可带 `-prerelease`);`jeno publish` 时校验
- **MVS 收敛规则:**
  - 同 id 同 major → 取最大版本,与声明顺序无关
  - 同 id 跨 major(Jeno 原生物种)→ **硬冲突报错**,错误信息给出完整引入路径;出口 = 统一版本或 `[overrides]`(§2.1)。理由:跨 major 静默取大会让低 major 使用方运行期炸 `NoSuchMethodError`——正是 Jeno 要根治的沉默地狱
  - central 物种 best-effort:版本形如 semver 时按 major 规则;非 semver 形态(如 `2023.01`、`30.0-jre`)退回全局 max-wins
- version ranges(`[1.0,2.0)`)在 pom 解码与 jeno.toml 中均报错(拒绝式解析)
- **retract 跳过**:描述符 `[retract]` 声明的版本(§3.4)不参与"取最大";消费方显式钉定被撤回版本 → 允许但输出告警(显式选择优先于作者撤回)

---

## 3. 描述符 `{artifact}-{version}.jeno.toml`

仅用于 **Jeno 原生物种**(Maven-layout 仓库的元数据是 pom,不用描述符)。
发布产物三件套:`{name}-{version}.jar` + `{name}-{version}.jeno.toml` + `{name}-{version}.sha256`。

### 3.1 字段(closed schema)

```toml
[project]
name = "mylib"            # 必填;必须与文件名 artifact 段一致,否则报错
group = "jujin8"          # 可选;native namespace,坐标变为 jujin8/mylib
version = "1.2.0"         # 必填;必须与文件名 version 段一致,否则报错
summary = "..."           # 可选;一句话说明这个库是做什么的(供 jeno info 展示)
homepage = "https://..."  # 可选;必须 https;项目主页
license = "Apache-2.0"    # 可选;SPDX 标识符

[java]
version = 21              # 可选;语义同 §2.1 [java]

[deps]                    # 可选;物种仅限 central / gh: / absolute Jeno source / URL
"com.example:foo" = "1.2.3"
"jujin8/freeway-commons" = "https://dzb.github.io/freeway/@2.0.2"

[deps-api]                # 可选;必须是 [deps] 中已有声明的 exact 副本
"com.example:foo" = "1.2.3"
```

### 3.2 禁止项(出现即报错)

`[repos]`、`[deps.<repo>]`、`[deps-dev]`、`[limits]`、`[scripts]`、`[overrides]`、`[replacements]`、`[exclusions]`、`[toolchain]`、任何未知节;
`[deps]` 与 `[deps-api]` 是允许的事实表。旧的 `[deps.<repo>]` 分组表一律拒绝。
描述符只携带主依赖:Jeno 原生 `:tests` 变体是消费方 `[deps-dev]` 的测试依赖,出现在描述符 `[deps]` 直接拒绝。
descriptor 可以携带 absolute native source（`https://…/@version`），但不可以携带仓库 alias、`[repos]` 或其他规则。

理由:仓库是消费方的配置;预算规则只有一份(消费方);scripts 只属于应用。**发布物里只有事实,规则只有一份。**

### 3.3 语义

描述符 `[deps]` 参与消费方闭包与深度预算,与消费方直接依赖同等对待。
`[deps-api]` 标记其中哪些依赖通过 API 闭包进入消费者的编译 classpath;普通
descriptor 依赖仍只进 runtime classpath。
descriptor 中的裸版本（`"gadget" = "0.9.0"`）仍是当前 descriptor 实际所在仓库的 sibling，
并从 descriptor 的 group 继承 namespace；需要跨仓库时必须写 absolute native source
（`"jujin8/freeway-commons" = "https://…/@2.0.2"`）。

`[project]` 的 `summary` / `homepage` / `license` 是**标识事实**:发布后不可变、不参与解析、
仅由 `jeno info` 读取展示。它们与 `[deps]` 同属"发布物里的事实",不是规则。

### 3.4 [retract](可选节,吸收自 Go modules)

```toml
[retract]
"1.2.0" = "引入 #121 回归,请用 1.2.1"
```

- key = 被撤回的 semver 版本,value = 理由字符串(必填,告警信息会引用它)
- 解析器在"取最大"时跳过被撤回版本(§2.4);消费方显式钉定被撤回版本 → 允许但告警
- 撤回是事后声明:`jeno publish` 发布某版本时,该版本自身不得出现在 `[retract]` 中;发布新版本可顺带撤回旧版本

---

## 4. jeno.lock

### 4.1 结构(closed schema)

```toml
# 由 Jeno 生成,提交进版本库,勿手改
# jeno-lockfile-version: 5
# v1-v4 的旧 marker 文件按旧 grammar 读取;未来 > 当前支持的版本直接拒绝
# api = true 只在通过显式 [deps-api] 边可达时出现
# processor = true 表示从 [build].processors 根可达（与 scope 正交；共享工件仍是 main）
[[artifacts]]
id = "com.example:foo"    # Maven: "group:artifact"; Jeno native: "group/name" or bare name
version = "1.2.3"         # URL 叶子无版本概念,写占位值 "url"
source = "central"        # "central" / "gh:owner/repo" / "url" /
                          # "https://…" (jeno-native,默认) / "local:…" (jeno local) /
                          # "maven:https://…" (Maven network) /
                          # "maven:local:…" (Maven local)
url = "https://…"         # 实际下载 URL。local: 仓库写为相对项目根的 file: 形式
                          # (如 file:vendor/com/…/x.jar),读取时按项目根展开;
                          # 路径落在项目根之外(如 local:/opt/repo)仍写绝对 file:///…;
                          # 旧的绝对 file:/// 锁行照旧可读
sha256 = "…"              # artifact 字节(jar),64 位十六进制;远程行必填,v5 本地仓库行必须省略
meta-sha256 = "…"         # 元数据字节(pom.xml 或描述符);URL 叶子与本地仓库行省略该字段
depth = 1                 # 实际深度,>= 1
scope = "dev"             # 可选:[deps-dev] 可达的工件。缺省 = main
                          #       另一取值 "processor"(仅从处理器根可达;§2.1 [build].processors)
api = true                # 可选;通过 [deps-api] 进入编译可见性的 API 闭包
processor = true          # 可选;从 [build].processors 根可达(闭包含共享 main 工件)
```

### 4.2 不变式

1. id 在闭包内唯一(MVS 单版本);同一 id 不得来自两个不同 source,同一 source 也不得以两个 id 重复出现
2. 远程行 sha256 与 meta-sha256 必为 64 位十六进制(URL 叶子无元数据,meta-sha256 缺省);**每次下载都强制核对,任一不匹配即失败**(release asset 可变风险由它们兜底;元数据变了依赖图就变了——go.sum 同时哈希 zip 与 go.mod 的先例)。v5 的 `local:` 仓库行是活动路径源,必须省略 sha256/meta-sha256,且本地仓库 source 必须搭配 `file:` URL(`file:` URL 也按本地行处理;读锁时拒绝本地仓库 source 搭配非 file URL,以及 v5 本地行携带 digest,避免 digest 存在与否改变语义);build 直接读取当前本地文件;v4 及更早的本地行仍按原 digest 钉定读取
3. url 必须 https;明文 http 仅限字面私有网络地址(localhost、127/8、10/8、172.16-31、192.168/16、169.254/16、IPv6 ::1/fc00::/7/fe80::/10),公网 http 与主机名拒绝
4. depth ≥ 1
5. 按 id 字典序输出(稳定 diff)
6. 一致性:lock 的依赖集合与 jeno.toml + 描述符闭包一致;不一致 → 拒绝 build/run,提示 `jeno lock`。`tree`/`why` 也以锁为权威:二者先读锁、再解析 manifest 只为补父子边,id/version/source/depth/scope/api/processor 任一不一致即 exit 1(至多 10 行差异,不输出图);无锁 → exit 1
7. 命中策略:lock 有效 → 直接采用(远程行 sha256 权威,不重新解析;本地行按路径实时读取);`jeno lock` **总是重解**并重写锁,
   `--check` 只比较
8. 当前 lock grammar 是 v5:裸 URL/local = Jeno,Maven 必须写 `maven:`;`processor` 字段跟踪处理器闭包;本地仓库行必须省略 digest,且本地仓库 source 必须使用 `file:` URL。v1/v2 只作为升级迁移输入;
   v3/v4 仍可兼容读取(无 `[build].processors` 时可直接使用),但不是当前写出的格式;新 lock 文件永不写
   `jeno:` 前缀
9. 兼容性:旧锁里 `source` 以 `gitee:` 开头的行,**读锁即报**可执行的迁移错误(gitee: 物种已移除),而不是留给下游命令各自报 URI 错误
10. 版本 marker:`# jeno-lockfile-version: 5` 是注释,不是 TOML key;新版对高于自己支持的版本直接拒绝。无 marker 的旧锁按 version 1 识别为迁移输入,并通过 `jeno lock` 重写为 v5;v1/v2 grammar 是迁移输入,v3 兼容读取。v3 锁没有 processor 闭包:项目仍有 `[build].processors` 时,build/test 必须报“lock 早于处理器闭包跟踪,请重跑 jeno lock”,不能静默漏处理器。v4 锁仍可读,本地行继续按旧 digest 钉定;`jeno lock` 后升级为 v5 的本地无 digest 行

---

## 5. `jeno.ws.toml`(工作区文件)

列出同一目录树里的若干模块,让彼此依赖时用本地的 `target/classes` 取代已发布的 jar,
并可声明 workspace 级任务入口。**只影响字节来源,不影响解析与锁**(设计记录见 `docs/workspace-design.md`)。

```toml
[ws]
modules = ["libs/core", "apps/web"]

[ws.tasks]
verify = "jeno lock --check && jeno test && jeno package"
```

### 5.1 字段(closed schema)

| 节 | 键 | 类型 | 规则 |
|---|---|---|---|
| `[ws]` | `modules` | 字符串数组,必填 | 相对本文件所在目录;每一项必须是一个**存在且含 `jeno.toml`** 的目录 |
| `[ws.tasks]` | 任务名 → 命令字符串 | 表,可选 | 任务名非空、不含控制字符;命令为非空字符串,经系统 shell(`sh -c`)在 workspace 根目录执行 |

- 没有其他节、没有其他键。任何未列出的节/键 → 报错(`拒绝式解析`)。
- 路径接受绝对路径,但生成工具总写相对路径(正斜杠、字典序)。
- `modules = []` → 解析错误:本 TOML 子集不支持空字符串数组(§1)。
  (`jeno init --ws` 扫不到模块时也会拒绝写文件——它不生成一个空工作区。)

### 5.2 语义

- **查找**:从当前目录向上找最近的 `jeno.ws.toml`;没有则按单模块工作(与本文档其余部分完全一致)。
- **显式指定/CI 来源**:`JENO_WS_FILE` 环境变量(或 `-Djeno.ws.file`)可指向任意外部 workspace 文件,优先于向上查找;workspace 根 = 该文件的父目录,`modules` 相对该父目录解析;文件不存在 → 报错。文件可以直接**提交**进仓库由 CI 使用,也可以在 CI 中运行 `jeno init --ws`(扫描 3 层内所有含 `jeno.toml` 的目录,跳过 `target`/`dist`/`node_modules`/`.git`/点目录,按路径字典序生成;或用位置参数显式给出模块列表)确定性**生成**。
- **根不能是模块**:同一目录同时含 `jeno.toml` 与 `jeno.ws.toml` → 报错。
- **重复**:两个条目指向同一 realpath → 报错;两个模块产出同一个 id → 报错。
- **拓扑序**:模块间的依赖关系推出执行顺序;成环 → 报错并给出环。
- **workspace 任务**:在 workspace 根目录执行 `jeno run <任务名> [args...]`,匹配 `[ws.tasks]` 后经 `sh -c "<command>" <任务名> <args...>` 运行,工作目录 = workspace 根;额外参数以 `$1`、`$2`… 传入;退出码即 `jeno run` 的退出码。注入环境变量 `JENO_WS_ROOT`(workspace 根绝对路径)与 `JENO_WS_FILE`(workspace 文件绝对路径)。任务名优先于 `--module` 路由之外的一切;根目录带 `--module <path>` 时仍按模块执行该模块的 `[scripts]`/主类;未知任务名或根目录无任务可跑时 exit 2 并列出可用任务。
- **提交**:文件可由团队提交进仓库(git 归用户管,Jeno 不写 `.gitignore`、不检查跟踪状态),也可由 CI 生成或由 `JENO_WS_FILE` 指定其他来源。
- **不参与发布**:发布物只描述已发布版本;本地 classes 的替换不写进锁、不写进描述符。

### 5.3 与锁的关系

`jeno.lock` 的格式与语义**完全不变**:每个模块仍各有一份锁,锁里仍是从仓库解析出来的
工件(远程行 sha256 权威;本地仓库行是活动路径源)。替换发生在装配 classpath 时,因此锁在任何机器上都一致。

---


## 6. CLI 契约

### 6.1 命令

23 个命令,以本表为准(`jeno --help` 只打印同一份清单的摘要)。

| 命令 | 契约 |
|---|---|
| `jeno init [--pom] [--ws] [--force] [paths...]` | 写 `jeno.toml` 骨架;`--pom` 从 `pom.xml` 迁移并逐条报告不可表达的事实——本地 parent 从 `relativePath` 读取,本地不存在时经 store 从 Central 读取远端 parent 与 `scope=import` 的 BOM(递归其 parent/嵌套 BOM,`--offline` 只用已缓存内容,深度上限 8);快照/私有仓库 BOM 不自动解析;`[java].version` 从 `maven.compiler.release`/`java.version`/`maven.compiler.target`/`source` 推导;`maven-compiler-plugin` 的 `annotationProcessorPaths` 迁到 `[build].processors`(版本按 POM 属性插值;同坐标的 provided 依赖不再写入 `[deps]`);`--ws` 写 `jeno.ws.toml`(§5;可提交进仓库或供 CI 生成/指定),此时 `paths...` 可显式指定模块目录。**工作区根目录拒绝 `init`/`--pom`/`--force`**(exit 1),`--ws` 仍可用 |
| `jeno add <key> [value] [--repo <name>]` | key: Maven `group:artifact`(Central)、native `group/name`、裸名(搜索)、`owner/repo@tag`(GitHub 原生简写)。value: `1.2.3`、`<repo>:1.2.3`、`gh:owner/repo@tag`、absolute native `https://repo.example/@1.2.3`、裸 `https://...jar`。无 value 时:`group:artifact`/裸名只查询,不写 `jeno.toml`(查询成功 exit 0);`--repo <name>` 读取该 named Jeno-native repository 的 `group/name` index 并列出版本;`owner/repo@tag` 会写入 `[deps]` 并重锁。prepare(解析/解析依赖/下载)失败时磁盘零改动；lock 写失败会写回旧 jeno.toml |
| `jeno remove <id>` | 删除一行声明并重锁；与 add 相同，prepare 失败磁盘零改动，lock 写失败回滚 jeno.toml |
| `jeno lock [--check]` | 解析并写出 `jeno.lock`;**总是重解**。`--check` 只在内存生成并与磁盘逐字节比较,不写文件。未知参数是用法错误(exit 2) |
| `jeno build` | javac 编译 `src/main/java`,严格可见性 classpath(只含 MAIN 声明);`--release` 取 `[java].version`;processor 走 `-processorpath`。**只离线校验 processor 根**:每个 `[build].processors` id 在锁里且 `processor = true`;不解析全图,shared 行的 processor 事实由 `jeno tree`/`jeno verify` 校验。至少一个 Java 源或 `src/main/resources` 下的文件必须存在:有源则编译并拷资源;无源但有资源则只创建 `target/classes` 并拷资源、exit 0;两者都没有则报错 |
| `jeno test` | fork JVM:`@JenoTest` + JUnit Platform;应用 `[test].jvmArgs`/`env` 与 `includeTags`/`excludeTags`/`rerunFailing`;支持 `--test`/`--exclude-test`/`--tag`/`--exclude-tag`/`--rerun-failing` 筛选与重跑;classpath 含 MAIN + dev,processor 只走 javac 的 `-processorpath`;processor 根门禁与 build 相同(离线、只查根),完整闭包由 tree/verify;锁闭包已含 `org.junit.jupiter:junit-jupiter-api` 时由项目接管 JUnit 版本,不注入内置 toolchain,项目需在 `[deps-dev]` 自行声明匹配版本的 `org.junit.platform:junit-platform-launcher` 与 `org.junit.jupiter:junit-jupiter-engine`(聚合包不含 launcher),运行时缺失 JUnit 类时给出明确补充提示;每次运行先清空 `target/test-results/`(空测试/编译失败也会清空),XML 报告写该目录 |
| `jeno coverage [--skip-tests]` | 原生覆盖率命令(配置见 `[coverage]`,§2.1):按配置挂 JaCoCo agent 运行测试(或 `--skip-tests` 复用已有 exec),调用配置的 JaCoCo CLI 生成 XML/CSV/HTML,解析 XML report-level LINE/BRANCH 计数器并执行 `minLines`/`minBranches` 门限;低于门限/测试失败 exit 1,通过 exit 0;支持 `--json` 与 workspace 编排 |
| `jeno run [<main>] [args…]` | 在 runtime classpath(排除 dev)上运行;无参数时用 `[project].main`;`[scripts]` 优先于同名主类。在 workspace 根目录,目标名命中 `[ws.tasks]` 时改为在根目录执行该 workspace 任务(§5);带 `--module <path>` 时仍路由到模块。target 在 `--` 之前(可省略);Jeno 旗标只在 target 之前生效;`--` 之后**全部**是程序参数(§6.2) |
| `jeno tree [--json]` | 依赖树 + 深度(processor 根也会列出并标 `, processor`);显式 `[deps-api]` 闭包标 `, api`;`[overrides]` 中的 id 标 `, pinned`;`[replacements]` 替换进入的 artifact 标 `, replaced`;**以 `jeno.lock` 为准**:先读锁,再解析 manifest 只为补父子边;id/version/source/depth/scope/api/processor 任一不一致 → exit 1、至多 10 行差异、不输出图 |
| `jeno why <id>` | 每个引入路径与深度;API 闭包中的 artifact 标 `, api`,`[overrides]` 中的 id 标 `, pinned`,`[replacements]` 替换进入的 artifact 标 `, replaced`;`--json` 时 artifact 含 `replaced`(及非空 `replacedFrom[]`);查询被替换的旧坐标提示替换目标;同样以锁为准,漂移拒绝画图 |
| `jeno info <id> [--source]` | 身份/来源/依赖/源码地址;`--source` 取源码树。标题按 scope 标记:`[dev]`、`[processor]`,MAIN 无标记 |
| `jeno classpath [--test] [--file <path>]` | IDE 用 classpath;默认编译可见性;`--test` 为测试闭包(MAIN + dev,**排除 processor**——与 `jeno test` 的差异见 REMINDS §14);远程工件指向 store 内容寻址 jar,本地仓库指向实时 file 路径,workspace 指向 target/classes,不拷贝 |
| `jeno package [--uber] [--test-jar] [--main <class>]` | `target/dist/<name>-<version>.jar`;`--uber` 合并闭包输出 `...-uber.jar`;`--main` 只影响本 jar 的 MANIFEST,不影响 `bundle`/`run` 的 `[project].main`;`--test-jar` 先按 `jeno test` 的同一套编译与 `[test].include/exclude` 规则编译测试类,再在原生产物旁额外输出 `target/dist/<name>-<version>-tests.jar`(打包 `target/test-classes` 下的测试类与测试资源,无 `Main-Class`),与消费侧 `group:artifact:tests` 对称且不再需要手工 `javac`+`jar`。两种主 jar 都写显式目录条目,使 `ClassLoader.getResources("db/migration/")` 等资源目录扫描能发现资源 |
| `jeno bundle [--toolchain]` | `target/dist/<name>-<version>/`(bin/<name>、bin/<name>.cmd、lib/、install.sh、uninstall.sh、SHA256SUMS)+ `.tar.gz`。需要 `[project].main`(缺失即报错);install.sh 的 JDK 要求取 `[java].version`,未声明则取构建 JDK major;安装前用 `sha256sum -c`/`shasum -a 256 -c` 校验 SHA256SUMS,lib/bin 经 staging 交换并保留 store/config;默认不带 toolchain,`--toolchain` 才把 `[toolchain].jars` 对应的锁工件写入 `lib/toolchain`;未在锁图中出现的 toolchain id 是错误 |
| `jeno clean [--target (default) \| --dist]` | 默认整棵删 `target/`;`--dist` 只删 `target/dist/` 保留 classes;永不触碰 store |
| `jeno cache dir \| size \| prune \| purge [--dry-run] [--yes]` | `dir`/`size` 只读;`prune` 删可证明无用之物,无需确认;`purge` 删 store 与 sources,是**破坏性**命令——无 `--yes` 时打印路径/大小并 exit 2,`--dry-run` 只展示不删除(exit 0),`--yes` 才执行;`clean` 是兼容 alias,支持同样 flags |
| `jeno outdated [--json] [--dev]` | **只读 `jeno.lock`**(不需要 `jeno.toml`);已钉版本 vs 仓库可用版本;默认只查 MAIN,`--dev` 含 dev/processor;Central 用 `maven-metadata.xml`,named Jeno-native 用 `<base>/<group path>/<name>/index.jeno.toml`;索引缺失的 Jeno row 列为 `not checked`;`gh:`/`url:` 以及 Maven-layout 的 `local:` 仍不可检查(local Jeno repo 有 index 时可比较);跨 major 单列;完成即 exit 0(有更新也是 0) |
| `jeno doctor` | **只读**本地诊断:检查当前项目或 workspace 每个模块的 `jeno.toml`/`jeno.lock` 是否存在且可解析,报告旧名文件(Jeno **不会**读取它们,命令会给出改名提示),并检查 XDG store/sources/locks 路径可写性;不解析依赖、不写文件、不访问网络。健康 exit 0,有问题 exit 1,带参数 exit 2 |
| `jeno audit [--json] [--dev]` | OSV 漏洞查询;默认只查 MAIN,`--dev` 才含 dev/processor;只查 Central 坐标,其余列 `notChecked` 并给原因;漏洞或查询失败 exit 1 |
| `jeno verify` | **只读本地发布预检**:解析 `jeno.toml`/`jeno.lock`,核对每一条直接声明与锁定行的 id/version/source/MAIN scope;有 processors 时用**锁行 + store URL index 已缓存**的 metadata 跑完整 Resolver(因此能读缓存的 parent/BOM),比较全图(含 shared 行的 processor 事实),v3+processors 直接失败;metadata 未缓存/解析失败报 unverified(exit 1),绝不报 matches,也绝不联网。按 sha256 校验 store 中每个远程 jar 与元数据,本地仓库行校验当前文件存在(workspace 本地替换则校验 classes 与版本戳);若 `target/dist/` 已有完整发布三件套,校验其内部一致性与 bundle `SHA256SUMS`;tests 伴生存在时一并校验 `<name>-<version>-tests.jar`/`-tests.sha256`(仅 package --test-jar 产物视为未准备 skipped,缺件或 digest 不符失败);只有 package 产物(仅 jar)视为未准备(skipped),部分三件套仍失败;bundle 目录存在但缺 `SHA256SUMS` 也失败(`artifacts.bundle-incomplete`)。不下载、不修改项目文件、不访问网络。通过 exit 0,失败 exit 1,带参数 exit 2 |
| `jeno publish [target\|repo-name] [--json] [--test-jar] [--dry-run]` | 写三件套;target 可接受 `gh:`、`https://host/`、私有网络 `http://<literal-ip>…`、`local:<dir>`，或已声明 named Jeno repository 的名字(先按 `[repos.<name>]` 解析，§6.6)。命令上下文只能写 Jeno layout;Maven target 必须显式写成 `maven:<declaration>` 并会被拒绝。named 私有 http 仓库可写 `insecure = true` 显式允许 token。`--test-jar` 额外发布伴生 `<name>-<version>-tests.jar` + `<name>-<version>-tests.sha256`(必须已由 `jeno package --test-jar` 产出;publish 不自行构建);伴生文件与主三件套同样受不可变/回读校验约束。Jeno 布局逐文件 PUT 后立即 GET 回读,所有文件的字节必须完全一致,否则 exit 1;`--dry-run` 不写 descriptor/sha256(tests companion 的 sha 亦然)、不创建目标、不上传 |
| `jeno upgrade` / `jeno update`(alias) | 自升级(同一实现):HTTP connect timeout 10s/每请求 120s(超时按 transient 重试,整体有界);只认 `jeno-<version>.tar.gz` + `.sha256`,下载后先校验 sha256;有 `.minisig` + `minisign.pub` 时用内嵌 key(`32E14D9E14549456`)验 minisign(ED/Ed),验签失败不安装;Windows 还必须有并通过 `install.ps1.minisig`(同一 key),缺失/失败即 exit 1、绝不执行;tar 与 installer 都无签名才退回 sha256 并 warning;此时 Windows 仍执行下载到的未签名 `install.ps1`(sha256 回退,不是签名校验)。Windows 执行 release 的 `install.ps1`(删除被占用的旧主 jar 失败时打印 warning;下一次 `jeno` 启动在 `lib` 下 best-effort 清理旧版本主 jar),POSIX 解压后执行包内 `install.sh` |
| `jeno release [target\|repo-name] [--json] [--dry-run] [--sign] [--notes-file <path>]` | 发布 `jeno bundle` 产生的安装包;**默认不签名**,只有 `--sign` 才要求 minisign key 并生成签名:`gh:<owner>/<repo>`、`https://host/`、私有网络 `http://<literal-ip>…`、`local:<dir>`，或已声明 named Jeno repository 的名字;无 target 只准备 `target/dist/release/` 并打印上传清单。**不隐式 build/test/bundle**;发布后回读并校验 tar 的 sha256(§7.3) |

### 6.2 参数约定

- **未知参数是用法错误**:exit 2,不静默忽略(`build`/`test`/`bundle`/`upgrade`(alias `update`) 无参数;`why` 恰好一个 id;`publish` 最多一个 target)。
- **`--` 结束 Jeno 的选项**:之后的内容作为位置参数交给命令(`run` 交给程序)。
- **项目锁**：写 `target/`/`jeno.lock` 的命令 `lock`、`build`、`test`、`clean`、`add`、`remove`、`package`、`bundle`、`publish`、`release` 共用一把项目锁；`publish`/`release` 的上传阶段也在锁内。
- **`--help` / `-h`**:只在 `--` 之前，且除输出、offline、locked 等全局旗标外没有其他位置参数时生效;`jeno --help` 打印清单 exit 0。
- **`run` 的旗标边界**:Jeno 的 `--module`/`--offline`/`--locked` 只在 target 之前生效;target 之后(或 `--` 之后)全部是程序参数。
- **`--locked`**:命令前后均可;关闭 workspace 的本地 `target/classes` 替换,build/test/run/classpath/package/bundle/verify 只消费 `jeno.lock` + store/本地仓库文件,info/tree/why 隐藏 local 标记。
- **输出旗标**:`--json`/`--format=json`/`--format=text` 可写在命令前，也可写在命令自己的 flag 区域；命令后同时出现时 `--format=text` 优先，runner 会消费旗标，严格命令不会看到它们。

### 6.3 退出码

| 码 | 含义 |
|---|---|
| 0 | 成功;`outdated` 完成(有更新也是 0);`audit` 无漏洞;`tree`/`why` 一致 |
| 1 | 失败;`audit` 有漏洞;`lock --check`/`tree`/`why` 漂移;查询失败 |
| 2 | 用法错误 |

本表描述 Jeno 自身的退出码。`run` 会把程序/脚本的退出码原样返回;`test` 会把 fork 出的测试 JVM 的
退出码原样返回。`why` 找不到 id 是 0(有效的否定答案);`info` 找不到 id 是 1。

### 6.4 工作区策略

| 策略 | 命令 | 根目录行为 |
|---|---|---|
| orchestrate | `lock`、`build`、`test`、`coverage`、`package`、`bundle`、`clean` | 按依赖拓扑序逐模块;`--module <path>` 只跑一个;`build`/`package`/`bundle`/`lock`/`coverage` 遇错即停,`test`/`clean` 继续并汇总。`--jobs N` / `-j N`(1–64,缺省 1)在根目录按依赖 DAG 并行执行最多 N 个模块(每个模块仍各自持项目锁与独立的项目根作用域;模块 stdout 按线程捕获完成后整块输出);`--jobs` 只允许在 workspace 根目录使用,不支持与 `--json` 同用 |
| requireModule | `add`、`remove`、`run`、`classpath`、`info`、`tree`、`why`、`publish`、`audit`、`outdated` | 无 `--module` → exit 2 标准句;带 `--module` → 在该模块执行 |
| global | `init`、`cache`、`upgrade`(alias `update`) | 不参与编排;`init` 在根目录拒绝(§6.1) |

### 6.5 输出与 JSON

**人类可读输出**可以按终端能力着色、加状态符号并分组帮助页;这是展示层,
不改变命令语义。非 TTY(管道、CI、测试 harness)必须保持无 ANSI 的纯文本。
`JENO_COLOR=always|never|auto` 可显式覆盖检测,`NO_COLOR` 的存在表示禁用;
颜色永不进入 `--json` 的 stdout。

#### 6.5.1 Agent 能力目录

`jeno --json --help` 输出完整 `commandCatalog`;`jeno --json <command> --help`
输出单个 `commandDescriptor`。catalog 由每个 `Command.capabilities()` 生成,
不得另维护一份命令能力清单。根字段:

| 字段 | 类型 | 说明 |
|---|---|---|
| `schemaVersion` | 整数 | 当前为 `2`;破坏性变更必须递增 |
| `kind` | 字符串 | `commandCatalog` / `commandDescriptor` / `commandResult` / `version` |
| `jenoVersion` | 字符串 | 当前 Jeno 版本 |
| `commandCount` | 整数 | catalog 中的主命令数(不含 alias) |
| `commands[]` | 数组 | 按 category/order/name 稳定排序 |
| `globalFlags[]` | `{name, description}` | 全局参数 |
| `exitCodes` | 对象 | `0/1/2` 的稳定含义 |

每个命令 descriptor 至少包含:

`name, aliases, category, summary, usage, help?, supportsJson, network,
writes, workspace, supportsDryRun, destructive, confirmation, passThrough,
interactive`。

- `network`: `never | optional | always`
- `writes`: `project | target | cache | sources | locks | user-install | remote`
- `workspace`: `global | module | aggregate`
- workspace 并行:`--jobs N` / `-j N`(1–64)配合 `build`/`package`/`bundle`/`clean`/`lock`/`test`/`coverage` 在根目录按依赖 DAG 并行执行;JSON 模式不支持 `--jobs`(exit 2)
- `confirmation`: `none | conditional | requires-yes | requires-signature`

`jeno --json --version` 输出 `kind=version` 的 JSON。对声明
`supportsJson=false` 的命令请求 `--json` 时,stdout 必须只有一个结构化
`JSON_UNSUPPORTED` 错误,exit 2;不得先打印人类文本。

支持 `--json` 的命令:`tree`、`outdated`、`audit`、`doctor`、`verify`、
`lock`(普通 lock 和 `--check`)、`why`、`classpath`、`info`、`cache`
(含 `dir`/`size`/`prune`/`purge`)、`build`、`package`、`bundle`、`clean`、
`init`、`add`(写入模式与 `--repo` discovery)、`remove`、`upgrade`、`publish`、`release`、`test`。
stdout 只有**一个** JSON 文档,诊断/警告走 stderr。runner 还会兜底:JSON 命令
若提前失败而未输出结果,stdout 仍会得到一个 `COMMAND_RESULT_MISSING` 或
`COMMAND_FAILED` 结构化错误。唯一明确不提供 JSON 的是 `run`:它的
stdout/stderr/退出码属于用户程序,`jeno --json run` 会被 runner 以
`JSON_UNSUPPORTED` 拒绝;`jeno run app --json` 则把 `--json` 透传给程序。

所有 `commandResult` 根对象共享:

| 字段 | 类型 | 说明 |
|---|---|---|
| `schemaVersion` | 整数 | 当前 `2` |
| `kind` | 字符串 | `commandResult` |
| `command` | 字符串 | 命令名 |
| `status` | 字符串 | `ok` / `failed` / `error` |
| `exitCode` | 整数 | 与进程退出码一致 |
| `dryRun` | 布尔 | 本次调用是否为 dry-run |
| `offline` | 布尔 | 本次调用是否处于 offline 模式 |
| `diagnostics[]` | 数组 | `{severity, code, message, nextActions[][]}` |

`doctor` 和 `verify` 的 workspace 结果统一为:

```text
workspace: {root, mode: single|module|all|unknown}
modules[]:  {module, path, status, exitCode, project?, checks[]}
summary:    {modules, passedModules, failedModules, checks, ...}
```

`unknown` 只由 `doctor` 产生（`jeno.ws.toml` 存在但读不了）；`doctor` 不接受 `--module`。

`lock --check` 使用同样的 `workspace/modules/summary` 外壳;每个 module 额外有
`lockFile`, `check`, `upToDate`, `artifacts`, `differences[]`。check 漂移时
诊断码为 `LOCK_STALE`,并通过 `nextActions` 给出 `["jeno","lock"]`。

`why --json` 输出 `{found, target?, artifact?, paths[][], pathEdges[][], introductionPaths}`,
`artifact` 含 `api`、`pinned` 与 `replaced` 标记(替换进入时另有 `replacedFrom[]`);
`pathEdges` 与每条 `paths` 对齐,元素为
`{from,to,api}`,用于区分普通依赖边与显式 API 边;
不在图中时 `found=false` 且 exit 0(若该 id 被 `[replacements]` 替换,另带 `replacedBy`)。`classpath --json` 输出
`{mode: compile|test, classpath, entries[], file?, written?}`。

`info --json` 输出消费视图:
`{artifact:{id,group?,coordinate,artifact,version,sha256,metaSha256?},
provenance:{source,url,readableUrl,repository?,layout,transport?,jar,metadata?},
descriptor?:{name,group?,version,javaVersion?,summary?,homepage?,license?,
dependencies[{id,species,version?,tag?,repository?,source?,classifier?,api}],retract?},
context:{scope,depth,local,marker},
source?:{page?,archive?,fetched}}`。
其中 `artifact/provenance/descriptor` 是包事实,`context` 只描述当前项目的 lock。
`info --source --json` 目前以 `JSON_SOURCE_UNSUPPORTED`(exit 2)明确拒绝;
本地 `info --json` 不写 sources tree、不触发源码下载。

`cache --json`:
- `dir` → `{paths:{store,sources,locks}}`
- `size` → `{sizes:{store:{bytes,human},...,total:{bytes,human}}}`
- `prune` → `{subcommand:"prune",removedFiles,reclaimedBytes,reclaimed}`
- `purge --dry-run` → `{subcommand,dryRun:true,requiresYes,roots[]}` 且不删除
- `purge` 无 `--yes` → `CONFIRMATION_REQUIRED`,exit 2,不删除;
  `purge --yes` → `{freedBytes,freed,removed[]}`。

`build`/`package`/`bundle`/`clean` 使用与 workspace 检查命令一致的
`workspace/modules/summary` 外壳;每个 module 的 `result.artifacts[]` 为:

```text
{kind, path, sha256?, bytes?, fileCount?, variant?, mainClass?}
```

- `build`: `kind=classes`,`fileCount`,`bytes`;不提供单文件 sha256
- `package`: `kind=jar`,`variant=plain|uber`,`sha256`,`bytes`,`mainClass?`;带 `--test-jar` 时 `artifacts[]` 追加 `kind=test-jar`,`variant=tests` 条目
- `bundle`: `kind=bundle-directory`(fileCount/bytes)以及
  `kind=tar.gz`(sha256/bytes);`result.files` 给出 launcher/setup/uninstall/checksums
- `clean`: `result.removed[]` 每项含 `kind=target|dist,path,bytes,fileCount`;
  另有 `removedCount` 和 `nothingToClean`
- 失败 module 在根 `diagnostics[]` 有稳定码(如 `BUILD_FAILED`、
  `PACKAGE_FAILED`、`BUNDLE_FAILED`、`CLEAN_FAILED`)及 exit code

`init --json` 输出 `{mode:project|pom|workspace,file,overwritten,
project?:{name,version},moduleCount?,modules[]?,nextActions}`。
`add --json <key> <value>` 输出 `{mode:"mutate",dependency:{id,value},
manifest,lock,artifactCount,lockUpdated}`;无 value 的远程发现模式以
`JSON_DISCOVERY_UNSUPPORTED`(exit 2)明确拒绝,不混入人类列表。
`remove --json <id>` 输出 `{mode:"mutate",removed:{id},manifest,lock,
artifactCount,lockUpdated}`。
`upgrade --json [--check]` 输出 `{checkOnly,currentVersion,latestVersion,
updateAvailable,upgraded,takesEffectNextInvocation}`;`--check` 不下载、不执行
install.sh、不修改安装目录。

`publish --json [target|repo-name] [--test-jar] [--dry-run]` 输出 `{dryRun,target?,project,
artifacts[],uploaded,verified}`。artifact 为
`{kind,path,sha256?,bytes,url?,wouldWrite,wouldUpload,uploaded}`;`kind` 为
`jar`/`descriptor`/`sha256`,带 `--test-jar` 时追加 `test-jar` 与 `test-sha256`。
dry-run 不写 `target/dist/`、不创建远端目标、不 PUT、不 GET。

`release --json [target|repo-name] [--dry-run] [--sign]` 输出
`{dryRun,target?,project,jdk,signing:{signed,publicKey?},installerUrl,
bootstrapUrl?,files[],wouldUpload[],uploaded,verified}`。
dry-run 不写 `target/dist/release/`、不签名文件、不创建远端目标、不上传。

`--offline` 对发布链路按 target 判断:无 target 或 `local:` 允许;
`gh:` 与远端 Jeno target 在产生任何网络请求前以 `OFFLINE_FORBIDDEN` 拒绝。
`release` 的 `gh:`/远端 Jeno target 同样处理。

`test --json` 使用 workspace/modules 外壳;每个 module 的 `result` 为
`{reportsDir,reportFormat:"junit-xml",tests,passed,failed,skipped,
noTests,reportFiles[],durationMs}`。测试失败仍是有效结果:module exit 1、
根 status=`failed`,并产生 `TEST_FAILED` diagnostic;编译/环境错误无报告时
也为 `TEST_FAILED`。子进程测试日志走 stderr,不得混入 JSON stdout。

`add --repo <name> --json` 输出 discovery 结果：
`{mode:"discover",repository,name,versions[],manifest,lockUpdated:false}`；
它不修改 manifest、不写 lock。索引缺失是 `INDEX_UNAVAILABLE`，索引格式错误是
`INDEX_INVALID`。

`checks[]` 元素为 `{id, status, message, details?}`;`id` 是稳定机器码,
`status` 为 `ok|failed|skipped`。以下字段集合(新增字段向后兼容;删改需新版本)。

**tree**

| 字段 | 类型 |
|---|---|
| `project` | `{name, version}` |
| `budget` | 整数(`max-depth`) |
| `roots[]` | 声明根 id:`[deps]` → `[deps-dev]` → processors,按各自声明顺序 |
| `artifacts[]` | `{id, version, depth, declared, dev, scope, api, pinned, replaced, replacedFrom?, local?, children[], apiChildren[]}`;按 id 排序,`children` 排序。`scope` 为 `main`/`dev`/`processor`;`api` 表示显式 `[deps-api]` 闭包;`pinned` 表示该 id 在 `[overrides]` 中;`replaced` 表示该 artifact 经 `[replacements]` 替换进入,`replacedFrom` 列出被替代的旧坐标;`apiChildren` 是 `children` 中由显式 API 边到达的子集;workspace 本地替换时 `local` 为相对工作区根的路径(否则省略) |

**outdated**

| 字段 | 类型 |
|---|---|
| `upToDate` | 布尔 |
| `updates[]` | `{id, pinned, available, major}` |
| `notChecked[]` | `{id, reason}` |
| `failures[]` | `{id, error}` |

`notChecked[].reason` 与 `audit` 共用同一词表(见下)。

**audit**

| 字段 | 类型 |
|---|---|
| `vulnerabilities[]` | `{id, version, advisories[]}`,其中 advisory 为 `{id, severity?, summary?, fixed?, aliases[]}` |
| `notChecked[]` | `{id, reason}` |
| `failures[]` | `{id, error}` |

`notChecked[].reason`(`outdated` 与 `audit` 共用):

| 值 | 含义 |
|---|---|
| `native-release` | `gh:owner/repo` release(标签就是版本) |
| `bare-url` | 裸 `https://…jar` 叶子(无元数据) |
| `jeno-repository` | Jeno layout 仓库(含本地目录;index 缺失时为 `not checked`,有 `index.jeno.toml` 时可比较版本;OSV 坐标仍不可用) |
| `local-repository` | 本地 Maven 布局目录(无版本索引) |
| `named-repository` | 命名 HTTPS Maven 仓库;无法解析的 source 也归到这里 |

### 6.6 publish 与 release 目标

`publish` 发布**库**的三件套(jar/描述符/sha256,§7.1);`release` 发布**应用安装包**
(`bundle` 的 tar.gz + bootstrap)。两者接受同一组目标:

- `gh:owner/repo`
- `https://host/`(publish/release 上下文已经确定是 Jeno layout)
- 私有网络 `http://<literal-ip>:<port>/…`(字面私有地址,不做 DNS)
- `local:<dir>`(Jeno-native 本地仓库)
- `[repos.<name>]` 的仓库名(target 先按声明名解析;未声明时按 Jeno write target 解析)
- `maven:<https://…|local:…>` 只用于明确声明 Maven layout,发布时拒绝

无 target 时只准备本地产物(`target/dist/` 三件套 / `target/dist/release/`),不上传。
非 loopback 的明文 http 目标会在 stderr 打一行“流量与 token 不加密”的 warning;
`JENO_PUBLISH_TOKEN` 默认不会发往 cleartext LAN。named Jeno 仓库可在 manifest 写
`insecure = true` 做逐仓库 opt-in;否则只有显式设置 `JENO_ALLOW_INSECURE_TOKEN=1`
这个进程级 escape hatch 才允许。
**Maven 布局不是发布目标**:Jeno 不写 POM;`maven:<declaration>` 或声明为
`type = "maven"` 的仓库名一律拒绝(exit 1)。裸 `https://host/`、私有 `http://…`、
`local:<dir>` 在 publish/release 上下文是 Jeno layout。公网 `http://` 在仓库声明阶段
就会被拒绝,私有网络 http 才可使用。Maven 布局仓库仍可**读取**(`[repos]` 的
`type = "maven"`,§2.1)。

`jeno publish --test-jar` 在目标目录/release 中同主三件套一起发布伴生
`<name>-<version>-tests.jar` 与 `<name>-<version>-tests.sha256`(sha 文件内容是 tests jar 的
sha256);它们同样参与不可变检查(同版本不同字节拒绝)与逐字节回读,主描述符
`<name>-<version>.jeno.toml` 的字节与 schema 不变。先不带 `--test-jar` 发布、之后对同一版本
补发 tests 伴生属于新增文件(既有文件字节不变时允许)。

生成 descriptor 时,publish 会把 manifest 里的 source 解析成 canonical 事实:
同目标仓库的 native 依赖写裸名+版本(sibling),来自另一个网络 Jeno 仓库的依赖写
`https://<base>/@<version>` 绝对事实,网络 Maven 仓库的依赖写
`maven:https://<base>/@<version>` 绝对事实。本地 Jeno 来源不能写进跨仓库 descriptor;
本地 Maven 来源也不能写进 descriptor,因为它不是可重放事实。要么把它发布到网络仓库,
要么让依赖与目标处于同一仓库。这样发布物不携带消费方本地 alias/凭证,也不需要把外部
依赖复制进目标仓库。

HTTP jeno-layout 发布固定使用 **PUT**,不是 POST:

- 每个 artifact 的最终 URL 由布局唯一确定,PUT 直接创建/替换该资源;
- PUT 是幂等的:重试一次发布不会产生重复资源,也不会让服务端改名;
- 发布完成后必须 `GET` 回读 jar、描述符、sha256 三个文件并逐字节比较;写入成功但回读失败或字节不同 → exit 1;
- POST 适用于服务端分配 URL 或 multipart 表单;采用它需要 host 专属的 endpoint、字段名和响应格式,无法满足“仓库就是 URL”的契约。只支持 POST 的主机需要自行提供 PUT 网关。

**读凭证**:远端 descriptor、jar、POM、index 和 `maven-metadata.xml` 共用
`${XDG_CONFIG_HOME:-~/.config}/jeno/credentials.toml` 的 host 级凭证:
`[hosts."nexus.example"] token-env = "NEXUS_TOKEN"`(也接受本地工具用的 literal `token`;
host key 可写 `host:port` 以把 token 限定到单一端口)。也支持 HTTP Basic:
`username-env` + `password-env`(或 literal `username`/`password`)。Bearer 与 Basic 不能
混用。`JENO_PUBLISH_TOKEN` 存在时优先用于写;否则 host 凭证也可作为 PUT/readback fallback。
凭证不进入 manifest、descriptor 或 lock。非 loopback 的明文 HTTP 默认不发读 token;
需要显式设置 `JENO_ALLOW_INSECURE_READ_TOKEN=1`。

**source mirror**:`${XDG_CONFIG_HOME:-~/.config}/jeno/mirrors.toml` 的 `[mirrors]`
把逻辑 source URL 前缀映射到一个 URL 或有序 URL 数组。最长前缀优先;逻辑 URL 仍写入
lock,只有 descriptor/jar/POM/index/metadata 的实际读取端点被重写。镜像值不进入
descriptor 或 lock,也不是发布目标。

### 6.7 全局旗标 `--offline`

**禁止本次运行的一切网络访问。** store 里已有的内容照常使用（会话缓存 → 持久索引 → 字节校验）；缺任何东西即失败，错误消息报出缺失的 URL，并说明如何填充。

不是"优先本地"：没有回退到网络的降级路径。让旗标有时说谎比没有旗标更糟。

每个 store 访问都经过同一个判定点（`ArtifactStore.ensure`），所以 `lock` / `build` / `test` / `info --source` 都自动遵守。

**不因 `--offline` 接受的命令**：`upgrade`(alias `update`)、`outdated`、`audit` 总是联网，传入 `--offline` 报用法错误（退出码 2）。`publish`/`release` 由 target 决定：`local:` 离线可用；`gh:`、`https:` 与私有 http 目标在联网前以 `OFFLINE_FORBIDDEN` 拒绝（退出码 2），与实现一致。

**`add` 的 discover 形态**：不带显式版本时（列举 Central 版本、Central 裸名搜索，或 named Jeno repository 的 `index.jeno.toml`）是联网操作，`--offline` 下报用法错误（退出码 2）——要离线就带上显式版本：`jeno add "<id>" <version>` 只读 store，`--offline` 下照常可用。

**为什么可行**：store 有持久化的 URL → digest 索引（`store/index/<sha256(url)>.url`）。没有它，索引未命中会是常态（每个 pom 都被当作"没见过"），`--offline` 必然失败。

### 6.7.1 全局旗标 `--locked`

`--locked` 关闭本次运行的 workspace 本地替换：`Substitutions` 返回空集合。
`build`/`test`/`run`/`classpath`/`package`/`bundle`/`verify` 只消费
`jeno.lock` 与 store 中按 sha256 找到的 jar；`info`/`tree`/`why` 也不再显示
local 替换标记。它不改变 lock 内容，也不拒绝 workspace 的拓扑编排；适合
`jeno --locked verify` / `jeno --locked package` 做发布前检查。`run` 中 target
之后出现的 `--locked` 属于程序参数。

---

## 7. 发行物布局

### 7.1 发布三件套

```
<name>-<version>.jar
<name>-<version>.jeno.toml     # 描述符(§3)
<name>-<version>.sha256       # jar 字节的 sha256
<name>-<version>-tests.jar         # 可选: tests 伴生(仅 publish --test-jar)
<name>-<version>-tests.sha256      # 可选: tests jar 字节的 sha256
```

生成在 `target/dist/`;`jeno package` 产出 jar,`jeno publish` 写描述符与 sha256。
发布**只发 Jeno 布局**:`https://` 或私有网络 `http://<literal-ip>` 的
`<base>/<group path>/<name>/<version>/`(未分组时仍是 `<base>/<name>/<version>/`),或 `local:<dir>` 的同构目录。Maven 布局(`maven:...`,需要 POM)不是发布目标(§6.6)。
HTTP 上传为 PUT,并以 GET 回读三件套做逐字节校验;目标主机必须是可写且可读的
PUT 端点,读路径使用 host 级读凭证(§6.6)。非 loopback 的明文 HTTP 会提示流量与
token 未加密。远端 Native 发布坐标 `name@version` 不可变:完全相同字节的重试是幂等的,
不同字节的同一版本必须拒绝,要求 bump version;不能静默替换既有 lock 所钉定的内容。
`local:` 目标是开发态 vendor/staging 目录,允许覆盖。`--dry-run` 不访问目标仓库,只做
本地/语义 plan 校验;远端 immutable 检查由真实 publish 执行。

### 7.1.1 `index.jeno.toml`（named Jeno repository 的版本发现）

布局：

```text
<base>/<group path>/<name>/index.jeno.toml
```

schema：

```toml
schemaVersion = 1
name = "widget"
versions = ["1.0.0", "1.1.0", "1.2.0"]
```

规则：

- 只存在于 named Jeno-native repository；不存 jar、descriptor 或 sha256
- `name` 必须与路径中的 short artifact name 一致；group 由索引路径限定
- `versions` 是 Jeno-native semver 数组，排序稳定
- `jeno publish` 在 named repository 的三件套上传并回读校验后自动更新
- 更新失败不阻塞 artifact 发布，但会输出 warning，并让 `outdated` 暂时标记为未检查
- index 不进入 `jeno.lock`，不影响 `build`/`lock` 的字节解析
- `jeno add <group/name> --repo <repo>` 读取它来列版本；没有 index 时仍可用显式 `<repo>:<version>`
- `jeno outdated` 对 lock 中 `source` 为该 named Jeno repository 的 row 读取它；
  缺失或损坏时分别降级为 `not checked` / `failures`
- global cross-repository search 不属于本 index；它需要独立 catalog

### 7.2 bundle 形态

```
target/dist/<name>-<version>/
  bin/<name>          # POSIX launcher(注释写明 <name> <version>)
  bin/<name>.cmd      # Windows launcher(精确 jar 名,不用 lib\*)
  lib/<name>-<version>.jar
  lib/toolchain/      # 仅 jeno bundle --toolchain
  install.sh            # JDK 检查 + SHA256SUMS 校验 + staging 交换
  uninstall.sh        # 同时装到 $HOME/.<name>/uninstall.sh;提示手动清 PATH 行
  SHA256SUMS
target/dist/<name>-<version>.tar.gz
```

---

## 8. 错误信息规范

- 文件解析错误:`{文件}:{行}:{列}: {描述}(期望 …,实际 …)`
- 依赖图错误:完整引入路径 + 当前预算值 + 出口建议(§2.3)
- 所有报错附带"下一步该敲什么命令"

---

## 9. 本 spec 未决项

**已记录的 known gap(行为修复各自独立成单)**:

- 0.3.10+ 的 `jeno upgrade` 已验 tar 与 Windows `install.ps1` 的 minisign 主签名(ED/Ed,内嵌 key
  id `32E14D9E14549456`);trusted comment 的全局签名不参与决策。Windows bootstrap `install.ps1`
  本身仍只校验 sha256(无 minisign/Ed25519 原语)。从 0.3.9 或更早第一次升级时执行的是旧二进制,
  它只校验 sha256,需手工核对或先用发布页 installer 装一次。

**lock v4/v5 兼容性**：v3 锁在没有 `[build].processors` 时仍可用；v3 锁 + processors 必须
`jeno lock`。**processor 根**由 build/test 在离线锁上检查；**完整处理器闭包**（含共享行的
`processor = true`）由 `jeno tree`/`jeno verify` 用完整 Resolver 校验。tree 可以联网 fetch，
因此 parent/BOM 不在缓存时仍能解析；verify 不联网，只读锁行 metadata（本地行读实时文件）和
store URL index 已缓存的 parent/BOM。v4 缺共享行 processor 事实时由 tree/verify 拒绝；verify
缓存未命中或解析失败时标记 `unverified`（exit 1），绝不报 matches，也不会伪装成网络错误。
v4 仍可读；v5 的本地仓库行删除 digest，并要求本地仓库 source 使用 `file:` URL，重新打包本地 jar 不再扰动 lock。
只支持 v4 的旧版 jeno（0.3.22 及更早）读 v5 会报 `lockfile version 5 is newer than this jeno supports`；0.3.9 及更早读 v4/v5 同理。

**其他**:

- `[repos]` 回退链语法与私库排除(V2)
- ~~`jeno jdk` toolchain 管理~~ —— 2026-11-22 决定不做(见 DESIGN.md §12 Q5):只校验、不管理

---

## 附录 A Maven POM 解码范围

Jeno 只把 pom 当作 Central 的**线路格式**读取,不追求 Maven 语义保真;范围如下(理由见 DESIGN §5)。

**支持**:

- parent POM 递归链(版本常藏在 parent)
- 属性插值(`${project.version}` 等)
- `dependencyManagement` 与 BOM `<scope>import</scope>`;非 import 的 managed 条目允许暂时含
  未解析属性/version range/snapshot,只有依赖真的使用它的 **version** 时才校验;managed exclusion
  的 group/artifact 属性不做插值/校验;import BOM 的版本必须立即具体
- parent 与 import 形成菱形(两条分支共享同一个 parent)允许;同一路径上重复出现的 GAV 才是循环
- `dependencies` 中 scope = compile / runtime 的条目;`dependencyManagement` 提供的 scope 同样参与决议(依赖自身省略 scope 时生效)
- exclusions、classifiers(按需);dependency type: jar / bundle(按 jar 处理)/ test-jar(映射为 jar + classifier `tests`)/ pom;packaging: jar / pom / bundle(按 jar 处理)

**拒绝并报错**:

- version ranges、snapshots
- 非 jar/pom/bundle 的 packaging
- pom 中声明的 `<repositories>`:不跟随(仓库只能由 `jeno.toml` 的 `[repos]` 指定)

**迁移例外**:`jeno init --pom` 仍不迁移 build plugins,但 `maven-compiler-plugin` 的
`annotationProcessorPaths/path` 是例外:它们迁到 `[build].processors`,同一坐标的 provided 依赖
仍保留在 `[deps]`（注解编译可见）并给 note；只有仅出现在 processor path 的坐标才只进 processors。

**范围**:只保证"把库拖下来且传递依赖正确";scopes 只关心 compile/runtime。

### 7.3 release 布局与 bootstrap

`jeno release` 的输入是 `target/dist/<name>-<version>.tar.gz`(已由 `jeno bundle` 产生),产物在
`target/dist/release/`:`install.sh`、`install.ps1`、`<tar>.sha256`、`release.json`。

`release.json` 至少:`name`、`version`、`artifact`、`sha256`、`jdk`、`jeno`、`platform`(当前 `any`)、
`installers`(`{"unix":"install.sh","windows":"install.ps1"}`)。

**目标布局**(三种目标同构):

```
gh:<owner>/<repo>      https://github.com/<owner>/<repo>/releases/download/<tag>/
                         <name>-<version>.tar.gz | install.sh | install.ps1
                         <tar>.sha256 | release.json
                       稳定入口: .../releases/latest/download/install.sh
                                 .../releases/latest/download/install.ps1
https://host/           <base>/<name>/<version>/release/
                         <name>-<version>.tar.gz | install.sh | install.ps1
                         <tar>.sha256 | release.json
                       <base>/<name>/<version>/install.sh      (本版本)
                       <base>/<name>/<version>/install.ps1
                       <base>/<name>/install.sh                 (稳定,每次 release 覆盖)
                       <base>/<name>/install.ps1
local:<dir>             同一目录结构,file: 写入,无网络
```

**签名**:默认不签名;`--sign` 才要求 `JENO_MINISIGN_KEY`(secret key),
`JENO_MINISIGN_PUBKEY`(可选,缺失时用 `minisign -R` 派生)和 `JENO_MINISIGN`(二进制)。
签名模式对 tar、`install.sh`、`install.ps1`、`release.json` 各生成 `<file>.minisig`,并上传
`minisign.pub`;`release.json` 增加 `signed`、`minisign.publicKey`、`signatures`。
签名失败 → exit 1,不上传;无签名发布仍校验 tar 的 sha256 并在 installer 中警告。

POSIX bootstrap `install.sh` 下载 tar(curl,缺则 wget)→ 校验 sha256(`sha256sum` 或 `shasum -a 256`)→
(签名 release)要求 `minisign`,下载 `<tar>.minisig` 并用内嵌公钥 `minisign -V` 验签,缺失/失败即退出 →
解压到临时目录 → 执行包内 `install.sh`。Windows bootstrap `install.ps1` 用 `Invoke-WebRequest`/`Copy-Item`
下载 tar,脚本开头先把 `$env:PSModulePath` 设为 stock 5.1 路径,用 .NET `SHA256` 校验 sha256(不依赖 `Get-FileHash`/模块自动加载),`tar.exe -xzf` 解压,安装到 `$env:USERPROFILE\.<name>`、
复制 `bin\<name>.cmd`、写 `uninstall.ps1` 并把 bin 加入 User PATH;它不依赖 minisign。unsigned release 只校验 sha256 并打印警告。
bootstrap 必须带内嵌公钥;host 可同时篡改 setup 与公钥,用户需从 README/tag 带外核对 fingerprint。
失败即退出并清理临时目录。URL 写入 bootstrap 时必须是最终可用地址。

**回读校验**:发布后必须从目标读回 tar(`local:` 读文件;Jeno layout 用 GET;`gh:` GET asset,允许短暂重试),
sha256 与 manifest 一致才算成功;失败 exit 1 并报告具体 URL/文件。
