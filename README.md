# 数据共享平台

工程位于 `sharing_platform/`。使用 **JDK 11 / Spring Boot 2.7.18、Spring Data JPA、直接连接 PostgreSQL、页面无需登录**，不引入 Spring Security。PR2 新增 FTP/SFTP 连接配置、版本化加密凭据和异步真实能力检测；PR3 新增任务接入骨架与通知队列；PR4 接入真实 PUSH；PR5 接入单次 PULL、版本去重和业务验收。PR6 接入周期监听和手动扫描。

日常启动、页面操作和调用示例见[使用手册](doc/使用手册.md)。

## 环境与数据库准备

需要完整 JDK 11，设置 `JAVA_HOME` 并确认 `java -version`、`javac -version` 均为 11。Maven Wrapper 固定 Maven 3.9.11，首次运行需要访问 Maven Central。运行 JavaScript 验收另需 Node.js。Boot 2.7.18 为 JDK 11 兼容版本，维护风险见部署文档。

应用直接连接 PostgreSQL，不使用 Docker。按当前本机部署条件固定 PostgreSQL **13.23**，CI 也直接启动同版本原生服务。**13 已结束官方支持；此版本用于本次本地兼容验收，正式投产前须升级到受支持版本并同步 CI 与兼容性验收。** 数据库类型来自用户 F17，版本是本轮实施决定，详见 [实施决策](doc/implementation-decisions.md)。

先启动 PostgreSQL，确保可从应用主机连接；默认建议使用 DBA 账户新建两个独立数据库。按本次用户要求，也可显式选择在本机应用库的随机测试 schema 中运行验收：

```text
createdb -h 127.0.0.1 -p 5432 -U postgres sharing_platform
createdb -h 127.0.0.1 -p 5432 -U postgres sharing_platform_test
```

若库已存在，先核对用途，不删除重建。生产由 DBA 创建独立应用账户，授予应用 schema 的迁移及读写权限，不能沿用本机超级用户。

## 配置与启动

数据库参数必填，无默认口令，也无需配置管理员账户。连接 URL 只包含主机、端口、库名及必要的 SSL 参数；用户名、密码单独设置，不能放进 URL。可通过环境变量或受限的外置 Spring 配置文件提供，不能提交到仓库。

PowerShell 7 示例（先将 JDK 11 配置为 `JAVA_HOME`）：

```powershell
cd sharing_platform
$env:DB_URL = 'jdbc:postgresql://127.0.0.1:5432/sharing_platform'
$env:DB_USERNAME = 'postgres'
$env:DB_PASSWORD = Read-Host '数据库密码' -MaskInput
$env:TEST_DB_URL = 'jdbc:postgresql://127.0.0.1:5432/sharing_platform_test'
$env:TEST_DB_USERNAME = 'postgres'
$env:TEST_DB_PASSWORD = Read-Host '独立测试库密码' -MaskInput
.\mvnw.cmd -B clean verify
java -jar target/sharing_platform-1.0-SNAPSHOT.jar --spring.profiles.active=local
```

