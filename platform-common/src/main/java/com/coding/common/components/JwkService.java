package com.coding.common.components;

import com.coding.data.mapper.auth.Oauth2JwkMapper;
import com.coding.data.models.auth.Oauth2Jwk;
import com.nimbusds.jose.jwk.JWK;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 加载数据库中的密钥记录并转换为 JWK。 */
@RequiredArgsConstructor
@Slf4j
@Service
public class JwkService {
    // 仅允许记录启动初始化和管理端生成的主键，避免将任意数据库文本写入日志。
    private static final Pattern RECORD_ID = Pattern.compile("bootstrap-(?:signing|encryption)|[0-9a-f]{1,16}");

    private final Oauth2JwkMapper oauth2JwkMapper;

    /**
     * 从数据库加载已启用且在有效期内的密钥，跳过无法解析的记录。
     *
     * @return 按查询顺序保留的有效 JWK 列表
     */
    public List<JWK> loadAllJwkFromDb() {
        List<Oauth2Jwk> entities = oauth2JwkMapper.selectAll();

        return entities.stream()
                .map(this::convertToJWK)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    /** 单条记录解析失败时记录脱敏堆栈并返回空值，不影响后续密钥的加载。 */
    private JWK convertToJWK(Oauth2Jwk entity) {
        try {
            return JWK.parse(entity.getJwkJson());
        } catch (Exception e) {
            String id = entity.getId();
            String recordId = id != null && RECORD_ID.matcher(id).matches() ? id : "未知";
            // 原始异常的消息、原因链和被抑制异常均可能含密钥材料，只复制异常类型和栈帧。
            Exception sanitized = new Exception(e.getClass().getName());
            sanitized.setStackTrace(e.getStackTrace());
            log.error("解析 JWK 失败，记录 ID={}", recordId, sanitized);
            return null;
        }
    }
}
