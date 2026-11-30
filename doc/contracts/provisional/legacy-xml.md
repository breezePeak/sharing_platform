# 调度系统 XML 任务接口与回调

依据《调度系统与数据云共享子系统接口设计》2.1.2 至 2.1.4 及三份配套 XML 样例。共享平台提供任务通知单地址 `POST /api/transfers/tasks`，接收 UTF-8 XML，媒体类型为 `application/xml` 或 `text/xml`。`/api/legacy/task-notices` 映射到同一处理。新任务异步受理返回空响应体的 HTTP 202，同一调用方重发等价任务返回 200。两种响应均通过 `Location` 响应头提供进度查询地址。

服务端按调用方和 `type` 匹配网页「推送配置」中的绑定。未建网页绑定时，使用 `platform.transfers.callers.<调用方>.routes.<type>`。路由指定连接、源目录引用和 FTP 目标目录。反馈单和完成单沿用部署配置 `xml-feedback-url` 和 `xml-completion-url` 的主机、端口，网页可以覆盖路径。原文规定两条调度端路径为 `/restful/cloudyingyong/doAsk` 与 `/restful/cloudyingyong/doComplete`。多个调用方时通过 `X-Caller-Id` 选择配置。

## 任务通知单

```xml
<root>
  <taskId>job-001</taskId><type>P6D-01</type>
  <fileCount>1</fileCount>
  <satellite>GF7</satellite><orbitId></orbitId><sensorId></sensorId>
  <createTime>2020-05-17 16:52:32</createTime><rtaskId>request-001</rtaskId>
  <productList>
    <product>
      <productId>e52ffd79-7c58-48c8-a6f5-a9334c0261de</productId>
      <productName>示例产品</productName><productPath>products/product-1</productPath>
    </product>
  </productList>
</root>
```

`fileCount` 必须等于 `product` 节点数。`productId` 接受字段表的 32 字符字符串和样例中的标准带连字符 UUID。`taskId`、`type`、`createTime` 及产品的 ID、名称、相对路径均必填。`satellite`、`orbitId`、`sensorId` 可为空，`rtaskId` 为预留字段。同一 ID 的相同产品条目可重复出现，文件只传输一次，完成单按原顺序回传所有条目。同一 ID 指向不同产品内容时拒绝任务。平台禁用 DTD、外部实体和 XInclude，保留 32 KiB 请求上限、4096 个节点和 16 层深度限制。

## 任务通知反馈单

`doAsk` 包含 `taskId`、`type`、`result` 和 `rejectrason`。结果 0 表示预检通过，1 表示拒绝。

```xml
<root><taskId>job-001</taskId><type>P6D-01</type><result>0</result><rejectrason></rejectrason></root>
```

## 任务通知完成单

`doComplete` 按《03-二级调度最终完成后反馈.xml》输出 `taskId`、`type`、整单 `status` 和大写开头的 `ProductList`。每条原产品包含 `productId`、`productName`、交付相对路径 `productPath`、单产品 `status` 和 `reason`。完成单按样例省略 `fileCount`、`satellite`、`orbitId`、`sensorId` 和 `createTime`。

样例整单及单产品状态 0、1、2、3 分别表示成功、失败、作废删除和更改。本接口从推送结果生成成功或失败，作废和更改的发起方式未在原接口定义。整单失败的目录无有效交付。

两张回调都是异步 POST。原文未定义响应体，平台以 HTTP 2xx 记录送达。成功反馈送达后执行推送。两个通知地址在受理时固定，补发使用原地址和原报文。相同调用方和任务号在 JSON 与调度 XML 之间提交时返回 409，避免复用绑定了其他回调协议的任务。

## 拉取回调

定时监听、手动扫描和单次 API 拉取共用「路由配置」顶部维护的中心 `doAsk`、`doComplete` 地址。XML 推送也使用这一组地址。监听产生的任务由共享平台分配 `taskId`，单次 API 任务使用调用方提供的任务号。每条拉取规则可选择自己的落地位置和交付访问地址，中心任务类型默认 `PULL`。

扫描确认文件就绪后固定清单，向中心发送 `doAsk`。拉取报文在原四个字段之后追加 `pullInfo`。文件路径相对 FTP 连接的读取根，`sizeBytes` 为文件字节数。源清单提供校验摘要时，附带 `sha256`。中心返回 HTTP 2xx 后开始下载，回调失败时重发原清单。

```xml
<root>
  <taskId>pull-001</taskId><type>PULL</type>
  <result>0</result><rejectrason></rejectrason>
  <pullInfo><fileList>
    <file><path>incoming/weather.bin</path><sizeBytes>123</sizeBytes></file>
  </fileList></pullInfo>
</root>
```

文件经技术校验并发布后，以同一 `taskId` 和 `type` 发送 `doComplete`。每个新交付单元的 `productId` 是交付编号，`productPath` 为接收方可访问的交付目录地址。传输失败时报告失败状态和原因。源内容变化使原任务失败，监听重新发现就绪版本后创建新任务，重新发送清单。回调重试复用原报文。新拉取任务的通知流程在 `doComplete` 获得 HTTP 2xx 后结束。
