# RELEASE.md — Jeno 的发行手册（自举闭环操作面）

设计见 [DESIGN.md §7.5](DESIGN.md)。本文件是操作手册。

## 管线全景

```
开发者                      GitHub Actions                        用户
──────                      ──────────────                        ────
1. 改进 → master ──────→   javac 直接编这棵树
   (只验证,不发版)          用刚编出来的 Jeno 跑 lock/build/test
                            ────── 绿了就好,没有 tag、没有 release ──────

2. 想发版时 ───────────→   push tag v* ──────→ 一致性门 → jeno bundle --toolchain
   ├ 改 jeno.toml 的 version                       → tag notes → jeno release --sign gh:dzb/jeno-cargo
   ├ git commit                                    → smoke install from release URL
   └ git tag v{version} && git push origin v{version}
```

**升级地址（唯一事实来源）**：`https://api.github.com/repos/dzb/jeno-cargo/releases/latest`。
`jeno upgrade`（alias `jeno update`）查询它；`install.sh` / `install.ps1` 是从最新 release 下载的安装入口。

**资产命名**：`jeno-{version}.tar.gz`（`jeno bundle --toolchain` 产物）及其
`.sha256`、`install.sh`（POSIX bootstrap）、`install.ps1`（Windows bootstrap）、
`release.json`、`minisign.pub` 和对应 `.minisig`。`setup.sh` 不再是资产名。

**CI 不装上一个 release 来构建**：javac 引导把“代码在测的树”和“构建发行物的树”合成一棵；
tag 段用同一份 freshly-built classes 执行 `jeno bundle` 与 `jeno release --sign`。

## lock v4 兼容性（0.3.10）

0.3.10 的 lock 格式升到 v4，新增 `processor = true`（处理器闭包，与 scope 正交）。所有已提交的
v3 锁需要在发布分支上跑一次 `jeno lock`；release commit 会更新仓库自己的 `jeno.lock`。
0.3.9 及更早的 jeno 读 v4 会报 `lockfile version 4 is newer than this jeno supports`。
没有 `[build].processors` 的 v3 锁仍可读；有 processors 的 v3 锁在 build/test 前必须重锁。

## lock v5 兼容性（0.3.23）

0.3.23 的 lock 格式升到 v5：本地仓库行（`local:` / `maven:local:`）不再写
`sha256` / `meta-sha256`，build 直接读取当前本地文件，重新打包本地 jar 不再扰动
`jeno.lock`。v4 及更早锁仍可读；其中带 digest 的本地行继续按旧钉定语义处理，
`jeno lock` 后升级为 v5 的无 digest 本地行。只支持 v4 的旧版 jeno（0.3.22 及更早）
读 v5 会报 `lockfile version 5 is newer than this jeno supports`。发布分支必须跑一次
`jeno lock` 更新仓库自己的 `jeno.lock`。

## 版本模型：人决定，写一处

| 层 | 谁管 | 在哪 |
|---|---|---|
| 整个版本号 | **人工**，发版时改一次 | `jeno.toml` `[project].version` |
| 派生的两份 | `jeno build` 自动生成 | `META-INF/jeno/version.properties`（`--version` 读它）、jar manifest 的 `Implementation-Version` |
| 账本 | git tags | `v{version}`；`jeno upgrade` 比对 GitHub latest release |

`Jeno.VERSION` 不是第二个声明，它是那份资源的读取方——CI 的一致性门会同时校验
`tag == jeno.toml 版本 == 刚构建的二进制 --version`，三者不一致即失败。

## 发版步骤

```bash
# 1. 改版本（major.minor 由人决定；新增语法/命令算 minor，纯修复算 patch）
VERSION="x.y.z"  # replace with the tag you are publishing
sed -i "s/^version = \".*\"$/version = \"$VERSION\"/" jeno.toml
# 1b. 同步持续文档中的版本示例：CHANGELOG.md 的 [Unreleased] 段落、README 与
#     .github/actions/setup-jeno/action.yml 的示例版本号

# 2. 本机验一遍，和 CI 跑同一套
CP="target/classes:$(find vendor -name '*.jar' | tr '\n' ':')"
javac -d target/classes -cp "$(find vendor -name '*.jar' | tr '\n' ':')" $(find src/main/java -name '*.java')
java -cp "$CP" com.jujin.jeno.cli.Jeno lock
java -cp "$CP" com.jujin.jeno.cli.Jeno build
java -cp "$CP" com.jujin.jeno.cli.Jeno test
java -cp "$CP" com.jujin.jeno.cli.Jeno coverage --skip-tests

# 3. 提交并推 master（只验证，不发版）
git commit -am "release: v$VERSION" && git push origin master

# 4. 打 annotated tag —— tag message 会成为 release body
#    把本版本的 highlights + verification 写进 notes.md（通常对应 CHANGELOG 段落）
git tag -a "v$VERSION" -F notes.md && git push origin "v$VERSION"
```

