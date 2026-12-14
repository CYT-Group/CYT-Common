# CYT Common API 对外接入文档

面向需要通过 CYT Common 调用外部平台的业务系统。本指南说明如何领取调用身份、发起请求和处理结果。接口参考以生产 OpenAPI 为准，逐项提供 HTTP 方法、路径、请求字段、响应 Schema 和调用示例。

## 五分钟接入

1. 向管理员提供调用系统标识、所需操作标识和预计调用量，领取网关基础地址及独立 API Key。
2. 在业务后端设置 `CYT_API_BASE` 和 `CYT_API_KEY`。浏览器和移动端通过自己的业务后端访问网关。
3. 从网关登录页点击“在线文档”，或解压“下载接入包”后打开 `START_HERE.html`。按平台、模块或操作标识查找接口，也可将 `openapi.json` 导入 API 客户端。
4. 使用已授权的只读接口联调。以下例子使用 `docusign.templates.list`，地址和授权以管理员交付为准。

```bash
curl --fail-with-body --request POST \
  "$CYT_API_BASE/integrations/docusign/templates/list" \
  --header "Authorization: Bearer ${CYT_API_KEY}" \
  --header 'Content-Type: application/json' \
  --data '{"page_size":1}'
```

生产网关为 `https://cyt-common-wmemf5uxya-uc.a.run.app`，也可使用管理员交付的访问域名。`GET /health` 无需业务 API Key，可检查服务和数据库连通状态。业务授权需单独调用只读操作确认。本地 Java 服务默认使用 `http://127.0.0.1:8189`。

## 鉴权与调用权限

- API Key 通过 `Authorization: Bearer <API Key>` 发送，由网关解析所属系统。将 Key 保存于业务后端的密钥存储或环境变量。
- 已配置 Google 服务账号身份的调用方也可在同一请求头发送 Google ID token。`aud` 使用网关管理员指定的 audience，服务账号须映射到已启用的调用系统。
- 接口目录表示网关可提供的能力。实际调用仍检查系统状态、操作授权、拒绝规则、配额和上游凭据。只读操作也需要授权。
- `X-System-Id` 适用于显式启用开发身份的环境。生产接入使用 API Key 或已配置的 Google 服务账号身份。

## 通用请求与返回

大多数操作使用 `POST /integrations/{platform}/{resource}/{action}`，请求体直接传 JSON 参数。无参数的操作传 `{}`。请求字段、枚举、默认值和长度限制以接口 Schema 为准。

