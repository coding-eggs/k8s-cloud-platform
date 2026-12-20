# 2026 年 12 月平台功能与验收记录

本记录对应本次开发工作区。文中的验证指明运行环境，上线状态应以实际部署为准。

| 功能 | 使用入口或实现位置 | 验证记录 |
|---|---|---|
| [准入控制与自定义资源](cluster-extensions.md) | 集群详情 → 准入控制 / 原生准入策略 / 自定义资源（CRD） | 检查回调后端、资源归属和实例。第三阶段增加单条 Webhook 的策略修改、停用、恢复、残留清理与审计。第四阶段增加集群组件、Webhook 和 CRD 双向关联与风险提示。第五阶段增加原生 CEL 策略及绑定的查看、预检、变更和审计。已通过本地模拟 API 和页面交互测试，发布后需复验真实集群与权限。 |
| [Istio 应用网关证书](cert-manager.md#应用网关-https-的平台证书) | 集群组件 → Istio → 安装或编辑 → 对外入口下方的「应用网关 HTTPS 证书」 | 统一域名默认 `ackcp.cloud`。可引用 `istio-system` 中的 TLS Secret，或在安全连接下导入、更新组件专用的 `ackcp-cloud-tls`。配置仅保存域名和 Secret 名称。更改任一项后按命名空间同步已发布 HTTPS 应用的 ListenerSet，发布后需复核 DNS 和实际证书。 |
| [应用网关 HTTPS](application-release.md) | 应用服务 → 配置 → 基本 → 对外暴露 → 网关 HTTPS | 复用现有 Istio 端口池和[平台证书](cert-manager.md)，每个服务独占一个端口。监听限制域名，HTTPRoute 按监听名和路径匹配。无需新增 SQL。已验证本地 Helm 渲染与 Chrome 模拟接口，实际网关握手和访问限制需在发布后验证。 |
| [证书管理](cert-manager.md) | 平台「集群 → 证书管理」和租户「资源 → 证书」 | 本地回环 API 测试覆盖签发、权限、续期与冲突。Chrome 模拟数据检查证书快速填写及租户入口。cert-manager 自动续证，服务由使用方重载或滚动重启。真实签发和准入需发布后联调。 |
| 全新安装 | [安装 SQL](../../platform-data/src/main/resources/db/install.sql) 和[安装步骤](../../README.md#42-全新安装数据库) | 在独立 MySQL 8.0.22 空库、独立 Redis 验证过管理员登录、OAuth PKCE 授权、经网关查询空集群列表。权限、内置角色和 Web 客户端是安装种子。 |
| 故障时间线 | 应用详情 → 发布记录 → 故障时间线 | Chrome 使用合成数据验证了发布日志、Kubernetes 事件、告警筛选和带时间范围的事发日志跳转。过期集群事件无法在平台回看。 |
| 多集群对比 | 集群管理 → 版本与配置对比 | 可选 2–4 个集群。登记值、组件探测结果和最近安装的规格快照分别标出来源；Chrome 用合成集群验证了差异和未知值筛选。 |
| 依赖初始化与集群连接 | 后台任务、集群凭据轮换和停用 | 依赖初始化使用 `platform_app_dependency.init_attempt_id` 认领任务并校验结果写回，超时后旧结果无法覆盖重试。[字段用途与重试流程](application-release.md#中间件依赖初始化)。执行面按集群连接版本失效缓存。覆盖了独立会话和多个客户端工厂的并发测试。 |
| 流水线归档 | 单次运行的归档写入 | Pod 日志在事务外读取，入库时对运行记录加行锁。独立 MySQL 8.0.22、两个 JVM 验证了同一运行竞争、不同运行并行以及迟到日志保护。 |
| Harbor 同步 | 镜像仓库 → 平台安装的 Harbor → 同步全部或重建账号 | 通过 [platform-common 的公共 Redisson 锁](distributed-lock.md) 按集群和项目互斥。两个 JVM 对同一 Redis 验证了同项目竞争、不同项目并行。业务并发测试替代了 Harbor HTTP。robot 重建仍保留先删后建的顺序。 |
| 应用监控 | 应用详情 → 监控 | Chrome 合成数据覆盖 6 小时视图、服务与依赖趋势、按发布对象匹配告警、带工作负载和时间范围的日志链接，以及发布标记到故障时间线。经真实网关验证了租户范围和指标源断开时的展示数据。[功能文档与截图](application-monitoring.md) |
| 环境晋级 | 应用详情 → 发布记录 → 已上线版本 → 晋级 | 经真实网关、MySQL 和 Redis 并发确认同一预览得到同一执行，数据库只有一条目标发布。进一步验证了过期预览、跨租户阻断、源环境值隔离，以及目标线上 4 副本和待发草稿 12 副本分别保留。Kubernetes 试渲染响应由本地服务模拟。[功能文档与截图](environment-promotion.md) |

## 本次安装与复验

两个功能的数据库结构和接口授权已合入 `install.sql`。在 MySQL 8.0.22 新建空库导入后核对 45 张表，38 张为空，7 张仅有安装种子；含 1 个管理员、553 条权限与 1033 条角色权限关系。随后在独立 Redis 和该空库上启动认证、执行面、业务 API 与网关，验证管理员登录、OAuth PKCE 换票和授权读取。晋级与监控联测使用导入之后写入的测试应用，验收后移除了测试库。

后端功能回归可在仓库根目录运行：

```bash
mvn -pl platform-api -am "-Dtest=AppMonitoringServiceTest,AppPromotionPlanTest,AppPromotionServiceTest,AppReleaseServiceTest,AppCanaryServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

上述 125 项用例在当前工作区通过。前端生产构建、3 项健康判断测试与两个页面的 Chrome 交互验收通过。集群上的镜像拉取、Pod 就绪、Istio 流量和 exporter 采集仍需用对应集群的数据核验。

部分历史用例会直接打开开发期的迁移文件。例如认证模块的 `OAuthClientPermissionMigrationTest` 读取 2026 年 11 月的两份 SQL。当前工作区已移除这批历史文件，直接运行全量测试会在该模块中止。本次在独立源文件副本中补入缺少的 121 份历史 SQL 作为测试输入，执行 `mvn -o -B package`。7 个模块打包成功，3331 项测试全部通过，跳过 0 项。平台安装仍使用单份 `install.sql`。

流水线与 Harbor 的复验命令见[编译与测试](../../README.md#43-编译与测试)。
