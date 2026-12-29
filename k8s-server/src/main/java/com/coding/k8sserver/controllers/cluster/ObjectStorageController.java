package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.objectstorage.ObjectBucketDTO;
import com.coding.common.models.objectstorage.ObjectBucketAnonymousRequestDTO;
import com.coding.common.models.objectstorage.ObjectBucketQuotaRequestDTO;
import com.coding.common.models.objectstorage.ObjectBucketRequestDTO;
import com.coding.common.models.objectstorage.ObjectBucketStatDTO;
import com.coding.common.models.objectstorage.ObjectBucketStatsRequestDTO;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.common.models.objectstorage.ObjectCredentialGetRequestDTO;
import com.coding.common.models.objectstorage.ObjectCredentialRequestDTO;
import com.coding.common.models.objectstorage.ObjectCredentialRevokeRequestDTO;
import com.coding.common.models.objectstorage.ObjectDeleteRequestDTO;
import com.coding.common.models.objectstorage.ObjectListRequestDTO;
import com.coding.common.models.objectstorage.ObjectListResultDTO;
import com.coding.common.models.objectstorage.ObjectStatDTO;
import com.coding.common.models.objectstorage.ObjectStatRequestDTO;
import com.coding.common.models.objectstorage.SeaweedS3ConfigRequestDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.SeaweedS3Service;
import io.minio.GetObjectResponse;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * 对象存储（SeaweedFS）的集群侧操作。
 *
 * <h2>为什么是 UPSTREAM 边界</h2>
 * 租户要在控制台看自己桶里的对象 —— 和 {@code /workload-probes} 同形：本层不做租户边界判定，
 * **桶归属校验在上游 platform-api**（按台账判断 bucket.tenant_id）。k8s-server 只用平台自己的
 * {@code platform-admin} 身份访问 S3，不接收也不使用租户凭据。
 *
 * <h2>为什么不在这里做业务判断</h2>
 * 「谁能建桶 / 配额是多少 / 桶属于谁」全在 platform-api；本层只做 S3 侧 I/O 与配置 Secret 维护。
 */
@Tag(name = "集群域-对象存储", description = "S3 桶 / 对象（只读）/ 凭据配置（SeaweedFS）")
@RestController
@RequestMapping("/object-storage")
public class ObjectStorageController implements AccessBoundaryAware {

    private final SeaweedS3Service service;
    private final ResourceAccessResolver accessResolver;

    public ObjectStorageController(SeaweedS3Service service, ResourceAccessResolver accessResolver) {
        this.service = service;
        this.accessResolver = accessResolver;
    }