tag 落地后的 CI 顺序：一致性门 → `jeno bundle --toolchain` → `jeno release --sign
gh:dzb/jeno-cargo --notes-file <tag contents>` → 从 release URL smoke 安装。
在 tag 工作流中，CI 先保留并删除同 tag 的旧 release，`jeno release` 再创建 release、
上传全部资产并回读 tar；不再由手工 `gh release create` 拼装。smoke 安装使用
`releases/download/<tag>/install.sh`，避免误用 `releases/latest` 指向的旧版本。
官方发行必须显式 `--sign`；普通用户项目默认 unsigned。

## 兼容决定：0.3.0 → 新布局需手动安装一次

0.3.0 及更早的包内安装器叫 `setup.sh`，而新逻辑查找 `install.sh`；不保留 `setup.sh`
垫片。已安装 0.3.0 的用户升级到本发布时需手动安装一次：

```bash
# Linux/macOS
curl -fsSL https://github.com/dzb/jeno-cargo/releases/latest/download/install.sh | bash
# Windows PowerShell
powershell -NoProfile -ExecutionPolicy Bypass -Command "irm https://github.com/dzb/jeno-cargo/releases/latest/download/install.ps1 | iex"
```

之后 `jeno upgrade` 走新逻辑。

## 发布签名（minisign）

Jeno 自己的发行固定用 `jeno release --sign`；用户应用默认 unsigned，只有显式 `--sign`
才进入同一 minisign 签名链，互不影响。

**密钥**：仓库 secret `JENO_MINISIGN_KEY`，内容是 **unencrypted minisign secret key 的 base64**
（`minisign -G -W` 生成，`base64 -w0` 编码；不要提交、不要打印）。本机备份在
`~/.jeno-signing/jeno.key`（600），公钥 `~/.jeno-signing/jeno.pub`；当前 key id 为
`32E14D9E14549456`。公钥由 CI 用 `minisign -R` 从 secret 派生，不单独存 secret。

`jeno release --sign` 对 tar、`install.sh`、`install.ps1`、`release.json` 生成 `.minisig`，
并上传 `minisign.pub`。CI 发布后从 release 下载并验签；失败 exit 1。未传 `--sign` 的
用户项目发布不生成这些文件。

**用户手工验签**：

```bash
minisign -V -P "$(tail -1 minisign.pub)" -m jeno-{version}.tar.gz \
  -x jeno-{version}.tar.gz.minisig
```

先确认 `minisign.pub` 的 fingerprint 与本文档/README 的 key id 一致（带外核对），签名只证明
“这个 tar 由该密钥签过”，不证明发布主机本身诚实。

**Windows bootstrap**：`install.ps1` 没有 minisign/Ed25519 原语，只校验 tar 的 sha256；
它不下载 `minisign.pub`、不验 `ED` 签名。Windows 上真正做签名决策的是**已在运行的
0.3.10+ `jeno upgrade`**：它用内嵌 key id `32E14D9E14549456` 同时验 tar 与本期 `install.ps1`
自身，key 变更必须带外核对后才执行 install.ps1。

**key 轮换**：生成新 key → 更新 `JENO_MINISIGN_KEY` secret → 下一次 tag 用新 key；旧 release 保留旧
公钥与签名，不追溯重签。key id 变更需同步本文档与 README 的 fingerprint。

## Windows 旧 jar 清理与升级下载超时（0.3.12）

Windows 升级时，正在运行的旧 `lib/jeno-<version>.jar` 会被进程锁住，install.ps1 无法删除；
0.3.12 的 installer 不再静默吞掉这个失败，而是打印
`old <name>-<ver>.jar is in use and will be removed on the next <name> start`。
随后任意一次 `jeno` 启动会在自身来自 `lib/<name>-<version>.jar` 时，best-effort 删除同目录下
同前缀、数字版本开头且不是当前 jar 的旧主 jar；`<name>-config.jar`、其他 artifact 和
`toolchain/` 不动。删除失败静默，下次启动重试。

`jeno upgrade` 的 HTTP 客户端现在 connect timeout 10s、每个请求 120s（可用
`-Djeno.update.connect.timeout.ms` / `-Djeno.update.request.timeout.ms` 缩短测试）；超时按现有
瞬时错误重试，整体有界，不会无限挂起。冷 CDN 实测约 35s，仍在预算内。

## Windows PSModulePath 事故（0.3.11）

0.3.9 → 0.3.10 的 `jeno upgrade` 由旧二进制启动 Windows PowerShell 5.1 执行新 release 的
`install.ps1`。如果机器上装过 pwsh，子进程继承的 `PSModulePath` 把 pwsh 的
`Microsoft.PowerShell.Utility` 排在前面，`Get-FileHash` 在第 37 行加载到不兼容版本而失败；
直接运行同一脚本（干净 `PSModulePath`）则正常。