- `X-Trace-Id` 可选，用来关联业务日志和网关记录。
- 支持幂等的操作可传 `Idempotency-Key`。需要幂等键的操作应使用稳定的业务请求号，长度最多 128 字符。接口同时要求 `request_id` 时，两者传同一值。重试时沿用原键和原参数。
- `PUT /integrations/nas/objects/upload` 使用原始文件字节。`filename`、`folder`、`key`、`bucket` 放在 query，提供准确的 `Content-Length` 及文件 `Content-Type`。该操作要求独立精确授权，单次上传超时后先核对目标对象。
- `POST /integrations/nas/folders/create-batch` 在 MinIO 桶内按相对路径批量创建多级目录。需精确授权 `nas.folders.create_batch`，并按 `data.items` 查看已创建、已存在和失败的目录。 [批量建目录请求示例](synology-nas-api.md#minio-桶内的目录)
- `POST /integrations/nas/objects/thumbnails` 按素材键批量返回图片缩略图或视频首帧，直接用于素材列表。 [缩略图请求示例](synology-nas-api.md#批量获取素材缩略图)

成功时从 `data` 读取业务结果。SDK 的 `call` 直接返回 `data`。以下为统一响应结构示例，具体字段随操作变化。

```json
{
  "ok": true,
  "data": {},
  "meta": {
    "trace_id": "example-trace-id",
    "latency_ms": 42,
    "platform": "docusign",
    "quota": "30/min",
    "mock": false
  }
}
```

`meta.mock=true` 表示模拟响应。若 `data` 有 `partial` 或 `errors`，逐项核对执行结果。普通分页按对应接口返回的游标续查。聚合接口返回 `page.has_more` 为 `true` 时，按该接口协议将 `page.next_cursor` 传给后续请求，并保持原筛选条件。

失败时返回 `ok=false` 和 `error`。`error.type`、`message`、`retryable` 表明错误类型和提示，部分错误还有 `code`、`trace_id`、`detail` 或 `retry_after`。排障时提供操作标识、时间、HTTP 状态和 `trace_id`。

- `401 / 403` 检查凭据、调用系统状态及接口授权。
- `404 / 422` 检查接口路径、资源是否存在、字段和值。代理上传缺长度或超出大小限制时还可能返回 `411 / 413`。
- `409` 检查幂等键是否复用到不同请求。请求仍在执行或结果待确认时，先确认原请求结果。
- `429` 按 `Retry-After` 或 `error.retry_after` 等待，再按接口适用的重试策略执行。
- `502 / 503 / 504` 检查上游状态。写入超时或连接断开时，先核对业务状态，再决定是否重试。

## 批量调用

`POST /integrations/batch` 使用同样的 Bearer 认证和 JSON 请求。`calls` 可包含 1–100 项，每项的 `operation` 和 `params` 取自接口文档，支持幂等的项可传 `idempotency_key`。网关依次执行并逐项检查授权与配额。`stop_on_error=true` 在第一次失败后停止后续项。

```json
{
  "calls": [
    {"operation": "docusign.templates.list", "params": {"page_size": 1}},
    {"operation": "nas.objects.list", "params": {"max_keys": 10}}
  ],
  "stop_on_error": false
}
```

响应 `data` 内有 `batch_id`、`total`、`succeeded`、`failed` 和 `results[]`。`total` 是原请求项数。外层 `ok=true` 表示批次请求已处理，须检查 `results[]` 每一项的 `ok` 和 `error`。已执行项不会随其他项失败而回滚。代理上传需独立发起 PUT。

## Python 和 TypeScript

Python 3.10+ 可将接入包中的 `sdk/python/cyt_gateway.py` 加入模块搜索路径。

```python
import os
from cyt_gateway import Gateway

gateway = Gateway(os.environ["CYT_API_BASE"], os.environ["CYT_API_KEY"])
data = gateway.call("docusign.templates.list", {"page_size": 1})
```

TypeScript 在业务后端导入接入包中的 `sdk/typescript/index.ts`。

```typescript
import { Gateway } from "./sdk/typescript/index";

const gateway = new Gateway(process.env.CYT_API_BASE!, process.env.CYT_API_KEY!);
const data = await gateway.call("docusign.templates.list", { page_size: 1 });
```

原始文件上传使用 Python 的 `upload_file` 或 TypeScript 的 `uploadFile`。

## 全量接口目录

登录网关管理台后，在“接入文档”的“接口参考”中查看接口，或从页面下载内置接口接入包。旧地址 `/api-reference` 会跳转到管理台的接入文档。直接请求 `/api-reference/download` 或 `/api-reference/openapi.json` 需要有效的管理台会话凭证。

- 协作与签署：企业微信、Discord、DocuSign。
- 电商、支付与评价：Shopify、Stripe、PayPal、Judge.me、Trustpilot。
- 邮件、存储与产品数据：Gmail、Google Drive、Google Cloud Storage、群晖 NAS MinIO、RD 产品目录。
- 客服、ERP 与仓配：QuickCEP、领星、马帮、Winit。

`START_HERE.html` 支持按平台、模块、操作名称和请求路径检索，提供 HTTP、Python、TypeScript 示例和完整 Schema。`openapi.json` 保留生产目录的操作标识与契约，可用于导入客户端和生成代码。未登记的业务响应字段以对应上游契约和联调结果为准。

管理员可从网关“接入文档”选择调用方并导出专属接入包。专属接入包按授权提供调用方可用的内置和自定义接口。

## OA 组织通讯录

新接入系统使用 `POST /integrations/oa/directory/list`。在 Common「对外能力 → OA 办公协同 → 查询 OA 组织通讯录」中为具体调用方精确授权 `oa.directory.list`。通配授权无效。只读查询无需为 OA 创建调用方密钥。

先发布 OA 后端，再发布 Common。复用下文的门户通讯录连接和部门范围。OA 端开启 `CYT_PORTAL_DIRECTORY_ENABLED`，配置 `CYT_PORTAL_DIRECTORY_QUERY_TOKEN` 和 `CYT_PORTAL_DIRECTORY_SCOPES_JSON`，并完成一次全量同步。调用方使用自己的 Common 凭据，不传 caller。

```json
{"page": 1, "pageSize": 1, "departmentId": 12}
```

以下是成功响应中的 `data` 示例。

```json
{
  "page": 1, "pageSize": 1, "total": 3, "hasMore": true,
  "version": 5200000000000001, "syncedAt": "2026-12-14T01:00:00Z",
  "departments": [
    {"id": 12, "name": "销售部", "leader": {"userId": "WangWu", "name": "王五"}}
  ],
  "users": [{
    "userId": "ZhangSan", "name": "张三",
    "departments": [
      {"id": 12, "name": "销售部", "leader": {"userId": "WangWu", "name": "王五"}}
    ],
    "directManager": {"userId": "LiSi", "name": "李四"},
    "directReports": [{"userId": "ZhaoLiu", "name": "赵六"}]
  }]
}
```

- `userId` 是保留大小写的企微 userid。直属上级和下属来自 OA 员工档案，部门负责人由 OA 组织架构独立维护。上级和负责人未指定或不可见时省略，无可见直属下属时返回空数组。
- 每页默认 50 人，上限 200。可选 `departmentId` 只筛选主名单。关系覆盖授权范围内的可见人员，可跨部门、跨页。按 `hasMore` 翻页，每次带回首页的 `version`，收到 `409 directory_snapshot_changed` 后从第一页重读。版本只作相等比较。`syncedAt` 表示企微名单同步时间，OA 关系在每次查询时读取。
- 已接入 `POST /integrations/wecom/directory/list` 的系统可发送 `{"snapshot":{"include_organization":true,"page":1,"page_size":50}}`，同时需要原操作授权和 `oa.directory.list` 精确授权。响应保留 `userid`、`page_size`、`has_more`、`synced_at`，附带 `organization_included: true`、`direct_manager`、`direct_reports` 与 `departments[].leader`。续页保留开关和版本。两个入口共用 OA 配额。未开启时原快照、姓名搜索和实时通讯录均不附带 OA 关系。

## 门户企微通讯录

`POST /integrations/portal/directory/search-users`（`portal.directory.search_users`），请求示例 `{"keyword":"张三"}`。由调用方的 Common API Key 决定系统身份，再在门户配置该系统可见的部门。返回 `users`、`total`、`synced_at` 和 `version`。通过 `userid` 区分同名成员，保留原始大小写。门户首次同步成功后即可查询，后续同步由已有的管理入口和定时任务负责。

批量拉名单沿用 `POST /integrations/wecom/directory/list` 和既有的 `wecom.directory.list` 授权。首屏传 `{"snapshot":{"page":1,"page_size":50}}`，每页最多 200 条，可在 `snapshot` 内传 `department_id` 精确筛选部门。响应的 `departments` 可用作当前系统的部门下拉选项，`total` 是筛选后的可见人数。根据 `has_more` 请求下一页，后续页可带首屏的 `version`，例如 `{"snapshot":{"page":2,"page_size":50,"version":8}}`。收到 `409 directory_snapshot_changed` 后从第一页重拉。快照成员返回姓名、原始 `userid` 和可见部门。同名成员各自返回。省略 `snapshot` 的请求沿用原实时契约，可读取部门树和已授权的详细资料。

Common 使用 `PORTAL_DIRECTORY_BASE_URL` 和 `PORTAL_DIRECTORY_QUERY_TOKEN` 查询门户。门户须配置查询令牌和调用系统的部门范围。门户同步走内部实时入口，配置 `CYT_PORTAL_DIRECTORY_REFRESH_TOKEN`，其值与 Common 为同步调用系统设置的 `PORTAL_DIRECTORY_REFRESH_TOKEN_<SYSTEM>` 一致。同步沿用网关身份、操作授权和已绑定的企微应用。

### 企微自建应用成员搜索快照

`POST /integrations/wecom/directory/search-users` 可按调用系统启用持久化快照。在 Common 配置
`WEWORK_MEMBER_SEARCH_SNAPSHOT_SYSTEMS` 为逗号分隔的系统标识，例如 `rd`。启用后，网关每次
仍读取自建应用的可见部门、直接授权成员和标签范围，使用同一凭据和范围的完整快照查询姓名。
快照跨实例共用，超过 45 秒会尝试刷新，最多可使用 5 分钟内的结果。范围变化或快照缺失时，
网关发起刷新并返回 `503 directory_warming` 和 `Retry-After: 5`。适配器查询预算为 8 秒。

Redis 由 `GATEWAY_REDIS_CACHE_OPERATIONS` 按操作标识启用。配置 Redis 后，默认启用
`wecom.directory.search_users`，所有获准调用该操作的系统都可使用 Redis。已启用持久化快照的调用方
缓存完整快照，实时查询模式缓存部门成员扫描结果。两种模式共用 45 秒 Redis 有效期，每次仍核验应用
可见范围。缓存按环境、调用系统、应用凭据与可见范围隔离，并用 `CREDENTIAL_MASTER_KEY` 加密。

连接可用 Secret Manager 注入的 `WEWORK_MEMBER_SEARCH_REDIS_URL`，省略时复用 `REDIS_URL`。
Redis 缺失、超时或过期时，快照模式回读 PostgreSQL，实时模式沿用现有扫描流程。快照刷新租约和
最长 5 分钟的回退窗口仍由 PostgreSQL 管理。

### Shopify 店铺目录

`POST /integrations/shopify/stores/list` 可在 `GATEWAY_REDIS_CACHE_OPERATIONS` 中按接口启用。
通过 `GATEWAY_CACHE_REDIS_URL` 或已有的 `REDIS_URL` 连接 Redis。缓存加密保存已核验的店铺 ID、
名称、币种和时区，有效期 10 分钟。每次请求仍核对调用方授权、当前店铺凭据、Shopify 店铺身份
及应用可访问范围。Redis 不可用或未命中时，店铺展示资料走 Shopify 实时查询。

应用数据库迁移后，在候选版本接流量前，以目标系统身份调用
`POST /integrations/internal/wecom/directory-search-refresh`。请求须有 `wecom.directory.search_users`
授权，并携带与 `PORTAL_DIRECTORY_REFRESH_TOKEN_<SYSTEM>` 一致的 `X-Cyt-Directory-Refresh-Token`。
返回 `data.ready=true` 后可验证正常搜索。部署会缩到零的 Cloud Run 实例时，可定期调用这个
同步入口维护快照，调用方需为它使用单独的超时预算。刷新失败时，只有凭据及可见范围仍匹配的
有效快照可以继续使用。

## 专用业务路由

`POST /integrations/shopify/stores/list` 供客服系统 `cs` 核对店铺，依赖 `shopify.orders.list` 授权。请求传 `{"stores":["example.myshopify.com"]}`，每次最多 250 个域名。`data.stores[]` 按店铺返回核对状态，可取 `authorized`、`pending` 或 `unavailable`。授权店铺还可返回店铺 ID、名称、币种、时区和权限范围等字段。

## 供应商回调

以下地址供上游平台配置事件推送，由管理员按系统或账号配置验签凭据。回调使用对应平台的签名协议。

- `POST /integrations/docusign/webhooks/events` 或 `POST /integrations/docusign/webhooks/{system}/events` 接收 DocuSign 事件。传原始请求体及 `X-DocuSign-Signature-1`，响应包含 `ok`、标准化事件 `data` 和转发结果 `forward`。
- `GET /integrations/wecom/webhooks/{system}/events` 用于企业微信验证地址。Query 包含 `msg_signature`、`timestamp`、`nonce`、`echostr`，返回解密后的挑战文本。
- `POST /integrations/wecom/webhooks/{system}/events` 接收企业微信事件。Query 包含 `msg_signature`、`timestamp`、`nonce`，请求体为企业微信加密 XML，成功返回文本 `success`。
- `POST /integrations/stripe/webhooks/{account}/dispute-closed` 接收 Stripe 争议关单事件，使用原始 JSON 和 `Stripe-Signature` 验签。响应 `accepted` 表示事件是否属于接收范围。
- `POST /integrations/paypal/webhooks/{account}/dispute-closed` 接收 PayPal 争议关单事件，使用原始 JSON 和 PayPal 传输签名头验签。响应 `accepted` 表示事件是否属于接收范围。

## 上线核对

- 用生产网关和业务系统自己的身份验证一个已授权的只读操作，确认 `meta.mock=false`。
- 核对调用系统的操作权限和配额，针对写入、资金或删除操作使用接口规定的确认字段与幂等协议。
- 验证分页续传、部分成功、幂等冲突和超时后的核对流程。
- 业务日志保留 `trace_id` 和稳定业务编号，密钥留在后端密钥管理中。
