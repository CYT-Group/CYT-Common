# Java 网关 PostgreSQL 测试服

测试编排支持外部 PostgreSQL 和使用 `common_java_postgres` 卷的本地 PostgreSQL 17。

已迁到腾讯云的测试服在编排目录的 `.env` 中配置 `COMMON_TEST_POSTGRES_URL`、`COMMON_TEST_POSTGRES_USERNAME` 和 `COMMON_TEST_POSTGRES_PASSWORD`。Flyway 和应用使用同一份解析后的数据库配置。云库连接或迁移失败会中止发布。只使用云库的测试服将旧库凭据保存在独立的回退备份中，发版 `.env` 仅保留云库凭据。

1. 本地安装先备份原库。已有 MySQL 部署需要先准备独立 PG 库并完成数据核对，再安排切换。
2. 参考 `.env.example` 配置 `POSTGRES_DATABASE`、`POSTGRES_USERNAME`、`POSTGRES_PASSWORD` 及现有管理密码、JWT 和凭据主密钥。保留原环境标识与主密钥。
3. 首次初始化可用 `db-init.sh` 启动 PostgreSQL 并执行 Flyway。只需准备编排并等待数据库时，使用 `redeploy.sh <源码根目录> prepare`。
4. 正常发布时，`ci-build.sh` 按协议 1 校验 SQL、构建推送候选镜像，再由 `redeploy.sh` 等待 PostgreSQL、执行 Flyway 并更新应用。测试编排关闭应用启动期 Flyway。
5. 应用健康检查要求 `database=postgresql`，默认使用 Compose 实际发布的端口。配置 `PUBLIC_BASE_URL` 时，再验证公网首页和静态资源。验证成功后才将候选镜像写入 `.env`，已有密码和其他设置继续沿用。

### Windows Jenkins 测试任务

当前使用 [cyt-common-test](jenkins/windows/cyt-common-test.xml)。选择 `BRANCH=main`，可用 `RELEASE_SHA` 指定预期提交。正常发布将 `VERIFY_ONLY` 和 `SKIP_DEPLOY` 都设为 `false`。`VERIFY_ONLY=true` 只检查提交和 SQL 文件格式，`SKIP_DEPLOY=true` 构建并推送候选镜像后停止。

[common-test-release.py](jenkins/windows/common-test-release.py) 在控制机的临时目录检出 GitHub 的 main，调用 [local_dist.py](jenkins/windows/local_dist.py) 构建前端，再将前端打进 Java 应用。上传到测试机后使用构建号和提交号标记镜像，并调用测试机固定的 `/opt/cyt-common/deploy/redeploy.sh` 执行 `update`。只有指定完整 SHA 且与本地已验证缓存完全一致时，GitHub 获取失败才可使用该缓存。

恢复到新的 Windows 控制机时，将这两个 Python 文件放到 `%LOCALAPPDATA%\CYT-Common-Jenkins\`，按实际安装位置检查模板中的 Python 3.11 和脚本中的 Git 路径。运行账号需具备仓库读取权限、已核验的测试机 SSH 主机密钥和登录权限，以及 Node、npm、Java 21 和 Maven 环境。仓库中的 `local_dist.py` 仅包含测试发布所需的函数，已有控制机若与其他任务共用此文件，请保留其他任务使用的函数。凭据、订阅和本地缓存均由控制机单独维护。

另一套 Linux Jenkins 模板 [job-deploy.xml](jenkins/job-deploy.xml) 使用 Git SCM 和 Git Parameter，入口为 `jenkins-build.sh`。两种方式均从测试服 `.env` 读取 `CORS_ALLOW_ORIGINS` 配置公网来源。

### CYT 现有测试服从 main 发布

从命令行发布时，使用 `CYT-Group/CYT-Common` 的干净检出，在有 Docker 权限的测试构建节点运行 `bash deploy/test-server/ci-build.sh`。只检查数据库时可运行 `bash deploy/test-server/redeploy.sh "$PWD" prepare`。不要手工替换数据库历史表或指定上次发布的 SQL 目录。

测试库早期执行过 `20261208.001` 和 `20261214.001`，通讯录快照与网盘配额在该库使用 `20261215.901` 和 `20261215.902`。测试发布工具先用同一连接执行 Flyway info。仅在这四条历史与两条未按主线日期安装的记录完整匹配时，工具才会校验四份 SQL 的 SHA-256，在临时目录还原已经发布的文件名。两条旧授权和主线授权同时保留，快照和配额各保留实际执行过的一个版本。后续 SQL 自动沿用主线版本。新库与标准库使用原目录。出现部分匹配、版本冲突、脚本被修改或缺失时会停止发布。生产发布流程不使用该转换。

此环境使用 `common-java` 编排。现有单容器标记使手动发布与 Jenkins 均复用 app 和原网络。更换应用前先确认旧容器已退出，发布后检查 8085、8088 与公网前端。单容器组合镜像保留 FFmpeg。测试机的 `/opt/cyt-common/deploy` 存有 Jenkins 调用的固定脚本，调整发布工具时同步对应的 `migrate-database.py`、`redeploy.sh` 和 `single-container/`，普通应用更新无需手工操作。

### Discord 专用代理

现有测试服通过 `COMPOSE_PROFILES=discord` 和 `DISCORD_PROXY=http://cyt-discord-proxy:7890` 启用同一编排的 `discord-proxy`。仅应用所在的默认网络可访问代理，不向宿主机映射端口。发布会检查并启动已有配置的服务，正常更新应用时保留代理连接。

