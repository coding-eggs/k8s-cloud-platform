package com.coding.platformapi.services;

import com.coding.common.audit.AuditTargetResolver;
import com.coding.common.exception.FailureDiagnostics;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.lock.DistributedLockException;
import com.coding.common.lock.DistributedLockExecutor;
import com.coding.common.lock.DistributedLockExecutor.HeldLock;
import com.coding.common.models.objectstorage.ObjectBucketDTO;
import com.coding.common.models.objectstorage.ObjectBucketStatDTO;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.common.models.objectstorage.ObjectListItemDTO;
import com.coding.common.models.objectstorage.ObjectListResultDTO;
import com.coding.common.models.objectstorage.ObjectStatDTO;
import com.coding.data.mapper.system.PlatformObjectBucketMapper;
import com.coding.data.mapper.system.PlatformObjectCredentialMapper;
import com.coding.data.mapper.system.PlatformObjectQuotaMapper;
import com.coding.data.models.system.PlatformObjectBucket;
import com.coding.data.models.system.PlatformObjectCredential;
import com.coding.data.models.system.PlatformObjectQuota;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.configs.ObjectStorageProperties;
import com.coding.platformapi.k8s.K8sObjectStorageClient;
import com.coding.platformapi.models.ObjectStorageBucketAnonymous;
import com.coding.platformapi.models.ObjectStorageBucketRef;
import com.coding.platformapi.models.ObjectStorageBucketQuota;
import com.coding.platformapi.models.ObjectStorageBucketView;
import com.coding.platformapi.models.ObjectStorageCreateBucket;
import com.coding.platformapi.models.ObjectStorageCredentialRef;
import com.coding.platformapi.models.ObjectStorageCredentialView;
import com.coding.platformapi.models.ObjectStorageObjectQuery;
import com.coding.platformapi.models.ObjectStorageObjectRef;
import com.coding.platformapi.models.ObjectStorageObjectUpload;
import com.coding.platformapi.models.ObjectStorageQuotaSet;
import com.coding.platformapi.models.ObjectStorageQuotaView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 对象存储（SeaweedFS）的业务编排。
 *
 * <h2>职责边界</h2>
 * <ul>
 *   <li>台账（谁拥有哪个桶、发过哪些凭据、配额多少）——本层 + platform-data；</li>
 *   <li>S3 侧 I/O（建删桶、列对象、写 identities 配置）——k8s-server（{@link K8sObjectStorageClient}）；</li>
 *   <li>鉴权：桶的归属看台账，**不信任前端传的桶名**；凭据吊销/发放只有管理员能调。</li>
 * </ul>
 *
 * <h2>为什么列表不查 S3</h2>
 * 桶级身份连 {@code ListBuckets} 都没有权限（这正是隔离），所以「某个租户有哪些桶」只能由台账回答。
 * 台账与 S3 的漂移用 {@link #reconcile}（管理员手动对账）处理。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ObjectStorageService {

    /** 用户可读的名字部分：小写字母/数字/连字符，3~30 位 */
    private static final Pattern NAME = Pattern.compile("^[a-z0-9][a-z0-9-]{1,28}[a-z0-9]$");

    private final PlatformObjectBucketMapper buckets;
    private final PlatformObjectCredentialMapper credentials;
    private final PlatformObjectQuotaMapper quotas;
    private final K8sObjectStorageClient s3;
    private final ClusterComponentService components;
    /** 每集群的对象存储地址（没配则推导，见 {@link #endpoint(String)}） */
    private final ClusterService clusterService;
    /** 默认上限 / 下载上限（见 application.yaml 的 platform.object-storage） */
    private final ObjectStorageProperties properties;
    private final DistributedLockExecutor locks;

    // ==================== 桶 ====================

    /** tenantId 为 null = 管理员平台视图（全部租户） */
    public List<ObjectStorageBucketView> listBuckets(String clusterId, String tenantId) {
        requireCluster(clusterId);
        List<PlatformObjectBucket> rows = tenantId == null || tenantId.isBlank()
                ? buckets.selectByCluster(clusterId)
                : buckets.selectByTenant(clusterId, tenantId);
        return rows.stream().map(b -> toView(b, credentials.selectActiveByBucket(b.getId()).size())).toList();
    }

    /**
     * 在同一集群的租户额度锁内完成建桶、配额设置和登记。
     *
     * @param req 集群、归属租户、逻辑桶名及可选的容量上限
     * @param operator 发起建桶的操作人
     * @return 已确认登记的存储桶
     */
    public ObjectStorageBucketView createBucket(ObjectStorageCreateBucket req, String operator) {
        requireCluster(req.getClusterId());
        if (isBlank(req.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择桶归属的租户");
        }
        String name = req.getName() == null ? "" : req.getName().trim().toLowerCase();
        if (!NAME.matcher(name).matches()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "桶名只能用 3~30 位小写字母/数字/连字符，且以字母或数字开头结尾");
        }
        String bucket = bucketName(req.getTenantId(), name);
        // 物理桶名前缀固定长度。同租户共享额度，同集群内前缀相同的桶也不会并行接管。
        String lockKey = "object-bucket:" + req.getClusterId() + ":" + bucketName(req.getTenantId(), "");
        try (HeldLock ignored = locks.acquire(lockKey, Duration.ofSeconds(30))) {
            // 取得锁后重读重名和额度，直到登记或补偿结束才放行下一次申请。
            return createUnderLock(req, operator, name, bucket, lockKey);
        } catch (DistributedLockException failure) {
            String message = switch (failure.reason()) {
                case BUSY -> "当前租户正在建桶，请稍后重试";
                case INTERRUPTED -> "等待建桶时被中断";
                case LOST -> "建桶锁已失效，请核对存储桶和台账";
            };
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, message, failure);
        }
    }

    private ObjectStorageBucketView createUnderLock(ObjectStorageCreateBucket req, String operator, String name,
                                                     String bucket, String lockKey) {
        if (buckets.selectActiveByBucket(req.getClusterId(), bucket) != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "桶已存在：" + bucket);
        }
        int used = buckets.countActiveByTenant(req.getClusterId(), req.getTenantId());
        int max = maxBuckets(req.getClusterId(), req.getTenantId());
        if (used >= max) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该租户的桶数已达上限（" + used + "/" + max + "），请先删除不用的桶或调整上限");
        }

        if (req.getQuotaBytes() != null && req.getQuotaBytes() <= 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "容量上限必须大于 0（留空 = 不限）");
        }

        String clusterId = req.getClusterId();
        String creationEndpoint = endpoint(clusterId);
        requireBucketLock(lockKey);
        // 幂等成功可能只是复用了现有桶，只有本次新建的桶才允许在配额失败时清理。
        boolean created = s3.createBucket(clusterId, creationEndpoint, bucket);
        // 复用旧桶或缺少明确的新建回执时，不获取自动删除所需的创建时间。
        String createdAt = created ? creationTime(clusterId, creationEndpoint, bucket) : null;
        BucketCreation creation = new BucketCreation(clusterId, creationEndpoint, bucket, createdAt, lockKey);
        if (req.getQuotaBytes() != null) {
            // 确认同一存储地址上的配额写入成功，再登记平台台账。
            setInitialQuota(creation, req.getQuotaBytes());
        }

        PlatformObjectBucket row = new PlatformObjectBucket();
        row.setId("obk_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        row.setClusterId(req.getClusterId());
        row.setBucket(bucket);
        row.setTenantId(req.getTenantId());
        row.setDisplayName(isBlank(req.getDisplayName()) ? name : req.getDisplayName().trim());
        row.setStatus("ACTIVE");
        row.setCreatedBy(operator);
        row.setCreatedAt(new Date());
        row.setUpdatedAt(new Date());
        row.setQuotaBytes(req.getQuotaBytes());
        row.setAnonymousRead(false);
        // 登记失败先核查是否已提交，再决定能否回收本次新建的桶。
        registerBucket(row, creation);
        log.info("对象存储：租户 {} 在集群 {} 建桶 {}（操作者 {}）",
                req.getTenantId(), req.getClusterId(), bucket, operator);
        return toView(row, 0);
    }

    /**
     * 单次建桶所用的地址和补偿依据，不跨请求共享。
     *
     * @param clusterId 目标集群
     * @param endpoint 本次建桶使用的存储地址
     * @param bucket 带租户前缀的物理桶名
     * @param createdAt 仅本次明确新建且读到创建时间时有值，缺失时不自动删桶
     * @param lockKey 本次建桶需持有的额度锁
     */
    private record BucketCreation(String clusterId, String endpoint, String bucket, String createdAt, String lockKey) {
    }

    /** S3 创建回执只能证明当时新建成功。额外记录远端时间用于识别同名重建，无法读取时仍允许正常登记。 */
    private String creationTime(String clusterId, String endpoint, String bucket) {
        try {
            return s3.listBuckets(clusterId, endpoint).stream()
                    .filter(item -> bucket.equals(item.getName()))
                    .map(ObjectBucketDTO::getCreationDate)
                    .filter(date -> !isBlank(date)).findFirst().orElse(null);
        } catch (RuntimeException failure) {
            log.warn("无法确认新建桶的创建时间，停用本次自动补偿", FailureDiagnostics.diagnostic(failure));
            return null;
        }
    }

    /** 容量写入沿用建桶使用的地址，切换后不得对另一存储系统中的同名桶写入或补偿。 */
    private void setInitialQuota(BucketCreation creation, long quotaBytes) {
        try {
            if (creation.endpoint().equals(endpoint(creation.clusterId()))) {
                // 等待存储可用性检查时可能丢锁，下发前须再次核对。
                requireBucketLock(creation.lockKey());
                s3.setBucketQuota(creation.clusterId(), creation.endpoint(), creation.bucket(), quotaBytes);
                return;
            }
        } catch (RuntimeException failure) {
            boolean removed = rollbackNewBucket(creation);
            String message = removed ? "容量上限设置失败，已回滚本次建桶" : "容量上限设置失败，请先核对存储桶和配额状态";
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, message, failure);
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "对象存储地址已变化，请核对存储桶和配额状态");
    }

    /** 可能是提交后丢失回执。只认本次生成的记录 ID，其他请求的登记不得视为成功或作为删除依据。 */
    private void registerBucket(PlatformObjectBucket row, BucketCreation creation) {
        requireBucketLock(creation.lockKey());
        try {
            if (buckets.insert(row) != 1) {
                throw new IllegalStateException("未确认存储桶登记行数");
            }
        } catch (RuntimeException failure) {
            PlatformObjectBucket active;
            try {
                active = buckets.selectActiveByBucket(row.getClusterId(), row.getBucket());
            } catch (RuntimeException lookup) {
                log.warn("建桶后无法回读台账，已保留远端桶", FailureDiagnostics.diagnostic(lookup));
                throw FailureDiagnostics.technical(EnumResponseType.ERROR, "存储桶登记未确认，请核对存储桶和台账", failure);
            }
            if (active != null && row.getId().equals(active.getId()) && row.getTenantId().equals(active.getTenantId())) {
                log.warn("存储桶登记回执异常，已核对本次记录", FailureDiagnostics.diagnostic(failure));
                return;
            }
            // 只有确实没有活动登记时才尝试补偿，已被其他请求接管的桶不能动。
            boolean removed = active == null && rollbackNewBucket(creation);
            String message = removed ? "存储桶登记失败，已回滚本次建桶" : "存储桶登记未确认，请核对存储桶和台账";
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, message, failure);
        }
    }

    /** 地址、远端创建时间、平台登记及持锁状态均通过复核后，才允许补偿本次新建的桶。 */
    private boolean rollbackNewBucket(BucketCreation creation) {
        try {
            if (creation.createdAt() == null || !creation.endpoint().equals(endpoint(creation.clusterId()))) {
                return false;
            }
            // 平台外的同名替换不受额度锁约束。看不到原创建时间时保留远端桶。
            String current = creationTime(creation.clusterId(), creation.endpoint(), creation.bucket());
            if (!creation.createdAt().equals(current)
                    || buckets.selectActiveByBucket(creation.clusterId(), creation.bucket()) != null) {
                return false;
            }
            requireBucketLock(creation.lockKey());
            s3.deleteBucket(creation.clusterId(), creation.endpoint(), creation.bucket());
            return true;
        } catch (RuntimeException cleanup) {
            log.warn("建桶失败后清理未确认，需人工核对", FailureDiagnostics.diagnostic(cleanup));
            return false;
        }
    }

    /** 续期异常或锁已转移时中止旧请求，不能再提交新的写入。 */
    private void requireBucketLock(String key) {
        try {
            locks.requireOwnership(key);
        } catch (RuntimeException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "建桶锁状态未确认，请核对存储桶和台账", failure);
        }
    }

    /**
     * 桶的当前用量。只统计**调用方有权看到**的桶 —— 桶名是可猜的（`t-<租户短码>-<名字>`），
     * 不能前端传什么就查什么。
     *
     * <p>S3 没有"桶大小"API，k8s-server 会递归列举求和，并有对象数上限（到顶 truncated → 页面显示「≥」）。
     */
    public List<ObjectBucketStatDTO> bucketStats(String clusterId, String tenantId, List<String> bucketNames) {
        requireCluster(clusterId);
        if (bucketNames == null || bucketNames.isEmpty()) {
            return List.of();
        }
        List<PlatformObjectBucket> rows = tenantId == null || tenantId.isBlank()
                ? buckets.selectByCluster(clusterId)
                : buckets.selectByTenant(clusterId, tenantId);
        Set<String> allowed = rows.stream()
                .filter(b -> b.getDeletedAt() == null && "ACTIVE".equals(b.getStatus()))
                .map(PlatformObjectBucket::getBucket)
                .collect(Collectors.toSet());
        // 单次最多统计 50 个桶：每桶是一次递归列举，别让一个请求把网关拖死
        List<String> target = bucketNames.stream().distinct().filter(allowed::contains).limit(50).toList();
        // 只向通过组件检查的 S3 入口查询可见桶，没有匹配项时不请求执行面。
        return target.isEmpty() ? List.of() : s3.bucketStats(clusterId, endpoint(clusterId), target);
    }

    /** 删除指定存储桶。 */
    public void deleteBucket(ObjectStorageBucketRef req, String operator) {
        // 管理端按桶 ID 取得台账，后续以台账中的集群和物理桶名为准。
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), null);
        // 清理使用集群配置的原有 S3 入口，不以当前组件探测是否通过为前提。
        String endpoint = configuredEndpoint(bucket.getClusterId());
        // 先删 S3 桶：非空会被拒，错误信息由 k8s-server 归一（"桶里还有对象"）
        s3.deleteBucket(bucket.getClusterId(), endpoint, bucket.getBucket());
        // 桶没了，桶上的凭据也一并吊销（配置里删 identity + 删 Secret）
        for (PlatformObjectCredential credential : credentials.selectActiveByBucket(bucket.getId())) {
            try {
                s3.revokeCredential(bucket.getClusterId(), endpoint,
                        credential.getIdentityName(), credential.getSecretName());
            } catch (Exception e) {
                // 凭据清理失败不阻断删桶（桶已经删了），但要留痕
                log.warn("删桶时吊销凭据 {} 失败", credential.getId(), FailureDiagnostics.diagnostic(e));
            }
            // 即使远端清理抛出异常，平台仍将该凭据标记为已吊销。
            credentials.revoke(credential.getId(), new Date());
        }
        // 桶删了就把匿名读也摘掉：否则同名桶重建后会莫名其妙地是公开的
        if (Boolean.TRUE.equals(bucket.getAnonymousRead())) {
            try {
                s3.setAnonymousRead(bucket.getClusterId(), bucket.getBucket(), false);
            } catch (Exception e) {
                log.warn("删桶时关闭匿名读失败", FailureDiagnostics.diagnostic(e));
            }
        }
        // 远端桶删除成功后再软删除台账，凭据和匿名读清理失败不撤销删桶结果。
        buckets.softDelete(bucket.getId(), new Date());
        log.info("对象存储：删除桶 {}（操作者 {}）", bucket.getBucket(), operator);
    }

    // ==================== 配额 ====================

    /**
     * 某租户的桶配额与用量。
     *
     * @param clusterId 目标集群标识
     * @param tenantId 租户标识
     */
    public ObjectStorageQuotaView quota(String clusterId, String tenantId) {
        requireCluster(clusterId);
        if (isBlank(tenantId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请指定租户");
        }
        PlatformObjectQuota row = quotas.selectByClusterTenant(clusterId, tenantId);
        int used = buckets.countActiveByTenant(clusterId, tenantId);
        return new ObjectStorageQuotaView(tenantId, used,
                row == null ? properties.getDefaultMaxBuckets() : row.getMaxBuckets(),
                row == null ? null : row.getUpdatedBy(),
                row == null ? null : row.getUpdatedAt());
    }

    /** 设置某租户的桶数上限（仅管理员）。 */
    public void setQuota(ObjectStorageQuotaSet req, String operator) {
        requireCluster(req.getClusterId());
        requireStorage(req.getClusterId());
        if (isBlank(req.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请指定租户");
        }
        Integer max = req.getMaxBuckets();
        if (max == null || max < 0 || max > 100) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "桶数上限必须在 0~100 之间");
        }
        PlatformObjectQuota row = new PlatformObjectQuota();
        row.setClusterId(req.getClusterId());
        row.setTenantId(req.getTenantId());
        row.setMaxBuckets(max);
        row.setUpdatedBy(operator);
        row.setUpdatedAt(new Date());
        quotas.upsert(row);
    }

    // ==================== 凭据 ====================

    /**
     * 列出目标存储桶关联的访问凭据。
     *
     * @param bucketId 平台存储桶记录标识，用于核对归属并查询有效凭据
     * @param tenantId 租户标识
     */
    public List<ObjectStorageCredentialView> listCredentials(String bucketId, String tenantId) {
        PlatformObjectBucket bucket = requireBucket(bucketId, tenantId);
        return credentials.selectActiveByBucket(bucket.getId()).stream()
                .map(c -> new ObjectStorageCredentialView(c.getId(), bucket.getId(), c.getIdentityName(),
                        c.getAccessKey(), c.getStatus(), c.getCreatedBy(), c.getCreatedAt()))
                .toList();
    }

    /**
     * 为指定桶发放独立身份，权限限于该桶的读取、写入、列举和标签操作。
     * 签发时返回核验过的凭据，台账保存访问标识和 Secret 名称，后续查看时再按权限读取 Secret。
     */
    public ObjectCredentialDTO issueCredential(ObjectStorageBucketRef req, String operator) {
        // 根据目标桶确定集群和所属租户，签发的权限仅覆盖该物理桶。
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), null);
        String clusterId = bucket.getClusterId();
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String identity = "bucket-" + bucket.getBucket() + "-" + suffix;
        if (identity.length() > 120) {
            identity = identity.substring(0, 120);
        }
        String secretName = "platform-seaweedfs-cred-" + suffix;
        List<String> actions = List.of(
                "Read:" + bucket.getBucket(),
                "Write:" + bucket.getBucket(),
                "List:" + bucket.getBucket(),
                "Tagging:" + bucket.getBucket());

        // 确认对象存储可用后解析入口，失败补偿也使用这次选定的地址。
        String s3Endpoint = endpoint(clusterId);
        // 在执行面创建桶级身份和配套 Secret，返回的访问标识用于回读核对。
        String accessKey = s3.createCredential(clusterId, s3Endpoint, identity, secretName, actions);

        PlatformObjectCredential row = new PlatformObjectCredential();
        row.setId("ocr_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        row.setClusterId(clusterId);
        row.setBucketId(bucket.getId());
        row.setTenantId(bucket.getTenantId());
        row.setIdentityName(identity);
        row.setAccessKey(accessKey);
        row.setSecretName(secretName);
        row.setStatus("ACTIVE");
        row.setCreatedBy(operator);
        row.setCreatedAt(new Date());
        try {
            // 先核对新建 Secret，避免把尚不能使用的凭据发布到台账。
            ObjectCredentialDTO issued = s3.getCredential(clusterId, secretName);
            if (issued == null || isBlank(accessKey) || !accessKey.equals(issued.getAccessKey())
                    || isBlank(issued.getSecretKey())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "对象存储凭据读取不完整，请重试");
            }
            // Secret 与签发结果一致后才登记凭据，写入未成功时进入本次签发的补偿流程。
            if (credentials.insert(row) != 1) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "对象存储凭据保存失败，请重试");
            }
            log.info("对象存储：为桶 {} 发放凭据 {}（操作者 {}）", bucket.getBucket(), identity, operator);
            return issued;
        } catch (RuntimeException failure) {
            // 调用方还未收到密钥，仅回收刚刚签发的身份，不能按桶批量清理。
            revokeUndelivered(row, s3Endpoint);
            throw failure;
        }
    }

    /** 写入可能已提交但响应丢失。远端撤销后核对本次身份，再同步对应台账。 */
    private void revokeUndelivered(PlatformObjectCredential row, String s3Endpoint) {
        try {
            // 按本次签发的身份和 Secret 名称撤销，保留同桶其他凭据。
            s3.revokeCredential(row.getClusterId(), s3Endpoint, row.getIdentityName(), row.getSecretName());
            // 远端回收后重读台账，核对身份一致才标记这次未交付的记录。
            PlatformObjectCredential saved = credentials.selectById(row.getId());
            if (saved != null && row.getIdentityName().equals(saved.getIdentityName())
                    && row.getSecretName().equals(saved.getSecretName())) {
                credentials.revoke(row.getId(), new Date());
            }
        } catch (RuntimeException cleanup) {
            log.warn("集群 {} 的未交付凭据 {} 回收失败，需人工核对，异常类型 {}",
                    row.getClusterId(), row.getId(), cleanup.getClass().getSimpleName());
        }
    }

    /**
     * 查看对象存储访问凭据。
     *
     * @param req 要读取密钥对的凭据记录引用，实际 Secret 由台账确定
     * @param tenantId 租户标识
     */
    public ObjectCredentialDTO viewCredential(ObjectStorageCredentialRef req, String tenantId) {
        // 先核对凭据台账和租户归属，再按记录中的集群和 Secret 取值。
        PlatformObjectCredential row = requireCredential(req.getCredentialId(), tenantId);
        // 把实际凭据读取留在授权后的查看入口，列表查询不返回 Secret 内容。
        return s3.getCredential(row.getClusterId(), row.getSecretName());
    }

    /** 撤销对象存储访问凭据。 */
    public void revokeCredential(ObjectStorageCredentialRef req, String operator) {
        // 根据管理员指定的凭据 ID 取回身份和 Secret 名，避免从请求接收远端目标。
        PlatformObjectCredential row = requireCredential(req.getCredentialId(), null);
        // 在该凭据所属集群的 S3 入口撤销对应身份并清理 Secret。
        s3.revokeCredential(row.getClusterId(), configuredEndpoint(row.getClusterId()),
                row.getIdentityName(), row.getSecretName());
        // 单独撤销凭据时，只有远端调用返回后才标记台账已撤销。
        credentials.revoke(row.getId(), new Date());
        log.info("对象存储：吊销凭据 {}（操作者 {}）", row.getIdentityName(), operator);
    }

    // ==================== 桶内对象读写 ====================

    /**
     * 按当前租户范围查询存储桶内的对象。
     *
     * @param req 存储桶记录标识、对象键前缀、目录分隔符和分页条件
     * @param tenantId 租户标识
     */
    public ObjectListResultDTO listObjects(ObjectStorageObjectQuery req, String tenantId) {
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        // 以核验后的物理桶名为查询目标，前缀、分隔符和分页位置由请求指定。
        return s3.listObjects(bucket.getClusterId(), endpoint(bucket.getClusterId()), bucket.getBucket(),
                req.getPrefix(), req.getAfter(), req.getMaxKeys(), req.getDelimiter());
    }

    /**
     * 上传单个对象。**大小与归属校验在读流之前完成**：超限直接拒，不会写进去半个文件。
     *
     * <p>{@code size} 是调用方声明的对象长度（MinIO 需要）；{@code contentLength} 是 HTTP 实际长度
     * —— 两者任一超限都拒，避免"声明 1 字节、实际灌 1GB"这种绕过。
     * 同名 key 直接覆盖（S3 语义），前端负责提示。
     */
    public void uploadObject(ObjectStorageObjectUpload req, String tenantId,
                             long contentLength, InputStream in) {
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        long size = req.getSize() == null ? -1 : req.getSize();
        if (size <= 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "文件为空或大小未知，无法上传");
        }
        if (size > maxUploadBytes() || contentLength > maxUploadBytes()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "文件超过 " + properties.getMaxUploadMb() + "MB，控制台不支持上传，请用 SDK/客户端直连");
        }
        // 去掉对象键开头的斜杠，拒绝空键和以斜杠结尾的目录标记。
        String key = requireKey(req.getKey());
        // 上传前记录归属已核实的桶和实际对象键，失败时审计也能定位目标。
        setObjectAuditTarget(bucket, key);
        // 对象流直接传给桶所属集群的 S3 入口，长度使用已校验的声明值。
        s3.uploadObject(bucket.getClusterId(), endpoint(bucket.getClusterId()), bucket.getBucket(),
                key, req.getContentType(), size, in);
    }

    /**
     * 开/关某个桶的匿名读。**先改 S3 成功，再更新台账**（同配额）。
     *
     * <p>只影响该桶：S3 配置里那条 {@code anonymous} 身份只认 actions 里列出的桶；
     * 只给 Read，知道完整 key 才能下载，列不出目录。
     */
    public void setAnonymousRead(ObjectStorageBucketAnonymous req, String tenantId, String operator) {
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        boolean enabled = Boolean.TRUE.equals(req.getAnonymousRead());
        if (enabled) {
            requireStorage(bucket.getClusterId());
        }
        s3.setAnonymousRead(bucket.getClusterId(), bucket.getBucket(), enabled);
        buckets.updateAnonymousRead(bucket.getId(), enabled, new Date());
        log.info("对象存储：桶 {} 匿名读 -> {}（操作者 {}）", bucket.getBucket(), enabled, operator);
    }

    /**
     * 改某个已有桶的容量上限（null / &lt;= 0 = 清除）。
     *
     * <p>顺序很重要：**先改 S3**（真正生效的地方，加配额/清除 readOnly 都在它那侧），
     * 成功后再更新台账；S3 失败就不动台账，避免页面显示一个并未生效的上限。
     */
    public void setBucketQuota(ObjectStorageBucketQuota req, String tenantId, String operator) {
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        Long quotaBytes = req.getQuotaBytes() != null && req.getQuotaBytes() > 0 ? req.getQuotaBytes() : null;
        // 取消容量限制时向 S3 发送零，设置上限时传实际字节数。
        s3.setBucketQuota(bucket.getClusterId(), endpoint(bucket.getClusterId()),
                bucket.getBucket(), quotaBytes == null ? 0 : quotaBytes);
        // S3 成功后再更新台账，无上限在台账中保存为空值。
        buckets.updateQuota(bucket.getId(), quotaBytes, new Date());
        log.info("对象存储：桶 {} 的容量上限改为 {}（操作者 {}）",
                bucket.getBucket(), quotaBytes == null ? "不限" : quotaBytes + " 字节", operator);
    }

    /** 删除单个对象（v1 不做按前缀批量删：S3 的"目录"只是前缀，误点会删一片） */
    public void deleteObject(ObjectStorageObjectRef req, String tenantId) {
        // 先核对桶的租户归属，再以台账记录确定删除位置。
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        // 清理键名前导斜杠，拒绝用空键或目录标记发起删除。
        String key = requireKey(req.getKey());
        // 将实际物理桶和规范化后的对象键登记为审计目标。
        setObjectAuditTarget(bucket, key);
        // 使用原集群入口只删除指定对象，不展开同名前缀下的其他对象。
        s3.deleteObject(bucket.getClusterId(), configuredEndpoint(bucket.getClusterId()),
                bucket.getBucket(), key);
    }

    private static void setObjectAuditTarget(PlatformObjectBucket bucket, String key) {
        AuditTargetResolver.setResolvedTarget(bucket.getBucket() + "/" + key,
                new AuditTargetResolver.Scope(bucket.getTenantId(), bucket.getClusterId(), null));
    }

    /**
     * 查询对象元数据。
     *
     * @param req 目标存储桶记录标识和桶内对象键
     * @param tenantId 租户标识
     */
    public ObjectStatDTO statObject(ObjectStorageObjectRef req, String tenantId) {
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        // 通过桶的归属校验后，按实际集群入口和物理桶名查元数据。
        return s3.statObject(bucket.getClusterId(), endpoint(bucket.getClusterId()),
                bucket.getBucket(), req.getKey());
    }

    /**
     * 下载前的同步校验（返回对象元数据）：**必须在开始流式输出之前调用** ——
     * 一旦响应头发出，再抛错浏览器只会看到被截断的文件。
     */
    public ObjectStatDTO requireDownloadable(ObjectStorageObjectRef req, String tenantId) {
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        // 在开始传输前读取对象大小，超过控制台限制时仍能返回业务错误。
        ObjectStatDTO stat = s3.statObject(bucket.getClusterId(), endpoint(bucket.getClusterId()),
                bucket.getBucket(), req.getKey());
        if (stat != null && stat.getSize() > maxDownloadBytes()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "对象超过 " + properties.getMaxDownloadMb() + "MB，控制台不支持下载，请用 SDK/客户端直连");
        }
        return stat;
    }

    /** 控制台下载：把 k8s-server 的对象流原样透传给浏览器（权限/大小由 {@link #requireDownloadable} 先校验） */
    public void download(ObjectStorageObjectRef req, String tenantId, OutputStream out) {
        // 流式输出阶段沿用先前确定的租户，重新检查桶记录及归属。
        PlatformObjectBucket bucket = requireBucket(req.getBucketId(), tenantId);
        // 按台账中的集群和物理桶名打开对象流，直接写入调用方的输出流。
        s3.download(bucket.getClusterId(), endpoint(bucket.getClusterId()), bucket.getBucket(), req.getKey(), out);
    }

    // ==================== 对账（管理员） ====================

    /**
     * 台账 ↔ S3 对账：返回 S3 里有、台账里没有的桶（外部创建的）。
     *
     * <p>v1 只做「看得见」——不自动接管外部桶（归属不明，接管反而制造错误真相）。
     */
    public List<String> reconcile(String clusterId) {
        requireCluster(clusterId);
        List<String> missing = new ArrayList<>();
        // 遍历执行面实际可见的桶，仅报告缺少有效台账的名称，不自动认领。
        for (ObjectBucketDTO remote : s3.listBuckets(clusterId, endpoint(clusterId))) {
            if (buckets.selectActiveByBucket(clusterId, remote.getName()) == null) {
                missing.add(remote.getName());
            }
        }
        return missing;
    }

    // ==================== 内部 ====================

    private PlatformObjectBucket requireBucket(String bucketId, String tenantId) {
        if (isBlank(bucketId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请指定桶");
        }
        PlatformObjectBucket bucket = buckets.selectById(bucketId);
        if (bucket == null || bucket.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "桶不存在（可能已被删除）");
        }
        if (tenantId != null && !tenantId.isBlank() && !tenantId.equals(bucket.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无权访问该桶");
        }
        return bucket;
    }

    private PlatformObjectCredential requireCredential(String credentialId, String tenantId) {
        if (isBlank(credentialId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请指定凭据");
        }
        PlatformObjectCredential row = credentials.selectById(credentialId);
        if (row == null || !"ACTIVE".equals(row.getStatus())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "凭据不存在或已吊销");
        }
        if (tenantId != null && !tenantId.isBlank() && !tenantId.equals(row.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无权查看该凭据");
        }
        return row;
    }

    private int maxBuckets(String clusterId, String tenantId) {
        PlatformObjectQuota row = quotas.selectByClusterTenant(clusterId, tenantId);
        return row == null || row.getMaxBuckets() == null ? properties.getDefaultMaxBuckets() : row.getMaxBuckets();
    }

    /** 本集群对象存储的 S3 地址（含 scheme；未装组件时抛出）。供其它模块（如中间件）拼 CR 用。 */
    public String s3Endpoint(String clusterId) {
        return endpoint(clusterId);
    }

    /**
     * 平台后端访问 S3 的地址：**每集群一条连接配置**，没配就按组件安装位置推导。
     *
     * <ol>
     *   <li>{@code k8s_cluster.object_storage_url}（集群管理里填）—— 平台在集群外、业务集群时用；</li>
     *   <li>空 → {@link ComponentRecipeCatalog#seaweedS3InClusterEndpoint()}（集群内地址）。</li>
     * </ol>
     *
     * <p>为什么不在组件安装表单里：那个字段声明的是「这个 S3 对外的入口」，且绑在操作快照上
     * （改地址要重放、老快照缺字段还会把页面卡住）。连接地址是部署事实，按集群配置才说得清。
     */
    private String endpoint(String clusterId) {
        requireStorage(clusterId);
        return configuredEndpoint(clusterId);
    }

    private void requireStorage(String clusterId) {
        String reason = components.seaweedUnavailableReason(clusterId);
        if (reason != null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, "对象存储不可用：" + reason);
        }
    }

    // 清理已有资源仍需访问原桶。只有 S3 确认操作成功后才更新平台台账。
    private String configuredEndpoint(String clusterId) {
        String configured = clusterService.objectStorageUrl(clusterId);
        return isBlank(configured)
                ? ComponentRecipeCatalog.seaweedS3InClusterEndpoint()
                : configured.trim();
    }

    private static void requireCluster(String clusterId) {
        if (isBlank(clusterId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择集群");
        }
    }

    /** 统一生成带租户短码的物理桶名，用于创建存储桶或查找现有桶。 */
    public static String bucketName(String tenantId, String name) {
        return "t-" + String.format("%08x", tenantId.hashCode()) + "-" + name;
    }

    private static ObjectStorageBucketView toView(PlatformObjectBucket row, int credentialCount) {
        return new ObjectStorageBucketView(row.getId(), row.getClusterId(), row.getBucket(),
                row.getTenantId(), row.getDisplayName(), row.getStatus(), row.getCreatedBy(),
                row.getCreatedAt(), credentialCount, row.getQuotaBytes(),
                Boolean.TRUE.equals(row.getAnonymousRead()));
    }

    private long maxDownloadBytes() {
        return properties.getMaxDownloadMb() * 1024L * 1024L;
    }

    private long maxUploadBytes() {
        return properties.getMaxUploadMb() * 1024L * 1024L;
    }

    /** 对象 key 合法性：不能空、不能以 / 结尾（那是"目录标记"），去掉开头的 / */
    static String requireKey(String key) {
        String k = key == null ? "" : key.trim();
        while (k.startsWith("/")) {
            k = k.substring(1);
        }
        if (k.isEmpty() || k.endsWith("/")) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "对象名不合法（不能为空或以 / 结尾）");
        }
        return k;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
