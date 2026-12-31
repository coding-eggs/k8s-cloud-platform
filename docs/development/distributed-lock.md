# 分布式锁

`platform-common` 提供同步执行器 `DistributedLockExecutor`。同一 Redis 部署和逻辑库内，多个服务实例用同一个业务键即可串行处理同一资源。平台 API 已启用该组件，可直接通过构造器注入执行器。其他模块按需引入 `org.redisson:redisson` 和 Spring Boot 的 Redis 配置，并在应用配置上加 `@Import(DistributedLockConfiguration.class)`。每个应用实例共享一个 Redisson 客户端，连接参数取自平台的 Redis 配置。

## 调用方式

```java
String key = "harbor-project:" + clusterId + ":" + project;
return locks.withLock(key, Duration.ofSeconds(30), () -> {
    locks.requireOwnership(key);
    return syncProject(clusterId, project);
});
```

键采用「业务名:资源标识」的形式，执行器统一加 `platform:lock:` 前缀。拼接多段标识时，业务需保证各段不含分隔符，或先编码为无歧义的值。等待时间只限制取得锁的过程，`Duration.ZERO` 表示立即尝试。持锁期间由 Redisson 自动续期，回调返回或抛出异常时由执行器释放锁。回调与持锁校验在同一线程执行。

`DistributedLockException.reason()` 区分等待超时（`BUSY`）、线程中断（`INTERRUPTED`）和所有权已失效（`LOST`）。线程中断标记会保留。Redis 连接失败时异常传给调用方。涉及多步外部写入时，业务可以在关键写操作前调用 `requireOwnership(key)`；外部操作已经产生的效果仍由业务处理。

## Harbor 的事务边界

Harbor 使用 `harbor-project:<clusterId>:<project>`。现有 Redis 键与此前相同，同项目的同步、重建和清理共用同一把锁，不同项目可以并行。Harbor 的适配类负责生成项目键、等待 30 秒和转换同步提示。

公共执行器沿用调用方的事务上下文。Harbor 在项目锁入口挂起外层事务，取得锁后重新读取已提交的台账，并在释放锁前完成数据库写入。其他业务如需事务提交后再放锁，可在锁回调内调用自己定义事务边界的服务方法。流水线归档继续按单次运行取得 MySQL 行锁。

## 告警触发、恢复与中断检查

平台 API 以 `alert-delivery:<eventId>` 为锁键。触发与恢复即使使用不同渠道，也按同一个告警事件互斥。发送前会复核数据库中的事件状态，排队期间已经恢复的触发不再外发。不同事件可以并发处理。

一封邮件涉及多个事件时，[投递服务](../../platform-api/src/main/java/com/coding/platformapi/notify/AlertDeliveryService.java)按事件主键升序调用 `acquire`，整组最多等待五分钟，最后按相反顺序关闭句柄。锁由当前线程持有，发送和退避期间由 Redisson 续期，不依赖跨网络调用的数据库事务。未取得锁的事件不领取、不发送，后续同状态推送仍可处理。已领取后失去锁则停止发送。锁无法撤回已经交给 SMTP 的邮件。

[中断检查](../../platform-api/src/main/java/com/coding/platformapi/notify/AlertDeliveryRecovery.java)在启动时及之后每分钟执行，针对超过五分钟的待发记录立即尝试取得同一把锁。锁被占用时跳过，成功后按主键、原状态和截止时间更新为 `UNKNOWN`。该状态保留去重键，运维可核对邮件是否已收到，平台不会自动补发。

## 对象存储建桶

[建桶入口](../../platform-api/src/main/java/com/coding/platformapi/services/ObjectStorageService.java#L104)使用 `object-bucket:<clusterId>:t-<8 位租户短码>-`，最多等待 30 秒取得锁。管理员建桶、Milvus 和 OTel 自动建桶共用该入口。相同集群和前缀下，重名与桶数检查、远端创建、可选容量设置、台账登记和失败补偿都在同一把锁内完成。不同租户短码碰撞时也会串行，配额仍按完整租户 ID 查询。

每次写入前核对持锁状态。各 API 实例须使用相同的 Redis 和逻辑库。锁的范围仅限经过该入口的请求，远端和数据库之间的失败处理见[建桶失败处理](object-storage.md#建桶失败处理)。

## 复验

在装有 Redis 服务端的环境，从仓库根目录运行以下命令，可验证公共执行器和 Harbor 双客户端并发场景。Windows 可另传 `"-Dredis.test.executable=本机 redis-server.exe 的完整路径"`。用例启动独立的本机 Redis。

```bash
mvn -pl platform-api -am "-Dtest=DistributedLockExecutorTest,HarborRegistryServiceTest,HarborRegistryConcurrencyIT" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

2026-12-02 使用两个独立 JVM 连接同一临时 Redis，分别验证旧项目键持锁时公共执行器等待、公共执行器持锁时旧项目键等待，以及两个公共执行器争用同一项目。三种场景均在原持有者释放后才进入；其他 Harbor 项目和其他业务名下的同名资源均能在等待期间取得自己的锁。Harbor 业务回归使用模拟的 Harbor HTTP。