测试机配置位于 `/opt/cyt-common/discord-proxy/config.yaml`，订阅缓存放在同目录的 `data/providers-discord/subscription.yaml`。仓库中的 `discord-proxy.yaml` 仅为使用文件缓存的示例。保留测试机实际配置中的自动刷新设置，订阅地址和凭据不得入库。代理只放行 Discord 域名，按 Discord 网关探测结果选择可用线路。排查时依次核对容器健康、应用内域名解析、网关 WebSocket 和测试库会话续租，避免把端口可连视为已登录。

### Jenkins 专用构建镜像

发布任务默认从 `192.168.1.182:5000/cyt-common-ci-r1/` 拉取 Node 22、Maven 3.9 / Java 21 和 Java 21 JRE 基础镜像。上游镜像摘要固定在 [`ci-base-images.Dockerfile`](jenkins/ci-base-images.Dockerfile)。pnpm 11 通过 `pnpm_config_registry` 使用 `https://registry.npmmirror.com`，应用镜像构建可用 `NPM_REGISTRY` 覆盖该值。Maven 基础镜像通过 [`maven-settings.xml`](jenkins/maven-settings.xml) 将 Maven Central 指向阿里云镜像。

首次搭建或重建专用基础镜像时，在有内网仓库推送权限的测试构建节点执行：

```bash
bash deploy/test-server/publish-jenkins-base-images.sh
```

切换基础镜像版本时，可先用新的 `BASE_REGISTRY` 前缀发布，再给发布任务设置相同的前缀。上游 Docker Hub 访问受限时，发布脚本也支持用 `CI_BASE_UPSTREAM` 指定可用的 Docker Hub 镜像前缀。两个前缀均以 `/` 结尾。

编排不公开数据库端口。修改源码或部署文件并不等于已部署；本次验收只创建本机临时 PG 实例，没有修改测试服或生产数据。

新旧网关能力与 SQL 变更见 [PG 修正记录](../../docs/postgresql-main-correction.md) 和 [数据迁移](../../docs/migration.md)。

### 调用日志留存

成功明细默认保留 7 天，失败明细默认保留 30 天，小时汇总默认保留 90 天。明细清理与汇总更新在同一批事务内执行。看板合并在库明细和小时汇总，包含汇总时从 UTC 整点起算，并根据耗时分布估算 P50 和 P95。调用明细、追踪和 CSV 仅显示尚未清理的原始记录。管理审计和幂等记录走各自的数据流程。

管理员可调用 `POST /admin/api/maintenance/purge`。请求体 `{"dry_run":true}` 返回待清理的成功明细、失败明细与汇总行数量。请求体 `{"confirm":true}` 执行清理并写入管理审计。响应中的 `more_pending=true` 表示可再次执行以继续处理积压，`busy=true` 表示同时有其他清理批次在运行。可选 `days` 会为这次请求统一覆盖两类明细的留存天数。

- `GATEWAY_CALL_RETENTION_ENABLED` 默认关闭。测试编排常驻时可在 `.env` 中设为 `true`，默认每天北京时间 03:30 运行。可用 `GATEWAY_CALL_RETENTION_CRON` 指定 Spring 六段 cron。
- `GATEWAY_CALL_RETENTION_DRY_RUN` 默认开启，调度时只记录预览数量。核对后设为 `false` 可启用定时清理。
- `GATEWAY_CALL_SUCCESS_DAYS`、`GATEWAY_CALL_FAILURE_DAYS` 和 `GATEWAY_CALL_SUMMARY_DAYS` 可调整留存期。失败明细至少与成功明细保留一样久，汇总至少保留 90 天，以覆盖看板接口现有查询范围。
- `GATEWAY_CALL_RETENTION_BATCH_SIZE` 和 `GATEWAY_CALL_RETENTION_MAX_BATCHES` 默认分别为 5,000 和 50，单次执行最多清理 25 万条明细。超过限额的积压可分多次处理。

使用按请求分配 CPU 的 Cloud Run 服务时，定点执行需要外部调度器调用受现有管理员认证保护的维护入口，或者由具备后台运行条件的常驻实例执行。
