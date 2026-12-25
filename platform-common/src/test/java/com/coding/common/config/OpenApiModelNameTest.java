package com.coding.common.config;

import com.coding.common.models.k8s.dto.CrdDTO;
import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.GrpcRouteDTO;
import com.coding.common.models.k8s.dto.HttpRouteDTO;
import com.coding.common.models.k8s.dto.ResourceSearch;
import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.converter.ResolvedSchema;
import io.swagger.v3.oas.models.media.Schema;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 同一次解析中放入同名模型，防止单独生成时看不到引用覆盖。 */
class OpenApiModelNameTest {

    /**
     * @param crd 自定义资源查询
     * @param gpu GPU 验收查询
     * @param search 通用资源搜索
     * @param http HTTP 路由规则
     * @param grpc gRPC 路由规则
     */
    record Models(CrdDTO.Query crd, GpuValidationView.Query gpu, ResourceSearch.Query search,
                  HttpRouteDTO.Rule http, GrpcRouteDTO.Rule grpc) {
    }

    @Test
    void keepsQueryReferencesAndTheirFieldsSeparate() {
        ResolvedSchema result = new ModelConverters().resolveAsResolvedSchema(new AnnotatedType(Models.class));
        Schema<?> root = result.schema;
        assertThat(root.getProperties().get("crd").get$ref()).isEqualTo("#/components/schemas/CrdQuery");
        assertThat(root.getProperties().get("gpu").get$ref()).isEqualTo("#/components/schemas/GpuValidationQuery");
        assertThat(root.getProperties().get("search").get$ref()).isEqualTo("#/components/schemas/ResourceSearchQuery");
        Schema<?> crd = result.referencedSchemas.get("CrdQuery");
        Schema<?> gpu = result.referencedSchemas.get("GpuValidationQuery");
        Schema<?> search = result.referencedSchemas.get("ResourceSearchQuery");
        assertThat(crd.getProperties()).containsKeys("crdName", "continueToken").doesNotContainKey("groupKey");
        assertThat(gpu.getProperties()).containsKeys("groupKey", "id").doesNotContainKey("keyword");
        assertThat(search.getProperties()).containsKeys("keyword", "kind").doesNotContainKey("crdName");
    }

    @Test
    void keepsRouteRulesAndTheirNestedMatchesSeparate() {
        ResolvedSchema result = new ModelConverters().resolveAsResolvedSchema(new AnnotatedType(Models.class));
        Schema<?> http = result.referencedSchemas.get("HttpRouteRule");
        Schema<?> grpc = result.referencedSchemas.get("GrpcRouteRule");
        assertThat(http.getProperties().get("matches").getItems().get$ref())
                .isEqualTo("#/components/schemas/HttpRouteMatch");
        assertThat(grpc.getProperties().get("matches").getItems().get$ref())
                .isEqualTo("#/components/schemas/GrpcRouteMatch");
    }
}
