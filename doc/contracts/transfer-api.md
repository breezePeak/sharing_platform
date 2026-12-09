# 任务接口契约（PR-03/04/05）

本页描述 JSON 任务受理和查询。新建 PULL 任务的中心回调使用 XML，详见 [拉取回调](provisional/legacy-xml.md#拉取回调)。JSON 拉取通知和验收回执用于升级前已保存旧回调配置的任务。

## 调用方与配置

任务受理、查询和拉取验收从数据库 `transfer_caller` 表读取调用方、授权连接和回调地址。只有一个调用方时自动使用该配置。多个调用方通过 `X-Caller-Id` 选择路由和数据范围。生产代理按可信来源重设该请求头，并限制可访问的 API。管理员配置方式见 [使用手册](../使用手册.md#配置连接和调用方)。

通知 URL 只允许 HTTP(S)，且不跟随重定向。没有配置调用方时返回 `503 CALLER_NOT_CONFIGURED`。多调用方未指定名称时返回 `400 CALLER_REQUIRED`，指定未知名称时返回 `400 CALLER_NOT_CONFIGURED`。

通过「路由配置」保存的推送规则存储在数据库 `push_route` 表。新任务必须通过 XML `type` 或 JSON `sourceCode` 选择规则。源目录为本地绝对路径。网页配置的目标为 FTP 绝对目录，迁移保留的相对目标按 `endpoint.writeRoot` 解释。解析后的 `targetPath` 必须等于允许的目标或位于其下。路由通知 URL 可省略并继承调用方 URL。禁用路由返回 400 `ROUTE_DISABLED`，找不到规则或配置不全返回 `ROUTE_NOT_CONFIGURED`。

任务快照包含实际源目录、目标范围、连接修订和通知 URL，与任务同事务保存。更改规则后，已受理的任务继续使用原快照。

## 查询推送产品类别

`GET /api/transfers/push-product-types` 返回当前已启用且连接可用的全局推送产品类别，按 `sourceCode` 排序。没有符合条件的规则时返回空的 `productTypes`。接口禁止缓存。

```json
{
  "callerId": "center",
  "productTypes": [{"sourceCode":"weather","routeVersion":"web-3","endpointId":"<uuid>",
                    "endpointName":"联调目标","protocol":"FTP","targetPath":"/deliver"}]
}
```

`sourceCode` 用于 JSON `sourceCode` 和 XML `type`。`targetPath` 是解析后的远端目录。需要生成按文件推送的任务单时，通过仓库目录接口查询文件路径及其对应的路由版本。

## 可选推送连接

`GET /api/transfers/push-endpoints?sourceCode=weather` 返回该推送规则对应的已启用连接。

```json
{"endpoints":[{"endpointId":"<uuid>","name":"联调目标","protocol":"FTP"}]}
```

## 查询推送仓库目录

`GET /api/transfers/push-source-tree?sourceCode=weather` 查询 `weather` 推送规则所配置的源目录。路由和连接须启用。接口禁止缓存。

```json
{
  "routeVersion": "web-3",
  "entries": [
    {"path":"incoming","type":"DIRECTORY"},
    {"path":"incoming/雨量.bin","type":"FILE","sizeBytes":123},
    {"path":"待处理","type":"DIRECTORY"}
  ]
}
```

省略 `path` 时从仓库根开始。指定 `path=incoming` 时返回该子目录下的条目。默认递归，`recursive=false` 只返回直属条目。结果按仓库根下的相对路径排序，包含空目录，跳过链接、特殊文件和无法写入任务单的路径。文件是否就绪由推送预检判断。

单次最多扫描 5,000 个条目、递归 32 层。超限返回 `422 SOURCE_TREE_LIMIT`，可缩小 `path` 范围或逐层查询。非法相对路径返回 `400 INVALID_SOURCE_PATH`，找不到子目录返回 `404 SOURCE_PATH_NOT_FOUND`，目录访问被拒返回 `403 SOURCE_ACCESS_DENIED`，读失败返回 `503 SOURCE_UNAVAILABLE`。响应中的路径和版本可用于[按文件推送 XML 任务单](provisional/legacy-xml.md#按文件推送)。

## 创建与重放

`POST /api/transfers/tasks`，`Content-Type: application/json`。请求上限 32 KiB，未知字段拒绝。`taskId` 是调用方范围内的外部业务号，`taskRecordId` 是平台内部号。根目录引用和 endpoint 均由服务端预配置；路径必须相对于受控根目录。

推送示例：

```json
{"taskId":"job-001","direction":"PUSH","endpointId":"<uuid>","sourceCode":"weather","targetPath":"batch/001","products":[{"productId":"product-1","productPath":"products/product-1","productName":"示例产品"}]}
```

PULL 请求字段见 [来源配置](#pull-来源配置与源清单)和[用监听配置执行单次拉取](#用监听配置执行单次拉取)。

新受理返回 HTTP 202：

```json
{"taskRecordId":"<uuid>","taskId":"job-001","accepted":true,"reused":false,"executionStatus":"QUEUED"}
```

同一调用方和任务号、相同规范化业务内容返回 HTTP 200，`reused=true`，保留原配置修订和任务号。方向、endpoint、来源代码、路径或产品范围变化返回 409 `TASK_ID_CONFLICT`。产品顺序和 JSON 属性顺序不影响指纹。产品显示名参与比较。调度 XML 与 JSON 的回调合同不同，跨格式重复使用同一调用方和任务号返回 409。配置编辑后重放原请求仍按原快照比较。受理事务失败返回 500。

错误体为 `{"code":"..."}`。常见状态为 400 `INVALID_TASK` / `ENDPOINT_DISABLED` / `CALLER_REQUIRED`，403 `ENDPOINT_FORBIDDEN`，404 `TASK_NOT_FOUND`，409 `TASK_ID_CONFLICT`，413 `REQUEST_TOO_LARGE`（请求体超过 32 KiB），503 `ENGINE_NOT_READY` / `NOTIFICATION_NOT_CONFIGURED`。

## 查询与文件分页

`GET /api/transfers/tasks/{taskRecordId}` 只返回当前调用方的任务、产品、执行状态、阶段、验收状态和各通知摘要。PUSH 清单冻结后另返回 `totalFiles`、`totalBytes`、`uploadedBytes`、`verifiedFiles`、`verifiedBytes`；上传和已验证字节分别统计，字节到 100% 仍须等待发布与通知。新增 `uploadTrafficBytes`（交给协议流的累计上传字节）、`readbackBytes`（业务文件实际回读字节，包含重复核验）、`retransmittedBytes`（逐文件累计上传减业务高水位之和，最小为 0）与 `routeVersion`。控制文件/探测流量不计业务进度。`uploadedBytes` 按逐文件高水位去重且不超过 `totalBytes`；`verifiedBytes` 只累计验证通过的唯一文件。流内每 8 MiB 或 1 秒及结束/异常刷新，不为每个缓冲区写库。`GET /api/transfers/tasks/{taskRecordId}/files?page=0&size=50` 限 `size=1..100`。PUSH 清单冻结前返回 `manifestFrozen=false`、`totalFilesKnown=false` 和空 `files`；冻结后返回 `totalFiles` 及逐文件产品 ID、相对路径、字节数、SHA-256 和验证状态。文件数不等于产品数。

PUSH 的 `fileCount` 可选；提供时必须等于 `products` 数量。每个产品对应受控源根目录下的非空产品目录。默认拒绝零字节文件及 `.tmp`、`.part`、`.crdownload` 后缀，可通过 `platform.transfers.allow-zero-byte-files` 和 `platform.transfers.temporary-suffixes` 调整。PUSH 连接需配置 `writeRoot`、`probeDirectory` 和 `localSourceRef`；预检在探测目录实际写入、回读、改名并清理。预检通过后的 PRECHECK 通知获关联 ACK 前不上传业务文件。

交付位置为 `targetPath/sourceCode/taskRecordId/productId/相对路径`（未提供 `sourceCode` 时使用安全的调用方 ID）。平台完整回读业务文件，校验任务根目录中的 `_manifest.xml`，最后发布 0 字节的 `<taskId>.ok`。发布结果不明时状态为 `RECONCILING`，不发失败完成单；重入先回读标记和清单，再决定是否续发。确认发布后执行状态为 `SUCCEEDED`，阶段进入 `NOTIFYING`；COMPLETE ACK 与阶段 `COMPLETE` 同事务提交。已确认成功的 COMPLETE 通知列出全部原产品及相对交付路径；通知补发不重新传输。

### 推送和拉取交付清单

交付目录中的 `_manifest.xml` 使用 UTF-8。新版根节点为 `<manifest version="2">`，属性 `taskId` 为原任务单编号，`taskRecordId` 为平台任务记录 ID，`direction` 为 `PUSH` 或 `PULL`。推送另有 `productCount`，拉取另有交付单元的 `transferId`。`directory` 条目的 `path` 包括空目录。`file` 条目记录相对于交付根的 `path`、字节数 `size` 和校验后的 `sha256`，推送文件路径包含产品目录并单列 `productId` 属性。

接收端仅消费有对应 0 字节普通文件 `<taskId>.ok` 且清单有效的交付。新任务的 `taskId` 须能安全用于文件名，支持中文和内部空格，路径分隔符、系统保留名和超长文件名返回 `INVALID_TASK`。拉取交付根目录的业务条目与任一控制文件重名（包括大小写差异）时报告 `PUBLICATION_CONTROL_NAME_CONFLICT`。历史交付和已生成的通知保留原样，升级前已固定的推送清单继续使用其原始版本。

## 通知与 ACK

测试处理器产生阶段结果时，结果和通知在同一事务保存。通知按配置 URL 发送 JSON，例如：

```json
{"notificationId":"<uuid>","taskRecordId":"<uuid>","taskId":"job-001","stage":"COMPLETE","result":"SUCCEEDED"}
```

接收端必须返回 HTTP 2xx 和 JSON `{"accepted":true,"notificationId":"<原编号>","taskRecordId":"<原内部任务号>"}`。仅 2xx 不算 ACK。响应丢失或关联不符按同一编号与原报文重发；默认最多 5 次，之后保留 `NEEDS_ATTENTION`。通知补发不重新调用传输处理器。`PRECHECK` 与 `COMPLETE` 为不同阶段，每阶段只允许一个有效结果。
失败结果包含可用的 `errorType` 和 `errorDetail`，不会把底层异常原文或凭据自动写入通知。

## 运行边界

任务到期后由固定大小线程池领取；线程池满时记录留在数据库。进程重启后，失去心跳超过 5 分钟的领取可恢复，旧领取身份不能覆盖新结果。任务和通知记录不因关闭入口而删除。当前实现不提供手动重置 `NEEDS_ATTENTION` 的操作；运维恢复入口随后续监控阶段补齐。

## PULL 来源配置与源清单

可在受限的外置 Spring YAML 中配置拉取来源，平台会为尚未绑定的来源生成停用的监听。API 拉取任务以 `listenerId` 选择由旧版拉取来源管理的监听，调用方须同时获得连接和来源授权。

```yaml
platform:
  pulls:
    intake-enabled: true
    sources:
      weather:
        endpoint-id: <已配置连接的 UUID>
        source-path: incoming
        local-root: D:/sharing/delivery
        caller-ids: [scheduler]
        recipient-id: business
        access-base: smb://business-share/weather
        scan-depth: 1
        observation-seconds: 60
        validation: HASH
        acceptance-seconds: 86400
```

使用外置来源配置时，连接需设置 `readRoot`，本地落地目录须已存在。业务调用方和接收方须在数据库 `transfer_caller` 表具备连接授权。

`sourcePath` 相对连接 `readRoot`，必须处于来源 `source-path` 或其子路径。`/` 表示连接读取根。BASIC 的 `scan-depth=0` 将路径本身作为单元，`1..8` 在指定层级匹配单元，`-1` 递归匹配 `FILE` 单元。PACKAGE_DIR 递归保留目录、空目录和文件。业务单元上限 10000，单元内文件及目录合计上限 100000、递归层级上限 32。

BASIC 直接扫描业务文件，按间隔达到 `observation-seconds` 的相同观察累计稳定次数。部分扫描失败不会累计。版本记为 `SIZE_MTIME_SET / WEAK`，`expectedHash` 为 `null`。

HASH 的来源路径应为目录。上游写完业务文件并保存 `A_manifest.json` 或 `A_manifest.xml` 后，在同一目录另建一个 0 字节的 `A_manifest.json.ok` 或 `A_manifest.xml.ok`。平台发现空标记后读取对应清单。深度 0 和 1 扫描目录内的直属标记，深度 2 也扫描下一层子目录，`-1` 递归扫描。每份就绪清单形成一个独立批次，列出的文件路径相对于清单目录。清单使用 UTF-8，最大 1 MiB。

```json
{"version":"upstream-v1","files":{"nested/a.bin":"<64 位 SHA-256 小写十六进制>"}}
```

```xml
<manifest version="upstream-v1">
  <file path="nested/a.bin" sha256="64 位 SHA-256 十六进制"/>
</manifest>
```

平台只拉清单中的业务文件。标记路径和对应清单的内容摘要用于区分批次及版本，`version` 保留上游版本说明。通知中的 `totalFiles/totalBytes` 统计业务文件，`controlFiles/controlBytes` 单独统计清单和空标记。

## PULL 查询、通知与验收

任务详情的 `deliveries` 逐单元返回 `transfer_id`、`source_version`、版本依据与强弱、技术状态、验收状态、原因、位置及超时提醒时间。文件分页返回 `transfer_id`、`relative_path`、`size_bytes`、`downloaded_bytes`、`expected_hash`、`actual_hash`、`verified`。待就绪单元使整单总量保持未知，但已冻结单元仍可分页查询。`downloadedBytes` 与 `verifiedBytes` 分开；按整文件持久化，不提供文件流内实时百分比。

交付唯一键包含 endpoint、规范源路径、单元规则、版本依据/值、稳定落地根/映射、接收方及校验等级。新 API taskId 命中相同交付时建立关联并复用，普通内部重试、通知补发和业务拒绝均不创建新一轮。不同接收方、落地目标或校验要求独立交付。范围首次完整扫描固定本次单元范围，后续只复查这些单元；空范围记录 `NO_NEW_DATA`，没有 transferId 或假验收通知。

### 用监听配置执行单次拉取

向 `POST /api/transfers/tasks` 提交以下请求。

```json
{
  "taskId": "pull-once-123",
  "direction": "PULL",
  "endpointId": "已授权的连接 ID",
  "listenerId": "监听 ID"
}
```

调用方须获连接和旧版拉取来源授权。新任务引用共享规则配置页管理的拉取规则时返回 `403 SOURCE_FORBIDDEN`。省略 `sourcePath` 时使用监听范围，也可提供更窄的相对路径。拉取请求出现旧字段 `sourceId` 或 `targetPath` 会返回 `400 INVALID_TASK`。API 可引用停用的旧版监听，连接须保持启用。命中基线的版本跳过交付，无其他单元时返回 `NO_NEW_DATA`。

任务查询返回 `triggerType`（`API`、`MANUAL`、`SCHEDULE`）、`listenerId` 和 `listenerRevision`。监听管理页按运行记录列出新建或复用的任务。文件匹配表达式用于发现单元。只要实际单元边界、规范路径、版本依据和交付范围一致，重叠的匹配规则共享同一交付。版本依据或单元边界无法安全对齐时，保存或受理返回范围冲突。

下载中源属性/集合变化会终止旧基准轮次、清零稳定观察并返回候选阶段。重新满足就绪条件后使用新 transferId；强清单版本未变化但观察基准已失效时，同样保留旧轮次历史后切换新轮次。该行为仅用于已记录的 `SOURCE_CHANGED`，不用于普通网络重试、通知补发或业务拒绝。

技术检查通过后，发布意图先落库，再优先同文件系统移动到 `pending/transferId/`。复制或移动结束后核验业务文件，发布并核验 `_manifest.xml`，最后创建 0 字节的 `<taskId>.ok`。每个交付单元都使用所属任务的原任务单编号。**接收方必须忽略缺少有效标记的目录。** `access-base` 只允许有主机名的 HTTP(S)/SMB 映射，不接受 `C:/...`、`file://...` 充当业务访问位置；应用不实现该映射的读取服务，业务可达性须部署联调验证。

### 历史拉取任务的 JSON 通知与验收

本节适用于升级前按旧配置受理的拉取任务。每个交付只生成一份固定 `PULL_RESULT` 通知；关联多个任务时所有任务都能查询该通知。成功内容示意：

```json
{"notificationId":"<uuid>","taskRecordId":"<首次任务 uuid>","taskId":"job-002","stage":"PULL_RESULT","result":"TECHNICALLY_PASSED","transferId":"<uuid>","sourceVersion":"<64 位摘要>","unitType":"PACKAGE_DIR","versionBasis":"MANIFEST_SHA256","versionStrength":"STRONG","totalFiles":1,"totalBytes":123,"controlFiles":2,"controlBytes":256,"validationLevel":"HASH","dataLocation":"smb://business-share/weather/pending/<transferId>/","completionMarker":"job-002.ok","files":[{"path":"nested/a.bin","size":123,"expectedHash":"<源基准>","actualHash":"<落盘摘要>"}]}
```

失败通知 `result=FAILED`，包含原因，不带有效 `dataLocation` 或 `validationLevel`，不启动业务验收。发布结果不明保持 `PUBLISHING / PUBLICATION_UNKNOWN` 并核对已保存意图；不能贸然发失败通知。通知 ACK 仍按上节回显原 notificationId 和 taskRecordId，丢 ACK 仅补原通知。

接收方调用 `POST /api/sharing/pull/confirmations`。配置了多个调用方时，请求通过 `X-Caller-Id` 指定接收方名称。请求限制 32 KiB，并拒绝未知字段。

```json
{"transferId":"<uuid>","sourceVersion":"<通知中的完整摘要>","result":"ACCEPTED"}
```

失败回执用 `result=REJECTED`，且 `reason`（1..1000 字）与 `category`（1..100 字）必填，例如 `SOURCE_QUALITY` 或 `LOCAL_COPY_DAMAGED`；分类是接收方提供的业务说明，不自动触发重新下载。调用方名称必须等于冻结的 `recipient-id`，并校验源版本、当前轮次及技术通过且已发布。通知 ACK 尚未到达也可验收。

成功响应为 HTTP 200：`{"received":true,"transferId":"...","outcome":"RECEIVED"}`。相同内容重复为 `DUPLICATE`；旧轮次为 `HISTORICAL`（只记历史）。错误版本、未发布交付或矛盾终态为 409 `CONFIRMATION_CONFLICT`，冲突记录先提交，原状态不覆盖；伪造接收方 403 `RECIPIENT_FORBIDDEN`，未知交付 404 `TRANSFER_NOT_FOUND`。同源不同版本仍可分别验收。

全部必需单元 ACCEPTED 才汇总任务 SUCCEEDED；尚有待就绪或待验收项时保持处理中，即使已有失败也在逐项结果保留；全部结束且有失败才为 FAILED。验收超时仍为 PENDING，并记录 `acceptance_reminded_at`，不自动成功、不无限重下业务坏数据。已发布内容和路径在验收后继续保留。

`PullProcessor.redeliver(transferId, repairReason)` 是受控运维服务方法，没有公开重跑端点；重新核对原源基准、原子切换当前轮次并保留历史关联，以新 transferId 交付。若源版本已变则拒绝该方法，改为正常新源版本任务。回退仅关闭 `platform.pulls.intake-enabled`，继续提供已经发出的查询、通知和回执。

## PR4 恢复、排序与会话限制

清单版本仍为 1，文件按 `(productId, relativePath)`、目录按完整相对路径使用 Java `String.compareTo`（UTF-16 字典序）；扫描、JPA 重载、源比对、清单序列化和文件分页使用同一顺序，不依赖 PostgreSQL 默认 collation。新任务另存清单原字节；历史记录重新按同一原规则生成并核对原 SHA-256，不更新基准摘要。

仅固定任务目录内、编号与当前任务匹配、有对应持久化发布意图、内容是预期控制文件完整字节或前缀的 manifest/READY 临时文件可清理重写。外来临时文件、无法确认归属的文件和额外业务文件仍阻止发布；正式成果不删除。READY 已存在时必须同时绑定任务、清单摘要、产品数并验证目标集合；结果不明继续 `RECONCILING`，不发失败完成单。

业务会话使用 endpoint 修订的 `timeoutSeconds` 作为无进展期限；上传与回读进展续期，超时关闭实际会话。探测使用原总时限。端点行锁串行化业务 claim 和探测创建，稳定 endpointId 下共享 `concurrency`；并存修订取较小限制。任务满额留库，无 worker 等名额；不同端点可并行。领取、阶段、进度、冻结和发布意图受当前 claim 约束，原结果/outbox 与 ACK/恢复事务保持一致。