应用内置原有 `local` 密钥，现有 `v1:local:` 连接凭据可直接读取。其他历史格式参照[旧凭据迁移](doc/deploy/single-node.md#连接凭据和密钥)。

本机专用 `sharing-platform-local.jar` 内置用当前 Windows 用户保护的数据库及推送配置，因此须在打包机器上用同一用户运行。PostgreSQL 和 FileZilla 继续作为本机服务运行。从源码开发或部署普通构建产物时，按上面的外置配置方式启动。本机的 `.env.local.ps1` 与 `config/application.yml` 被 Git 忽略。

Unix 使用 `./mvnw -B clean verify`；环境变量含义相同。`package` 只执行单元/页面测试，完整验收必须使用 `verify`，其后运行真实数据库集成测试。数据库不可达、迁移冲突或缺少配置时启动失败，不回退到其他数据库。

| 配置 | 用途 |
| --- | --- |
| `local` | 本地开发；仅监听 127.0.0.1，模板不缓存 |
| `test` | 必须使用 `TEST_DB_*`；不能借用开发配置 |
| `prod` | 外置 `DB_*`，启用 Secure 会话 Cookie；通过 HTTPS 访问 |

默认端口 8080，可用 `SERVER_PORT` 调整。[当前服务](http://127.0.0.1:8080/services)、[连接配置](http://127.0.0.1:8080/config/endpoints) 和 `/tasks` 可直接访问。生产通过受限网络和 HTTPS 代理控制页面及 API 的可达范围。控制台 POST 校验会话 CSRF，管理操作的审计操作者记为 `anonymous`。健康接口只公开 UP/DOWN。

前台运行按 `Ctrl+C` 停止。PR-01 不创建文件传输数据目录；持久数据存于 PostgreSQL 自身数据目录（由 DBA 管理），不写进项目。

## PR2 连接配置与探测

FTP、FTPS 和 SFTP 都使用账号密码登录。连接密码由独立密钥以 AES-GCM 加密。生产环境启动前从部署密钥库提供密钥。历史密文迁移、密钥轮换与恢复步骤见 [单机部署和恢复](doc/deploy/single-node.md)。

连接可以新增、编辑、启停。已保存的登录密码留空保留，页面不回显。独立清除操作要求输入 `CLEAR`，创建无当前凭据的新版本。每次变更保留配置和凭据快照，历史任务继续引用已锁定的 `endpoint_revision.id`。过期检测结果明确标记。配置操作另记连接、版本、动作和时间，没有硬删除入口。

FTP 和 FTPS 默认使用二进制、被动模式，也可选择主动模式。须确认管理员已隔离账号根目录。路径保证级别显示为 `LIMITED_FTP_ISOLATED_ACCOUNT`，无法可靠查询属性时报告路径类型无法验证。SFTP 必填从可信渠道取得的 `SHA256:…` 主机指纹，拒绝未知或错误指纹。

显式 FTPS 默认使用端口 21。控制连接通过 `AUTH TLS` 升级，数据连接通过 `PROT P` 加密。连接配置须填写服务端叶证书 DER 编码的 SHA-256 摘要，格式为 `SHA256:` 后接无填充的 Base64。请通过可信渠道核对证书，证书更新后须创建新的连接修订。该信任仅用于配置此指纹的连接。

连接管理保存协议、地址和登录凭证。「路由配置」顶部维护共享的中心预检和完成回调。推送配置按调用方和任务单 type 绑定目标连接、本地源目录和 FTP 目标目录。拉取配置每行绑定一个连接、一个 FTP 监听目录和独立的本地落地目录。本机路由管理入口默认关闭，编辑规则的本地绝对路径需要显式开启，详见[使用手册](doc/使用手册.md)。

目录须已存在且没有链接。远端读取测试对象是读取根目录下的非空普通文件；未指定时不声称读取已验证。写探测子目录必须明确指定且已存在；留空不会写入。平台只在其中新建随机独占 `.sharing-probe-<随机编号>` 目录，写入 4096 字节随机内容，比较大小并完整回读 SHA-256，验证改名后再非递归清理。无需服务端 shell 或远端哈希命令。只读可单独用于拉取；只有写入、完整性、改名及清理全部满足时才显示严格推送条件通过。SFTP 按服务器实际提供的 statvfs / space-available 扩展记录可用字节 `BYTES:…`；无扩展或查询失败显示 `UNKNOWN`，FTP 无标准容量接口时也显示 `UNKNOWN`，不推断“充足”。

检测从 POST 提交后异步执行，连接列表自动显示检测结果，详情提供阶段、时间、版本和残留路径。每连接遵守配置并发上限；全局最多 2 个检测、不排无限队列，忙时返回 429。单阶段超时 1—30 秒，总时限为其 6 倍；总超时后的迟到结果不能覆盖终态。服务重启将未完成检测标记为 `INTERRUPTED`，保留可能残留路径供人工核对，不自动删除归属不明的远端内容。检测不会代替后续任务的预检查。

FTP 总超时会关闭实际的数据 socket（包括读、写、列举及主动模式监听）和控制连接，持续有数据也不能绕过总时限；适配器不关闭调用方传入的流。`canRead` / 页面“读源检测”仅表示 `readRoot/readTestFile` 通过读取检测；写入探测文件回读成功只设置目标完整性结果。读源失败或未检测时可仍满足严格推送条件，但不能显示读取成功。

## PR4 推送

调度系统按原接口 2.1.2 至 2.1.4 提交 [XML 任务通知单](doc/contracts/provisional/legacy-xml.md)。平台按产品类型选择配置路由，并分别向调度系统的 `doAsk` 与 `doComplete` 地址发送 XML。

PUSH 使用配置的调用方、连接范围和通知路由。网页绑定选择已存在的 FTP 目标目录和本地源目录，系统自动在目标目录预检权限。旧相对路由继续使用连接配置中的写入根和探测目录。预检固定每个文件的大小和 SHA-256，通知接收端确认 PRECHECK 后才传输业务文件。平台完整回读业务文件并核验 `_manifest.xml`，最后发布并核对 0 字节的 `<taskId>.ok`。完成通知保留全部原产品和相对交付路径。接口字段与示例见 [任务契约](doc/contracts/transfer-api.md)。

默认拒绝零字节业务文件以及 `.tmp`、`.part`、`.crdownload` 文件；可在外置配置中使用 `platform.transfers.allow-zero-byte-files` 和 `platform.transfers.temporary-suffixes` 调整。生产方下发任务须代表其固定版本已就绪；无上游预期清单时，平台只能证明所观察集合固定，无法证明上游未漏生成文件。接收方按空的 `<taskId>.ok` 和有效清单消费，需在联调中确认。关闭新 PUSH 受理可设置 `platform.transfers.push-intake-enabled=false`，处理器继续完成在途任务及通知，已发布数据保留；旧版本不能识别新状态时不可直接降级执行器。

### Windows 推送与拉取联调工具

双击 [PushPullTest.exe](tools/push-test/PushPullTest.exe)。工具使用 Windows 的 .NET Framework 4.8，在同一个窗口切换推送和拉取联调。

**推送联调**

1. 填写平台地址。平台配置了多个调用方时，填写用于本次推送的调用方名称。
2. 从「产品类别」下拉框选择当前调用方的类别，选中后可查看目标连接、协议和目录。修改平台地址或调用方后可展开下拉框重新加载，也可点击「刷新」。随后点击「从平台仓库选文件或文件夹」，勾选后生成任务单并可另存 UTF-8 XML。也可指定与推送路由对应的「本机源文件夹」，然后在「从本机选择文件夹」中添加要推送的文件夹。工具递归将文件逐项写入 `fileList`，重叠路径只写一次。点击「查看任务单 XML」可查看生成的 XML 或已导入的任务单。
3. 工具连接本机平台时默认勾选「由本工具签收回调」。默认监听 `http://127.0.0.1:8787/restful/cloudyingyong/doAsk` 和 `http://127.0.0.1:8787/restful/cloudyingyong/doComplete`，须与「路由配置」顶部的中心回调地址一致。使用其他回调接收服务时可取消勾选。
4. 点击「发起推送」。工具向 `POST /api/transfers/tasks` 提交一次 XML，并显示平台记录号。勾选「由本工具签收回调」时，窗口显示收到的回调结果和交付相对路径，收到 `doComplete` 或预检失败的 `doAsk` 后结束。使用外部接收服务时，工具在任务受理后结束。再次提交同一任务单会返回原任务编号。本地预检通过即可开始上传，两个回调在后台发送，失败后可在任务详情重试。若生成后推送路由变更，重新打开仓库并选取文件。

**拉取联调**

1. 切换「拉取联调」，点击「开始接收拉取回调」。确认工具地址与平台中心回调地址一致。
2. 在 FTP 监听目录放入符合规则的测试文件，点击「打开平台拉取配置」，对目标规则执行「手动扫描」。使用首次基线策略的规则会跳过初次扫描已存在的文件。
3. 工具以 HTTP 204 确认收到的回调。`doAsk` 显示文件清单，`doComplete` 显示同一任务号的结果及交付地址。两个回调可能乱序到达。拉取联调模式使用专门接收该次拉取回调的地址。保持监听直到收齐回调，再点击「停止联调」。

维护工具时，在 `tools/push-test` 下用 Windows PowerShell 执行以下命令生成单个可执行文件。

```powershell
& "$env:WINDIR\Microsoft.NET\Framework64\v4.0.30319\csc.exe" /nologo /target:winexe /optimize+ /codepage:65001 /out:PushPullTest.exe /reference:System.Windows.Forms.dll /reference:System.Drawing.dll /reference:System.Net.Http.dll /reference:System.Web.Extensions.dll /reference:System.Xml.Linq.dll Program.cs PushRun.cs PullRun.cs CallbackReceiver.cs RepositoryPicker.cs
```

## PR5 单次拉取

PULL 使用统一任务入口，通过 `listenerId` 选择规则。数据单元、扫描层级、BASIC/HASH、就绪规则、落地目录和访问地址由该规则决定。一次调用只处理本次范围。缺少就绪条件时由原任务的 `nextRunAt` 重查。来源配置及 HASH 清单格式见 [任务接口契约](doc/contracts/transfer-api.md#pull-来源配置与源清单)。

数据在 `tmp/transferId/` 下载和校验，随后发布到 `pending/transferId/`。每个交付目录包含 `_manifest.xml`，最后发布 0 字节的 `<taskId>.ok`。部署方配置并验证业务方可访问的共享地址。发布得出结果时任务即进入终态，`doComplete` 在后台发送。`POST /api/sharing/pull/confirmations` 适用于按旧回调配置受理的历史任务。原数据与已发布目录默认保留。

PR5 的生产迁移为 `V5__pull_deliveries.sql`。关闭新拉取可设置 `platform.pulls.intake-enabled=false`，保留处理器、查询、通知及回执。实现与验收证据见 [PR5 实施记录](doc/pr/PR-05_实施记录.md)。

PR4 审查修复后，连接的 `timeoutSeconds` 同时作为业务网络 I/O 无进展期限（1—30 秒）：上传/回读有字节进展便续期，持续传输不受固定总时长限制；过期直接关闭底层会话，进入原文件的有限重试。探测保留原总时限。`concurrency` 由稳定 endpointId 统一约束业务执行与探测，跨配置修订共享名额；并存修订采用较小限制。在途任务使用原配置，停用不切换地址或凭据；满额任务留库排队，不占 worker。不同端点可利用空闲 worker。

查询新增 `uploadTrafficBytes`、`readbackBytes`、`retransmittedBytes` 和 `routeVersion`；上传业务完成量按文件高水位计数，已验证量独立记录，网络流量含重试及重复核验。流内每 8 MiB 或 1 秒节流落库，文件结束/异常刷新。`SUCCEEDED` 表示技术发布已确认；完成通知未 ACK 时阶段 `NOTIFYING`，ACK 后为 `COMPLETE`，不因补通知重传文件。版本化 `callerId/type → endpoint` 路由存储在数据库中，见[接口契约](doc/contracts/transfer-api.md)。

V6 新增精确清单字节、manifest 发布意图、路由快照和流量列。保留当前工作区既有 V5（PULL）及 V1—V4 原迁移，不清空业务表。历史 V4 清单按 Java UTF-16 字符串顺序恢复并核对原摘要；不修改数据库 collation、不重新冻结源内容。已确认归属的 manifest/READY 临时文件在严格集合检查前核对、清理并重写，其他任务或内容不符的临时文件仍阻止发布。发布不明继续 `RECONCILING`，不提前发失败完成单。详细改动与本轮真实测试见[审查修复记录](doc/pr/PR-04_审查修复记录.md)。

## PR6 多目标拉取监听

在 `/config/routes#pull-config` 新增或编辑拉取规则。选择 FTP 绝对目录，填写本地落地目录和交付访问地址，并设置首次扫描策略。新规则默认停用，周期 30 秒，首次扫描默认登记现有版本作为基线。同一连接可以配置多条独立规则。启停、手动扫描和运行记录都从本行进入。删除规则后保留已创建任务和历史记录。

```yaml
platform:
  pulls:
    listeners:
      schedule-enabled: true
      workers: 4
      per-endpoint: 1
    sources:
      incoming:
        endpoint-id: <已配置连接的 ID>
        source-path: incoming
        scan-depth: 1
        unit-type: FILE
        file-pattern: "*.bin"
        validation: BASIC
        local-root: D:/sharing/delivery
        recipient-id: consumer
        caller-ids: [consumer]
        access-base: https://business.example/data
        stable-observations: 3
        observation-seconds: 60
        minimum-observation-seconds: 120
```

扫描与传输分别使用有界线程池。每连接扫描额度也受连接并发数约束，多扫描线程时为其他连接保留至少一个槽位。大文件由原传输池下载。只有完整扫描才更新稳定观察和缺失状态。扫描记录保留配置版本、触发类型、耗时、错误、候选与任务复用情况。单次 API 和重叠监听复用同一交付键及历史交付。不同接收方、落地映射或校验等级分别交付。

启停作用于后续周期。已停用监听仍可执行手动扫描，已停用连接拒绝新的扫描和拉取任务。回退周期功能时设置 `platform.pulls.listeners.schedule-enabled=false`，由现有执行链处理已入库任务、通知与验收。V7 为增量迁移，回退周期触发时保留监听、基线和交付记录。

## PR7 运行与任务详情

`/services` 显示配置、最近健康观测、监听和关联任务。`/tasks` 支持任务类型（推送/拉取）、连接、状态和北京时间日期筛选，默认展示含今天的近 30 个自然日；重置恢复默认范围。筛选栏下展示全部匹配任务的总量、成功数（`SUCCEEDED`）、失败数（`FAILED`/`REJECTED`）、同步数据量及推送/拉取对比，不受列表分页影响。同步量仅累计成功任务文件大小；同一拉取交付被多个成功任务复用时分别计入，属于业务数据量。趋势按创建时间归入北京时间的日、周（周一开始）或月，首尾周期只统计所选日期内的任务；历史值随当前任务状态变化。`period=day|week|month` 默认为 `day`，最多展示 366 个周期，超出需缩短范围或改选周/月。图表附带可展开的精确数据表，无 JavaScript 时仍可查看。控制台各页面的时间统一显示为北京时间（Asia/Shanghai）。详情按执行快照显示文件、产品或拉取单元、通知和回执。默认每两秒刷新详情状态，使用 `platform.console.refresh-millis` 可配置间隔。页面隐藏时停止请求，查询失败时保留上次取样。

有权限的操作员可补发指定未确认通知，或者提前核对待确认的发布结果。补发使用原通知 ID 和固定报文。发布核对只读取现存标记与冻结清单并验证。如果证据仍不足，原任务保持待核对，由正常恢复链继续处理。浏览器表单携带一次性请求标识，管理操作存入 `console_operation`。

`/config/push` 配置回调地址和推送绑定，`/config/pull` 配置拉取目录和来源。调用方连接授权和回调基础地址从数据库读取，页面可以修改已登记地址的路径。`/config/routes` 可继续查看汇总。若需撤掉新增运维操作，部署代理可限制 `/tasks/**/recheck` 与 `/tasks/**/resend` 的 POST，保留运行状态和原任务执行链。

## PR8 部署与恢复

默认监听回环地址。同一 schema 可启动多个新版平台实例。任务、通知和扫描按数据库领取状态及超时恢复。发布结果未知时保留待核对状态并有界退避，操作员可在既有控制台发起只读复核。部署、备份及回退见 [部署和恢复](doc/deploy/single-node.md)。

## 测试、迁移与回退

纯单元、页面及真实 FTP、FTPS 和 SFTP 适配器测试可执行 `./mvnw test`。`./mvnw -B clean verify` 必须设置 `TEST_DB_URL`、`TEST_DB_USERNAME`、`TEST_DB_PASSWORD`。默认 URL 数据库名须以 `_test` 结尾，禁止内嵌凭据、查询参数和片段，拒绝与 `DB_URL` 相同的连接。经明确授权后设置 `TEST_DB_ALLOW_LOCAL=true` 才允许回环地址上的同一非系统数据库。真实协议服务仅监听回环地址并使用临时目录。完整验收另设 `TEST_BROWSER_EXE` 指向 Chrome/Chromium，`TEST_PG_BIN` 指向 PostgreSQL 工具目录。备份演练使用 `_test` 库和可创建临时数据库及测试登录角色的账号。另执行 `node src/test/js/console.test.cjs` 和 `node src/test/js/task-refresh.test.cjs` 和 `node src/test/js/task-statistics.test.cjs`。测试覆盖 V1→V16、含固定推送记录的 V4→V16、测试专用 V9000、实际进程和发布恢复、领取和重试。

首次启动由 Flyway 在应用 schema 建立迁移历史与 `platform_metadata`，通过 `PlatformMetadata` 实体和 `JpaRepository` 读写。Hibernate 使用 `ddl-auto=validate` 校验映射，关闭 Open Session in View；不自动创建或修改表。V1 只保存平台元数据，不预建业务表。后续升级新增 Flyway 迁移，不改写已执行 SQL。JPA 改造兼容已有 V1 表，不需要删表或重新建库。测试专用迁移不进入应用 JAR。失败迁移直接阻止启动，不执行 Flyway clean。

PR2 的生产 V2 新增 `endpoint`、`endpoint_revision`、`endpoint_probe`、`endpoint_operation` 及索引 / 外键；V1 未改写。原测试专用 V2 改名为 V3，不进入应用 JAR。回退 JAR 时保留全部新增数据及 Flyway 历史；旧版不会提供连接配置。Flyway 可能因旧代码找不到已应用 V2 而拒绝启动，应保留 V2 迁移资源发布回退包，不通过删表 / 删历史绕过校验。

CI 位于 [.github/workflows/ci.yml](.github/workflows/ci.yml)，使用原生隔离 PostgreSQL 13.23 执行同一 `clean verify`，没有 Docker 或客户凭据。迁移/数据备份由 DBA 负责；回退代码保留数据库与历史，PR-01 的 V1 为新增基础表，回到旧骨架无需删除它，但旧版本不具备这些页面和安全配置。发生破坏性升级时不能只回退 JAR，须先评估对应迁移。

PR-01 的实际命令与验收结果见 [实施记录](doc/pr/PR-01_实施记录.md)。未授权提交或创建远端 PR；当前修改留在工作区。

PR2 的实际测试与限制见 [PR2 实施记录](doc/pr/PR-02_实施记录.md)。

## 需求与开发计划

从 [开发 PR 总览](doc/pr/00_开发PR总览.md) 开始，再读 [公共实现约定](doc/pr/01_公共实现约定.md)。
首个任务使用 [PR-01 执行提示词](doc/pr/99_PR-01执行提示词.md)。

数据库选型已按用户新增指示记录为 PostgreSQL。开发实施约定调整为 local、数据库集成测试/CI、prod 统一 PostgreSQL，不保留 H2 运行/替代测试方案；具体数据库版本未由用户指定。

`doc/` 中事实需求依据、边界约定为 V1.2，推送和拉取流程为 V1.1；保留 SFTP、多监听、统一入口、回执与 F/I/D/Q 分类，不覆盖已有用户修订。
`doc/pr/` 中 8 份 PR 按编号逐个执行；实施情况以对应实施记录为准，不把计划编号视为 GitHub PR 编号。

代码仓库：`breezePeak/sharing_platform`；现有 Maven 工程：`sharing_platform/`。

本次生成日期：2026-11-13。
