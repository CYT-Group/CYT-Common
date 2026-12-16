# CYT Common API 接入与能力设计

业务系统通过 Common 调用 OA 等内部服务和第三方平台。这里汇总接入步骤、授权方式、业务接口示例和能力设计。各环境实际可用的操作与字段以该环境导出的 OpenAPI 和调用方授权为准。

| 需要做什么 | 查看章节 |
| --- | --- |
| 首次发起请求 | [五分钟接入](#五分钟接入) · [鉴权与调用权限](#鉴权与调用权限) · [通用请求与返回](#通用请求与返回) |
| 查询组织关系或选择员工 | [OA 组织通讯录](#oa-组织通讯录) · [门户企微通讯录](#门户企微通讯录) |
| 同步买家评价 | [CS 产品评价](#cs-产品评价) |
| 批量调用或使用 SDK | [批量调用](#批量调用) · [Python 和 TypeScript](#python-和-typescript) · [全量接口目录](#全量接口目录) |
| 配置业务路由和回调 | [专用业务路由](#专用业务路由) · [供应商回调](#供应商回调) · [上线核对](#上线核对) |
| 维护网关 | [能力设计与审阅记录](#能力设计与审阅记录) |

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
- `409` 先查看 `error.type`。如果是 `directory_snapshot_changed`，从第一页重新获取通讯录。遇到幂等冲突时，核对请求参数和幂等键，先确认原请求结果。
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

- 企业协作与签署涵盖 [OA 组织通讯录](#oa-组织通讯录)、[门户企微通讯录](#门户企微通讯录)、企业微信、Discord 和 DocuSign。
- 电商、支付与评价：Shopify、Stripe、PayPal、Judge.me、Trustpilot。
- 邮件、存储与产品数据：Gmail、Google Drive、Google Cloud Storage、群晖 NAS MinIO、RD 产品目录。
- 客服、ERP 与仓配涵盖 QuickCEP、领星、马帮和 Winit。领星和速卖通的买家评价同步见 [CS 产品评价](#cs-产品评价)。

`START_HERE.html` 支持按平台、模块、操作名称和请求路径检索，提供 HTTP、Python、TypeScript 示例和完整 Schema。`openapi.json` 保留生产目录的操作标识与契约，可用于导入客户端和生成代码。未登记的业务响应字段以对应上游契约和联调结果为准。

管理员可从网关“接入文档”选择调用方并导出专属接入包。专属接入包按授权提供调用方可用的内置和自定义接口。

## OA 组织通讯录

新接入系统使用 `POST /integrations/oa/directory/list`。在 Common「对外能力 → OA 办公协同 → 查询 OA 组织通讯录」中为具体调用方精确授权 `oa.directory.list`。通配授权无效。只读查询无需为 OA 创建调用方密钥。

先发布 OA 后端，再发布 Common。复用[门户企微通讯录](#门户企微通讯录)的连接和部门范围。OA 端开启 `CYT_PORTAL_DIRECTORY_ENABLED`，配置 `CYT_PORTAL_DIRECTORY_QUERY_TOKEN` 和 `CYT_PORTAL_DIRECTORY_SCOPES_JSON`，并完成一次全量同步。调用方使用自己的 Common 凭据，不传 `caller`。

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

## 门户企微文档

畅韵云后端用 `portal` 或正式文档专用身份 `cyt_cloud_tencent_prod` 的服务端 API Key 调用 `POST /integrations/wecom/wedoc/create-doc`。迁移 `V20261216_002` 仅给已有的正式文档身份增加 `wecom.wedoc.create_doc`。两种调用均由 Common 使用门户的企微应用授权，不向调用方返回企微应用密钥或令牌。门户网站应用需在企业微信管理后台的文档 API 可调用应用名单中，员工需在应用可见范围内。

```json
{"doc_type":3,"doc_name":"项目计划","admin_userid":"Employee1","request_id":"cloud-wedoc-31-0123456789abcdef0123456789abcdef"}
```

`doc_type` 为 3（文档）或 4（表格）。管理员来自 Cloud 服务端已登录员工的企微 UserID。返回 `data.errcode`、`data.docid`、`data.url`。重复提交沿用同一 `request_id`。收到 409 时先核实上游创建结果，避免重复建档。接口不调整公开分享规则，不代替浏览器登录。

迁移 `V20261216_001` 为已有的 portal 系统增加精确授权，保留现有同名策略。模拟模式不会创建真实文档，Cloud 拒绝保存模拟结果。

### 读取已获授权的文档内容

畅韵云在员工明确开启同步后调用 `POST /integrations/wecom/wedoc/read-content`。迁移 `V20261216_003` 为已存在的 `portal` 和 `cyt_cloud_tencent_prod` 增加 `wecom.wedoc.read_content`，保留现有同名授权。使用服务端 API Key，禁止传入幂等键。调用方须根据已登录账号确定员工身份并校验本地文件权限。

```json
{"part":"range","docid":"exampleDoc","userid":"Employee1","sheet_id":"s1","range":"A1:C30"}
```

`part` 可选 `permission`（仅核权）、`document`（读取普通文档，可传 `cursor`）、`sheets`（读取工作表属性）和 `range`（读取指定工作表范围）。Common 每次请求均用门户应用查询该员工的成员权限。仅允许管理员、编辑者及明确允许复制的只读成员。无法确认成员权限时不返回文档内容。调用方必须同时检查网关成功状态和 `data.allowed`。读取操作的请求参数和响应内容在调用日志中脱敏。

## 企业微信助手

以下操作需授予调用方相应权限。汇报、应用和消息使用调用系统绑定的企微应用。模拟模式返回带有 `mock` 标记的结果。

| 操作 | 请求与返回 |
| --- | --- |
| `wecom.journals.list`、`wecom.journals.get` | 传 `template_id`、`starttime`、`endtime` 分页查询汇报，使用 `journaluuid` 获取详情 |
| `wecom.agents.list`、`wecom.js_sdk.signature` | 查看应用列表，或传不带片段的页面 `url` 获取应用签名。签名结果不含票据 |
| `wecom.media.upload_image` | 传 `filename`、`content_type`、`content_base64` 上传 PNG、JPEG 或 GIF，图片不超过 2 MiB |
| `wecom.messages.send_textcard`、`send_news`、`send_image`、`send_template_card`、`send_mpnews` | 传 `to_users`、稳定的 `request_id` 和对应消息字段。模板卡片支持 `text_notice`。图片使用已上传的 `media_id` |

### 共享会议室

门户和 OA 调用 `wecom.portal_bot.rooms_list`、`room_bookings`、`room_book`、`room_cancel`，共用 OA 的会议室授权。时间使用 Unix 秒，按北京时间同一天 08:00 到 23:00 校验，起止时间分别向前和向后取整至半小时。预订成功后保存 `meeting_id`，取消时传回。

兼容原有企业助手的 `wecom.meeting_rooms.list`、`bookings`、`book` 和 `cancel`，沿用共享会议室的应用及可见范围。兼容接口需要单独授权，预订和取消须传 `request_id` 和 `booker`。

## 门户企微通讯录

`POST /integrations/portal/directory/search-users`（`portal.directory.search_users`），请求示例 `{"keyword":"张三"}`。由调用方的 Common API Key 决定系统身份，再在门户配置该系统可见的部门。返回 `users`、`total`、`synced_at` 和 `version`。通过 `userid` 区分同名成员，保留原始大小写。门户首次同步成功后即可查询，后续同步由已有的管理入口和定时任务负责。

批量拉名单沿用 `POST /integrations/wecom/directory/list` 和既有的 `wecom.directory.list` 授权。首屏传 `{"snapshot":{"page":1,"page_size":50}}`，每页最多 200 条，可在 `snapshot` 内传 `department_id` 精确筛选部门。响应的 `departments` 可用作当前系统的部门下拉选项，`total` 是筛选后的可见人数。根据 `has_more` 请求下一页，后续页可带首屏的 `version`，例如 `{"snapshot":{"page":2,"page_size":50,"version":8}}`。收到 `409 directory_snapshot_changed` 后从第一页重拉。快照成员返回姓名、原始 `userid` 和可见部门。同名成员各自返回。省略 `snapshot` 的请求沿用原实时契约，可读取部门树和已授权的详细资料。

财务用服务凭据调用 `POST /integrations/wecom/directory/list`，发送 `{}` 默认读取授权范围内的企微通讯录快照，也可传 `{"snapshot":{"department_id":12,"page_size":50}}`。成员字段 `is_department_leader` 表示是否担任至少一个可见部门的负责人，`leader_department_ids` 列出其实际负责的可见部门 ID。按部门筛选时纳入该部门的负责人和成员。旧版快照的负责人标识为 `null`，刷新后可读取布尔值。

部门负责人也可用独立只读授权 `portal.directory.department_leaders`，向 `POST /integrations/portal/directory/department-leaders` 发送 `{"department_ids":[12,23]}`，每次最多 100 个企微部门 ID。每个部门返回 `id`、`name`、`synced` 和 `leaders`，负责人条目含原始 `userid` 和 `name`。企微尚未提供数据时 `synced=false`，确认无人负责时 `synced=true` 且 `leaders=[]`。部门不存在或已停用时 ID 会出现在 `missing_department_ids`。批次包含超出授权范围的部门时整体返回 403。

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

应用数据库迁移后，在候选版本接流量前，以目标系统身份调用
`POST /integrations/internal/wecom/directory-search-refresh`。请求须有 `wecom.directory.search_users`
授权，并携带与 `PORTAL_DIRECTORY_REFRESH_TOKEN_<SYSTEM>` 一致的 `X-Cyt-Directory-Refresh-Token`。
返回 `data.ready=true` 后可验证正常搜索。部署会缩到零的 Cloud Run 实例时，可定期调用这个
同步入口维护快照，调用方需为它使用单独的超时预算。刷新失败时，只有凭据及可见范围仍匹配的
有效快照可以继续使用。

## CS 产品评价

CS 通过 CYT-Common-API 调用两个 Java 操作。只提供买家评价读取，CS 不持有平台密钥。

| 来源 | 网关操作与请求路径 | CS 账号清单 | Java 网关凭据 |
|---|---|---|---|
| 领星 Amazon 产品评价 | `lingxing.product_reviews.list` · `POST /integrations/lingxing/product-reviews/list` | `LINGXING_PRODUCT_REVIEWS_ACCOUNTS` | `LINGXING_ACCOUNTS` 中的企业账号及其 `LINGXING_{ACCOUNT}_APP_ID`、`LINGXING_{ACCOUNT}_APP_SECRET` |
| 速卖通产品评价 | `aliexpress.reviews.list` · `POST /integrations/aliexpress/reviews/list` | `ALIEXPRESS_REVIEWS_ACCOUNTS` | `ALIEXPRESS_ACCOUNTS` 中的卖家账号及其 `ALIEXPRESS_{ACCOUNT}_APP_KEY`、`ALIEXPRESS_{ACCOUNT}_APP_SECRET`、`ALIEXPRESS_{ACCOUNT}_ACCESS_TOKEN` |

### 账号与授权

- 现有环境需在网关为 CS 的实际调用身份授权对应的两个只读操作，并确认允许的上游账号。操作配额各为每分钟 30 次。初始化授权只在符合条件的空白非生产环境生效。更新代码不会给已有实例补发权限。
- 网关凭据名中的 `{ACCOUNT}` 通过 `CredentialService.accountKey` 生成。若限定 CS 调用账号，分别核对 `CRED_ACCOUNTS_LINGXING_CS` 和 `CRED_ACCOUNTS_ALIEXPRESS_CS`。不在 CS 中添加平台密钥。
- CS 账号清单填写逗号分隔的别名，也可用 `CS_GATEWAY_ROUTES_JSON` 登记 `lingxing_product_reviews:账号别名`、`aliexpress_reviews:账号别名`。单独的评价路由优先，否则使用 `COMMON_API_BASE` 和 CS 的 Common 凭据。通用邮箱路由不会自动用于产品评价。未登记账号时不运行新增任务。
- 多企业场景，同一企业的历史差评与产品评价应使用同一别名。单企业网关可沿用 `LINGXING_APP_ID`、`LINGXING_APP_SECRET`，只有默认账号会回退到这组配置。定时同步还需在 CS 评价运营规则中指定业务线及同步周期。
- 历史差评使用空账号时，全星级任务可显式配置 `LINGXING_PRODUCT_REVIEWS_ACCOUNTS=default`。Java 在全星级响应中增加 `uses_default_account`，仅用于确认请求的别名是否等同于网关默认企业。确认一致、历史任务没有具名配置且尚未单独建立同名档案时，CS 保留原来的空账号评价标识。新任务仍使用具名账号保存分页进度。
- 若本机全局开启模拟，需核对评价操作自身的模拟选项。领星使用 `LINGXING_PRODUCT_REVIEWS_MOCK`，速卖通使用 `ALIEXPRESS_REVIEWS_MOCK`。无需关闭全局模拟。真实读取前确认操作已注册、CS 有效权限为允许，且只读操作的就绪检查返回 `mock=false`。

### 请求及结果

领星按评价日期查询，以下示例读取指定企业两天内的评价。

```json
{"account":"default","start_date":"2026-12-01","end_date":"2026-12-02","cursor":{"page":1},"limit":20}
```

速卖通按已结束的父订单分页。将 `demo` 替换为已获授权的卖家账号别名。

```json
{"account":"demo","cursor":{"page":1},"limit":20}
```

两项操作都接收 `account`、`cursor.page` 和 `limit`。页码从 1 开始。每页返回 `items`、`has_more` 和下一页的 `cursor.page`，末页重置为 1。

- 领星还要求提供 `start_date` 和 `end_date`，格式为 YYYY-MM-DD。按评价日期读取 1–5 星，沿用 Review ID。历史差评操作 `lingxing.reviews.list` 保持 1–3 星筛选。两个任务独立续传，同一账号、同一评价在 CS 共用一份跟进记录。
- 速卖通的[简化订单查询](https://developer.alibaba.com/docs/api.htm?apiId=29992&scopeId=12782)读取已结束父订单，每页最多 50 单。网关按父订单集合调用[生效评价查询](https://developer.alibaba.com/docs/api.htm?apiId=35927)，以子订单号标识商品评价，保留父订单号、商品、星级、正文、日期和卖家回复。未向 CS 返回原始订单、买家登录名或交易金额。
- 速卖通按订单数分页。即使本页无买家评价，也可依靠 `orders_read` 和 `has_more` 继续。接口缺页、重复子订单、父订单不在当前页、星级无效等异常会终止本页。未返回某条评价不视为删评。

### 2026-12-14 联调记录

2026-12-14 使用测试服的 Java 网关及默认 ERP 企业完成真实只读验证。测试服已保留 `cs` 的全星级评价精确只读授权。2026-08-01 至 2026-12-14 返回 52 条，历史接口的 18 条低星评价全部匹配。CS 在临时表回放脱敏结果，两次全星级同步分别新增 34 条和 0 条。新版操作通过临时实例验证，常驻网关尚未更新。

本机有独立的应用凭据，领取令牌时返回 `2001013 app authentication failed`，未到查询评价的环节。可按[领星接入指南](https://apidoc.lingxing.com/new/guides/new-instructions/)核对本机应用凭据、有效期与出口白名单。未跨环境复制密钥。速卖通本机暂未配置卖家授权，仅完成模拟验证。

## 专用业务路由

### Shopify 店铺目录

`POST /integrations/shopify/stores/list` 供客服系统 `cs` 核对店铺，依赖 `shopify.orders.list` 授权。请求传 `{"stores":["example.myshopify.com"]}`，每次最多 250 个域名。`data.stores[]` 按店铺返回核对状态，可取 `authorized`、`pending` 或 `unavailable`。授权店铺还可返回店铺 ID、名称、币种、时区和权限范围等字段。

`POST /integrations/shopify/stores/list` 可在 `GATEWAY_REDIS_CACHE_OPERATIONS` 中按接口启用。
通过 `GATEWAY_CACHE_REDIS_URL` 或已有的 `REDIS_URL` 连接 Redis。缓存加密保存已核验的店铺 ID、
名称、币种和时区，有效期 10 分钟。每次请求仍核对调用方授权、当前店铺凭据、Shopify 店铺身份
及应用可访问范围。Redis 不可用或未命中时，店铺展示资料走 Shopify 实时查询。

## 供应商回调

以下地址供上游平台配置事件推送，由管理员按系统或账号配置验签凭据。回调使用对应平台的签名协议。

- `POST /integrations/docusign/webhooks/events` 统一接收 DocuSign JSON SIM。使用原始请求体及 `X-DocuSign-Signature-1` 验签，事件落库后异步投递。详见[统一发签和 Pub/Sub 接入](docusign.md)。
- `GET /integrations/wecom/webhooks/{system}/events` 用于企业微信验证地址。Query 包含 `msg_signature`、`timestamp`、`nonce`、`echostr`，返回解密后的挑战文本。
- `POST /integrations/wecom/webhooks/{system}/events` 接收企业微信事件。Query 包含 `msg_signature`、`timestamp`、`nonce`，请求体为企业微信加密 XML，成功返回文本 `success`。
- `POST /integrations/stripe/webhooks/{account}/dispute-closed` 接收 Stripe 争议关单事件，使用原始 JSON 和 `Stripe-Signature` 验签。响应 `accepted` 表示事件是否属于接收范围。
- `POST /integrations/paypal/webhooks/{account}/dispute-closed` 接收 PayPal 争议关单事件，使用原始 JSON 和 PayPal 传输签名头验签。响应 `accepted` 表示事件是否属于接收范围。

## 上线核对

- 用生产网关和业务系统自己的身份验证一个已授权的只读操作，确认 `meta.mock=false`。
- 核对调用系统的操作权限和配额，针对写入、资金或删除操作使用接口规定的确认字段与幂等协议。
- 验证分页续传、部分成功、幂等冲突和超时后的核对流程。
- 业务日志保留 `trace_id` 和稳定业务编号，密钥留在后端密钥管理中。

## 能力设计与审阅记录

本附录供网关维护人员查阅。带日期的记录保留当时的接口数量、实现情况和验证方式。当前可用能力请查阅[全量接口目录](#全量接口目录)。

### 调用方向与响应契约

- 服务接入管理领星、企微等第三方平台。业务封装深度不改变接口的调用方向。
- 对外能力包含 `internal` 服务的配置型接口，以及标记为 `internal` 的内置接口。内置连接由凭据配置管理，接入文档和授权沿用统一入口。具体示例见 [OA 组织通讯录](#oa-组织通讯录)。
- 接入文档、调试与授权页显示调用方向。导出 OpenAPI 或接入包时，可用 `direction=internal` 或 `direction=third_party` 筛选。省略该参数时导出调用方获准使用的全部接口。
- 配置型 HTTP 接口的 `response_schema_json` 描述按取值路径提取的业务数据。实际响应中的业务数据位于 `data.data`，文档与调试页展示完整字段路径。
- 内置接口通过响应契约声明字段。尚未登记的字段会标明待补齐。`SchemaFields` 支持展开嵌套对象、数组、本地引用及可空类型。

### 对外 API 字段命名

自有业务 API 的新字段统一使用小驼峰命名（`lowerCamelCase`），例如 `employeeId`、`departmentId`、`departmentName`、`includeChildren`、`pageSize`、`directManager`、`nextCursor`。ID 等缩写按单词处理。请求、响应、Schema 与示例保持一致。

命名风格是项目约定，不是 JSON 或 REST 的强制要求。Kubernetes 和 Keycloak 使用小驼峰业务字段；APISIX Admin API 使用 upstream_id、service_id 等下划线字段。参考：

- https://github.com/kubernetes/apimachinery/blob/master/pkg/apis/meta/v1/types.go
- https://www.keycloak.org/docs-api/latest/rest-api/index.html#UserRepresentation
- https://github.com/apache/apisix/blob/master/docs/en/latest/admin-api.md
- https://github.com/microsoft/api-guidelines/blob/vNext/azure/Guidelines.md#json

第三方协议字段在适配层按官方名称收发，不通过全局 Jackson 策略或递归转换任意 JSON 键来改名。业务字典、动态字段别名、OAuth 标准字段和原始透传内容也不得盲目转换。内部数据库列名、操作标识及现有 URL 不受 JSON 字段命名规则影响。

网关包装字段保留 `snake_case`，例如 `trace_id`、`latency_ms` 和 `status_code`。已有接口扩展字段沿用该接口的命名规则。

### 2026-11-05 封装深度复核

逐项对照运行注册目录与 Java 实现后，结论是：**151 个内置操作没有全部完成深度二次封装**。当前运行目录没有配置型自定义 HTTP 接口。管理端 CRUD 不作为业务深封完成项；批量调用及企微/DocuSign 入站回调另外记录。

按本次代码审阅口径，151 个操作中：

- 28 项已有较深的业务封装，涉及语义转换、关联补齐或多步骤编排。
- 68 项是增强封装，主要提供结果整理、校验、批处理或分页。
- 49 项仍是基础封装，以官方参数映射、单项读写或原始结果为主。
- 5 项为令牌、授权换码和桶管理等基础管理能力，按原子职责保留。
- 1 项仅用于模拟演练。

“深度”描述已实现的抽象程度，不代表没有缺口或已经完成供应商账号验收。一个较深接口也可能只支持特定场景。`business` 标签、推荐调用、统一认证/签名/重试和测试通过，均不能单独证明业务深度。

审批领域现有 24 项操作。模板和主流程之外，本轮增加按业务请求号追踪审批，补齐审批步骤、待处理人及明细字段业务别名，并联查假期规则核对单位。17 项跨平台聚合接口仍按增强封装评价，自动分页不等于完整业务流程。

逐项结果现在包含 `depth`、`depth_reason`、`remaining_gap` 和源文件/行号 `evidence`。这些字段由 `tools/capability_depth.py` 显式维护，生成器检查 151 项无遗漏，代码锚点不存在时拒绝生成。使用建议与封装深度分别展示在现有“封装说明”中。

本次复核修正了先前说明中不准确的描述：

- `nas.objects.read_head` 现已补齐常见文件签名识别、图片尺寸和 MIME 不一致提示；检查范围仍仅限文件头，不验证完整文件或压缩包中的实际内容。
- `lingxing.aftersales.reasons` 没有翻译或启用项过滤；多平台订单与订单详情仍较多保留原始结构。
- `winit.returns.create` 返回退货单号、RMA 和退货地址，面单仍需另查 `returns.label`。
- Shopify 补发其实已有 reference 查重和 SKU 唯一解析，退款已有余额/交易预检；应在现有基础上补齐并发、稳定业务编号、多支付和逐项退库边界。

优先深化的领域是领星售后关联、万邑通退货计划与面单、QuickCEP 会话全文与智能回复、DocuSign 业务角色预检，以及 Shopify 嵌套资源完整性。当前源码缺口已逐项记录，审阅结论不会将待实现建议计作完成。

操作目录的“封装说明”（接入文档也有入口）包含全部 109 个原有操作的逐项审阅，以及新增 42 个业务能力。每项列出现有行为、下一步建议、推荐接口和边界。数据源为 `CYT-Common-API/src/main/resources/capability-review.json`；生成器 `tools/build_capability_review.py` 会检查原契约是否新增或遗漏操作。推荐目标也通过注册表测试校验。

#### 本轮易用性改造

- 操作授权支持调用方名称/标识搜索，平台、多个关键词、权限状态及只读/敏感筛选，跨页勾选、选中全部筛选结果，统一预览并保存。授权原因可直接定位冲突规则。
- `POST /admin/api/grants/batch/preview` 接收 `system`、明确的 `operations` 列表及 `effect`。保存到 `/admin/api/grants/batch` 时回传 `revision`；包含敏感项须 `confirm_sensitive=true`，存在冲突时须先处理或明确 `skip_blocked=true`。每批最多 500 项，事务提交并逐项审计。
- 批量操作保留已有精确规则的配额、有效期和备注，不清除其他拒绝规则，也不延长过期授权。规则变化后旧预览返回 409，须重新预览。无需变更项不新增规则；一次授权不包含未来新增接口。
- `wecom.approvals.track` 按当前调用系统、环境、模拟/真实模式查找原提交的 `request_id`，再核对上游应用指纹并读取最新审批。未记录的请求返回 404，凭据变更返回 409；均不推断为提交失败，也不会补提单。
- 审批详情新增 `steps`、`pending_approvers`、`notes`、`business_forms`，原 `timeline/comments/official` 保留。节点“转审”与单据“撤销”使用不同状态映射。一个上游模板绑定多个业务别名时分别返回，未绑定字段以控件 ID 为键；明细逐行还原。
- 假期配置返回单位/日历/发放方式；余额联查规则，失败时保留原始秒数并返回 `partial/errors`；修改余额先核对企业假期 ID 和单位，不代算实际排班时长。
- 通用采集固定上游每页大小；达到 `max_items` 时在页内续传。续传需保持 `page_size` 和筛选条件，页内记录发生变化返回 `cursor_stale`，由调用方重新扫描并按 ID 去重。游标不包含原始记录内容。
- NAS 文件头识别依据 [PNG 规范](https://www.w3.org/TR/png/) 与 [WebP 容器规范](https://developers.google.com/speed/webp/docs/riff_container)。PNG/JPEG/GIF/BMP 只读头部尺寸；较长 JPEG 头可能需增加 `head_bytes`。不执行像素解码、完整性校验或恶意内容扫描。

#### 分层原则

原子适配器负责认证、签名和官方协议；业务服务负责模板解析、预检、批量编排、分页、结果规范化与错误说明；网关统一执行调用方认证、授权、配额、幂等、超时和脱敏日志。保留旧接口兼容，新增业务操作独立授权。

业务层只能调用代码中固定的只读原子能力，不接受调用方任意指定内部操作。授予邮件 search 即允许其读取同一凭据范围内的邮件详情，授予审批 collect 即允许其补齐审批详情，授权时应按这项业务能力的完整范围理解。

领域组织参考 [WxJava](https://github.com/binarywang/WxJava)；分页迭代参考 [Stripe Java](https://github.com/stripe/stripe-java/blob/master/src/main/java/com/stripe/model/StripeCollection.java)。只借鉴职责划分和易用接口，实际报文字段以当前官方文档为准，例如企微提单使用 process.node_list。

#### 已实现的 P1 业务接口

- `gmail.messages.search`：发件人、主题、日期、未读、附件筛选；自动分页，默认补齐邮件摘要，按需解析 MIME 正文和附件元信息。单封详情错误保留 ID 和错误。
- `gdrive.files.search`：文件名、父目录、MIME、修改时间；正确转义查询文本并保留高级 query。
- `gcs.objects.collect`、`nas.objects.collect`：有界分页读取，NAS 保留目录前缀。
- `shopify.orders.collect`、`shopify.products.collect`：自动翻根连接页。
- `mabang.orders.collect`：保留订单筛选，自动处理原生游标。
- `judgeme.reviews.collect`、`trustpilot.reviews.collect`、`stripe.disputes.collect`、`paypal.disputes.collect`、`rd.products.collect`：统一客服来源的批量读取与完整性协议。

共同参数为 `page_size`、`max_items`、`max_pages`、`resume_cursor`。返回 `items/folders/errors/page/partial/coverage`，`page.next_cursor` 可续传。游标签名并绑定当前环境、模式、系统、操作和筛选条件。原生大小按来源上限压缩；请求达到上限返回续传位置，供应商给出异常超量页或重复游标时显式报错，不丢行假装完成。空页存在游标时继续读取。

`coverage=root_records` 只表示根记录范围。Shopify 大订单明细、大商品变体和退货内连接仍受原查询的 first 限制。退款列表的游标以订单为单位，展平后退款数可能大于订单数，所以没有强行套用通用收集器。后续应设计根游标加页内偏移、子连接游标。

Gmail 的日期筛选转换为 Unix 秒，避免官方字符串日期按 PST 解释。Drive 查询对单引号和反斜杠转义。官方依据：[Gmail 搜索](https://developers.google.com/workspace/gmail/api/guides/filtering)、[Drive 搜索](https://developers.google.com/workspace/drive/api/guides/search-files)。

#### 本次修复与仍需深化的领域

修复了领星邮件查询把近期 start_date 扩展到一年前的问题，保留用户指定范围，并对非法、反向和超过 365 天的日期显式报错。

逐项审阅后的后续重点已经显示在能力指南，尚未实现的建议不会标记为已完成：

- 退款、退货、作废、库存覆盖：先生成可审核的业务计划，读取可退金额/数量、状态和并发版本，再执行明确的动作。金额、地址和业务原因不自动猜测。
- 领星售后、Winit 退货：关联 SKU/PID、仓库、渠道、箱尺和已退量，返回缺项说明。
- QuickCEP：聚合会话与正文，统一角色、坐席和可回复状态。
- DocuSign：模板角色预检、目录与信封的真实续传；当前 list 的单页结果不能当全量。
- NAS 大目录搬运：现有部分成功语义保留，后续改为持久作业、进度和失败重试。
- 企微消息：归一 invaliduser 等部分失败；日程 list_all 达上限时应支持续传。

这些需求涉及业务策略或供应商边界，当前保留兼容原子能力与逐项改造建议，不自动代替业务决策。

#### 维护与验证

新增业务契约独立放在 `business-contract.json`，避免从原 Python 重导 contract 时覆盖。运行：

```sh
cd CYT-Common-API
python tools/build_business_contract.py
python tools/build_capability_review.py
mvn test
```

真实 PostgreSQL 集成测试需显式设置 loopback 的 `TEST_PG_URL`、用户名和密码，测试创建独立随机命名库并在结束后清理。测试涉及权限、防重放、模板转换、日期分段、续传、部分失败和回调；不向供应商产生真实业务写入。

### 2026-11-06 接入到调用的使用流程

主菜单为工作台、服务接入、对外能力、调用方、接入文档、运行中心，环境和全局配置归入设置。服务接入管理上游连接；对外能力展示提供给业务系统的能力；接入文档提供独立的快速接入与接口参考入口，也可从调用方打开专属资料。旧链接继续转到对应上下文。企微审批仍位于企业微信服务内。

接口目录、对外能力和能力授权按现有接口的 `category` 自动生成业务模块，显示各模块当前匹配数量。模块随平台及能力范围更新，可与搜索、状态和权限筛选组合使用；未填写分类的接口归入“未分类”。新增接口可选择已有模块或输入新模块，从模块目录进入时默认带入当前模块。模块筛选只改变展示与选择范围，不修改接口路径和已有授权。

- 第三方服务：工作台选择“接入第三方服务”，找到适配器或新增 HTTP 服务，配置上游凭据，进入服务接口验证，再到调用方分配能力。
- 自有系统：工作台选择“开放自有系统接口”，登记来源为 internal 的服务，配置接口、参数和返回值，启用并调试；随后在对外能力中查看，分配给调用方。
- 业务系统调用：创建或选择调用方，在同一工作区管理密钥、批量授权及专属文档。导出的 OpenAPI 由服务端按当前有效授权筛选，默认不包含未精确授权的敏感能力。

来源字段 service_kind 只负责目录分类，不自动改变网络信任或权限。内网服务必须由部署管理员在 INTERNAL_API_ALLOWED_ORIGINS 中登记完整来源（协议、主机、端口），连接继续使用解析后固定的地址；回环、云元数据和其他保留地址保持受限。

本轮已实现 DocuSign 模板角色/字段读取、目录与信封的原生分页及有界汇总、作废前状态核对，QuickCEP 消息与领星订单/产品的有界汇总，并修复领星工单未传递已登记顶层字段的问题。业务角色选择、客服发送身份、售后策略及跨系统事务仍按逐项边界记录，不把菜单整理或基础分页计为全部深度封装完成。

信息组织参考 [Apache APISIX 的 Route / Upstream / Consumer 分离](https://github.com/apache/apisix/blob/master/docs/en/latest/admin-api.md) 与 [WSO2 的发布和消费流程](https://apim.docs.wso2.com/en/latest/api-developer-portal/publish-an-api-to-dev-portal/)，结合本项目已有适配器与操作授权实现，不复制其全部技术菜单。

接入文档和调用方内均提供“下载接入包”：包含按当前授权筛选的 START_HERE.html、openapi.json、Python / TypeScript SDK 和 README，不包含密钥。管理员导出后将压缩包和实际可访问的网关地址交给接入方，API Key 单独交付。接入方解压并打开 START_HERE.html 即可离线阅读、按模块检索和复制示例，无需后台账号；这不是公开的管理后台或订阅门户。OpenAPI 通过 x-cyt-operation 标明 SDK 操作名，通过 x-cyt-effective-quota 标明调用方实际配额，并标注模块、只读和必填幂等策略。
