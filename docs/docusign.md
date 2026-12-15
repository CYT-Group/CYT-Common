# DocuSign 统一签署

业务系统沿用 Common 的 Bearer 认证与操作授权。由认证结果确定系统，信封归属按环境、账户及信封编号校验。调用方不传 system。一个环境只读取一套公共凭据。

## 切换准备

1. 在独立环境先跑 Flyway。新增 docusign_envelopes 和 docusign_events。已有 marketing 获得五项精确授权，显式拒绝规则保留。创建调用方时核对授权是否齐全。
2. 每个环境分别用 Secret Manager 配置 DOCUSIGN_INTEGRATION_KEY、DOCUSIGN_PRIVATE_KEY、DOCUSIGN_USER_ID、DOCUSIGN_ACCOUNT_ID、DOCUSIGN_HMAC_KEY。配置 DOCUSIGN_ENV 为 demo 或 prod。生产 DOCUSIGN_BASE_URI 必须使用对应账号 userinfo 的 base_uri，核对 JWT 授权。登记 DOCUSIGN_RETURN_URL_MARKETING 为市场前端的完整 HTTPS 返回地址（含 /contracts）。
3. 配置 DOCUSIGN_PUBSUB_TOPIC 为独立主题全名 projects/<project>/topics/<topic>。Common 运行身份仅需该主题的 roles/pubsub.publisher。发布器从 Google 元数据服务获得短期凭据。定时投递需要常驻 CPU 和至少一个常驻实例，或者独立的常驻工作进程。检查订阅就绪后再开放发签。
4. 在生产和沙箱各自的 Connect 设置账号级 JSON SIM，选择发签用户、启用 HMAC 和确认送达，订阅 envelope-sent、delivered、completed、declined、voided 五类信封事件，包含自定义字段，不含文件。URL 使用 Common 的 /integrations/docusign/webhooks/events。生产不启用旧的按系统同步转发。未通过验签或账户不匹配时拒绝；有效消息得到 accepted、duplicate 或 ignored。
5. 先对账存量信封。在来源系统核对业务主键、信封号与发件账号后，用受控迁移写入 docusign_envelopes，填全 environment、account_id、system、business_type、business_id、request_id、envelope_id、status。如需链接，另外核对红人签署人编号后填 view_recipient。不要用回调提供的合同号自行认领。导入之前查询及下载会被拒绝。

## 创建订阅

在 deploy/gcp 下调用下列脚本预览命令。使用项目对应的数字编号，事先创建独立的推送服务账号。已有主主题时去掉 --create-topic。确认资源和 IAM 变更后才加 --apply。脚本为一次性建置，不覆盖已有订阅，部分失败后核对现状再单独补齐剩余命令。生产换成 prod，确保使用正式市场 API 根地址。

```sh
python docusign_pubsub.py --project "$PROJECT" --number "$PROJECT_NUMBER" --environment demo --market-url "$MARKET_API" --publisher "$COMMON_RUNTIME_SA" --push-account "$MARKET_PUSH_SA" --create-topic
```

正式主题 cyt-docusign-events，市场订阅 cyt-docusign-marketing-sub。沙箱分别为 cyt-docusign-events-demo、cyt-docusign-marketing-demo-sub。该订阅的 audience 与完整推送地址一致。服务若限制 Cloud Run IAM，还需给推送身份单独授权调用并核对自定义 audience。使用 Common 的 deploy/gcp/deploy.py 时，持续传 --env DOCUSIGN_PUBSUB_TOPIC=projects/<project>/topics/<topic>，部署器会为投递保留 CPU 和最小实例。

参考 [Google 推送认证](https://docs.cloud.google.com/pubsub/docs/authenticate-push-subscriptions)、[死信主题权限](https://docs.cloud.google.com/pubsub/docs/dead-letter-topics)、[DocuSign 上线配置](https://developers.docusign.com/platform/go-live/after-go-live)。

## 接口

以下均为 POST /integrations/docusign/envelopes/ 下的操作。只接受 ok=true 且 meta.mock=false 的实际结果。

| 操作 | 输入与结果 |
|---|---|
| create | 真实调用需要 business_type、business_id、request_id。市场还传 expected_environment 校验预期环境。Idempotency-Key 与 request_id 同值。模板沿用 template_id、template_roles。文件沿用 documents、recipients，支持 document_id、tabs、role_name、client_user_id、carbon_copies、reply_to_email、reply_to_name。返回 envelope_id、status。 |
| get | 传 envelope_id，返回状态和签署进度。 |
| void | 传 envelope_id、reason，撤销前核对终态。 |
| download | 传 envelope_id，返回合并 PDF 的 content_base64。 |
| recipient-view | 传 envelope_id、return_url。只给发签时 role_name 为 Influencer 的签署人生成一次性 url。 |

同一请求重试必须使用相同业务参数。超时后先查 gateway_idempotency 和 docusign_envelopes 的原请求，不得改号盲发。上游确实已发出但未保存返回值时，人工核对账号及 cyt_request_id 等隐藏字段，修复原预登记记录再重放待匹配事件。

## 投递与恢复

消息包含 version=1.0、environment、system、business_type、business_id、request_id、event_id、event_type、envelope_id、status、occurred_at、trace_id。Pub/Sub attributes 包含 system、environment、event_id、event_type。使用带封装的 OIDC Push，订阅按 attributes.system 和 attributes.environment 同时过滤。消费者自行校验身份并按 event_id 去重，事务成功才确认。每个订阅单独设置重试、死信主题及死信订阅，授予 Pub/Sub 服务代理向死信主题发布和消费源订阅的权限。验证消费者停机后能重投。

Common 每 3 秒尝试投递一批，租约 90 秒，失败指数退避。监控 pending 最老年龄、failed、conflict、unmatched 和 Pub/Sub 死信积压。归属冲突立即隔离，其他异常 15 次后留存。Common 的 published 代表 Pub/Sub 已接收，业务处理进度要看订阅。修复归属或发布权限后，运维按唯一 event_id 执行以下参数化语句重排，保持原 event_id。

```sql
UPDATE docusign_events SET state='pending', next_attempt=CURRENT_TIMESTAMP, attempts=0
WHERE event_id=:event_id AND state IN ('failed','unmatched','conflict');
```

回退时先停新发签，保留队列消费和待投递记录，按信封逐笔对账。不要在两个通道重复发签。