    /** 声明本控制器采用 UPSTREAM 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

    /**
     * 确保平台 S3 配置文件存在（含 platform-admin 身份）。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/config/ensure")
    @Operation(summary = "确保平台 S3 配置文件存在（含 platform-admin 身份）",
            description = "组件安装前由 platform-api 调用；已存在则原样保留")
    public ResponseData<Void> ensureConfig(@RequestBody SeaweedS3ConfigRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        service.ensureConfigSecret(request.getClusterId());
        return new ResponseData<>();
    }

    /**
     * 列桶（平台 admin 身份，用于对账）。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 ObjectBucketDTO 列表
     */
    @PostMapping("/buckets/list")
    @Operation(summary = "列桶（平台 admin 身份，用于对账）")
    public ResponseData<List<ObjectBucketDTO>> listBuckets(@RequestBody ObjectBucketRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.listBuckets(request.getClusterId(), request.getEndpoint()));
    }

    /**
     * 桶的当前用量（列举有上限，到顶标 truncated）。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 ObjectBucketStatDTO 列表
     */
    @PostMapping("/buckets/stats")
    @Operation(summary = "桶的当前用量（列举有上限，到顶标 truncated）")
    public ResponseData<List<ObjectBucketStatDTO>> bucketStats(@RequestBody ObjectBucketStatsRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.bucketStats(request.getClusterId(),
                request.getEndpoint(), request.getBuckets()));
    }


    /**
     * 开/关桶的匿名读（改 S3 的 anonymous 身份；会滚动网关）。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/buckets/anonymous")
    @Operation(summary = "开/关桶的匿名读（改 S3 的 anonymous 身份；会滚动网关）")
    public ResponseData<Void> setAnonymousRead(@RequestBody ObjectBucketAnonymousRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        service.setAnonymousRead(request.getClusterId(), request.getBucket(),
                Boolean.TRUE.equals(request.getAnonymousRead()));
        return new ResponseData<>();
    }

    /**
     * 设置桶容量上限（SeaweedFS ?seaweedfs-quota；&lt;=0 = 清除）。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/buckets/quota")
    @Operation(summary = "设置桶容量上限（SeaweedFS ?seaweedfs-quota；<=0 = 清除）")
    public ResponseData<Void> setBucketQuota(@RequestBody ObjectBucketQuotaRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        service.setBucketQuota(request.getClusterId(), request.getEndpoint(), request.getBucket(),
                request.getQuotaBytes() == null ? 0 : request.getQuotaBytes());
        return new ResponseData<>();
    }

    /**
     * 建桶（幂等）。
     *
     * @param request 请求参数
     * @return 本次确实新建时返回 true，已存在时返回 false
     */
    @PostMapping("/buckets/create")
    @Operation(summary = "建桶（幂等），返回是否由本次请求新建")
    public ResponseData<Boolean> createBucket(@RequestBody ObjectBucketRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 仅用于 API 侧判定配额写入失败时是否有权清理本次新建的桶。
        return new ResponseData<>(service.createBucket(request.getClusterId(), request.getEndpoint(), request.getBucket()));
    }

    /**
     * 删桶（非空桶会被 S3 拒绝；幂等）。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/buckets/delete")
    @Operation(summary = "删桶（非空桶会被 S3 拒绝；幂等）")
    public ResponseData<Void> deleteBucket(@RequestBody ObjectBucketRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        service.deleteBucket(request.getClusterId(), request.getEndpoint(), request.getBucket());
        return new ResponseData<>();
    }

    /**
     * 列对象（前缀 + key 游标分页）。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ObjectListResultDTO
     */
    @PostMapping("/objects/list")
    @Operation(summary = "列对象（前缀 + key 游标分页）")
    public ResponseData<ObjectListResultDTO> listObjects(@RequestBody ObjectListRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.listObjects(request.getClusterId(), request.getEndpoint(),
                request.getBucket(), request.getPrefix(), request.getAfter(), request.getMaxKeys(),
                request.getDelimiter()));
    }

    /**
     * 上传单个对象：请求体是原始字节流（不是 JSON / multipart）。
     *
     * <p>{@code size} 必带 —— MinIO 的 putObject 需要对象长度；不缓冲、不落临时文件。
     */
    @PostMapping("/objects/upload")
    @Operation(summary = "上传单个对象（原始字节流）")
    public ResponseData<Void> upload(@RequestParam String clusterId,
                                     @RequestParam String endpoint,
                                     @RequestParam String bucket,
                                     @RequestParam String key,
                                     @RequestParam long size,
                                     @RequestParam(required = false) String contentType,
                                     HttpServletRequest request)
            throws IOException {
        accessResolver.assertClusterAccess(clusterId);
        service.putObject(clusterId, endpoint, bucket, key, contentType, size, request.getInputStream());
        return new ResponseData<>();
    }

    /**
     * 删除单个对象。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/objects/delete")
    @Operation(summary = "删除单个对象")
    public ResponseData<Void> deleteObject(@RequestBody ObjectDeleteRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        service.removeObject(request.getClusterId(), request.getEndpoint(),
                request.getBucket(), request.getKey());
        return new ResponseData<>();
    }

    /**
     * 对象元数据。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ObjectStatDTO
     */
    @PostMapping("/objects/stat")
    @Operation(summary = "对象元数据")
    public ResponseData<ObjectStatDTO> statObject(@RequestBody ObjectStatRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.statObject(request.getClusterId(), request.getEndpoint(),
                request.getBucket(), request.getKey()));
    }

    /**
     * 下载对象：流式回传（大小上限由 platform-api 先 stat 再判断）。
     *
     * <p>⚠️ 这是流式端点，**不要加审计注解** —— 审计的单元是「一次用户请求」，
     * 把流式响应拖进审计路径没有意义；platform-api 那一层已经有审计。
     */
    @GetMapping("/objects/download")
    @Operation(summary = "下载对象（流式；GET 便于上游用 streamGet 原样透传）")
    public ResponseEntity<InputStreamResource> download(@RequestParam String clusterId,
                                                        @RequestParam(required = false) String endpoint,
                                                        @RequestParam String bucket,
                                                        @RequestParam String key) {
        accessResolver.assertClusterAccess(clusterId);
        GetObjectResponse object = service.openObject(clusterId, endpoint, bucket, key);
        String fileName = key.substring(key.lastIndexOf('/') + 1);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(fileName, StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(new InputStreamResource(object));
    }

    /**
     * 发放凭据（写 bucket-scoped identity + Secret，滚动 S3 网关）。
     *
     * @param request 请求参数
     * @return 接口返回的文本及响应状态
     */
    @PostMapping("/credentials/create")
    @Operation(summary = "发放凭据（写 bucket-scoped identity + Secret，滚动 S3 网关）")
    public ResponseData<String> createCredential(@RequestBody ObjectCredentialRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.addCredential(request.getClusterId(), request.getEndpoint(),
                request.getIdentityName(), request.getSecretName(), request.getActions()));
    }

    /**
     * 读取凭据（AK/SK；platform-api 校验权限后取用）。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ObjectCredentialDTO
     */
    @PostMapping("/credentials/get")
    @Operation(summary = "读取凭据（AK/SK；platform-api 校验权限后取用）")
    public ResponseData<ObjectCredentialDTO> getCredential(@RequestBody ObjectCredentialGetRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.readCredential(request.getClusterId(), request.getSecretName()));
    }

    /**
     * 吊销凭据（删 identity + 删 Secret + 滚动）。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/credentials/revoke")
    @Operation(summary = "吊销凭据（删 identity + 删 Secret + 滚动）")
    public ResponseData<Void> revokeCredential(@RequestBody ObjectCredentialRevokeRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        service.revokeCredential(request.getClusterId(), request.getEndpoint(),
                request.getIdentityName(), request.getSecretName());
        return new ResponseData<>();
    }
}