0.3.11 的 `install.ps1` 在两个 cmdlet 之前就把 `$env:PSModulePath` 设为 stock 5.1 路径，
因此旧二进制和 direct 运行也先自清；生成的 `uninstall.ps1` 顶部同样设置。它也不再使用
`Get-FileHash`，改为 .NET `SHA256.Create()` + `[IO.File]::ReadAllBytes()`，不依赖模块自动加载。
0.3.11+ 的 `jeno upgrade` 还会为 Windows 子进程显式设置同一干净路径，作为纵深防御。
所以 0.3.9/0.3.10 → 0.3.11 的过渡无需先手动清环境。

## 从 0.3.9 或更早第一次升级

0.3.10+ 的 `jeno upgrade` 才验 tar 与 `install.ps1` 的 minisign；**第一次**从 0.3.9 或更早升级时，
执行升级的是旧二进制，它只校验 sha256、不验签。做一次性核对再升级：

```bash
# 从 release 页面下载后手工核对（key id 32E14D9E14549456）
echo "$(cat jeno-{version}.tar.gz.sha256)  jeno-{version}.tar.gz" | sha256sum -c -
minisign -V -P "$(tail -1 minisign.pub)" -m jeno-{version}.tar.gz \
  -x jeno-{version}.tar.gz.minisig
```

或者直接用发布页的 `install.sh` / `install.ps1` 手动安装一次；之后 `jeno upgrade` 才走验签路径。

## 逃生舱（本机二进制读不了当前树时）

```bash
VJARS=$(find vendor -name '*.jar' | tr '\n' ':')
javac -d target/classes -cp "$VJARS" $(find src/main/java -name '*.java')
java -cp "target/classes:$VJARS" com.jujin.jeno.cli.Jeno lock
java -cp "target/classes:$VJARS" com.jujin.jeno.cli.Jeno build
java -cp "target/classes:$VJARS" com.jujin.jeno.cli.Jeno test
java -cp "target/classes:$VJARS" com.jujin.jeno.cli.Jeno bundle --toolchain
VERSION={ver}
git tag -l --format='%(contents)' "v$VERSION" > notes.md
JENO_GITHUB_TOKEN=... JENO_MINISIGN_KEY="$HOME/.jeno-signing/jeno.key" \
  java -cp "target/classes:$VJARS" com.jujin.jeno.cli.Jeno release --sign \
  gh:dzb/jeno-cargo --notes-file notes.md
```

修好链条后跑一次 `jeno upgrade`，本机回到链条上。

## 已知边界

- `jeno publish` 与本管线无关：它是“把库发布给消费方”的三件套命令；
  Jeno 自身的工具发行走 `jeno release`，两个语义不混用。
- 0.3.10+ 的 `jeno upgrade` 验 tar 与 Windows `install.ps1` 的 minisign 主签名（ED/Ed，内嵌
  key id `32E14D9E14549456`）；只验文件主签名，trusted comment 的全局签名不参与决策。
  Windows bootstrap `install.ps1` 本身仍只校验 tar 的 sha256（无 minisign/Ed25519 原语）。
  无签名 release 走 sha256 回退时，Windows 仍会执行下载到的**未签名** `install.ps1`；这是
  sha256 回退的一部分，不是签名校验。
- Windows `install.ps1` 已实现（33fdca7）：安装后只清理 `lib` 中属于本产品、匹配
  `^<name>-\d` 且不是本次主 jar 的版本化文件；因为要求数字开头，非 semver 的旧版本 jar
  会被刻意保留（需要时手工删除）。User PATH 读取/去重/卸载使用规范化比较
  （去尾随 `\`、忽略大小写）。**真机待验**：运行中的旧主 jar 删除失败应打印 warning，
  并在下一次 jeno 启动时由 `OldJarCleanup` 清掉；PATH 带引号或尾随空格的行为需要 Windows
  实机确认。
- Central 仍是 Maven 通道；GitHub Pages 是 Jeno 通道，二者字节可能不同。

## Windows 真机检查清单

- [ ] 运行中的旧 `jeno-<version>.jar` 删除失败时应打印 “is in use … next … start” warning；
      下一次 jeno 启动后旧 jar 应消失。
- [ ] PATH 带引号或尾随空格时，读取、去重与卸载仍使用规范化比较。
- [ ] 篡改 `install.ps1` 后 `jeno upgrade` 必须 exit 1 且不启动 PowerShell（marker 不出现）。
- [ ] 正确签名的 tar + install.ps1 正常安装；只有 tar 签名或只有 installer 签名时拒绝执行；
      key id 变更时拒绝执行。
- [ ] unsigned Windows release 会执行未签名的 install.ps1（sha256 回退），确认这一行为符合预期。
