package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformApplicationReferenceMapper;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformApplicationReference;
import org.springframework.stereotype.Service;

import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 应用对平台对象（目前只有中间件实例）的引用守卫 —— 与 {@code NamespaceAccessGuard} 同形：
 * 一条安全规则只要一处实现。引用行由 {@link AppDependencyService} 在添加 / 移除依赖时维护；
 * 旧画布的「整体替换」入口随 /application/update 一起删除（它会清掉依赖写下的引用行）。
 */
@Service
public class ApplicationReferenceGuard {

    public static final String MIDDLEWARE_INSTANCE = "MIDDLEWARE_INSTANCE";

    private final PlatformApplicationReferenceMapper references;
    private final PlatformApplicationMapper applications;

    public ApplicationReferenceGuard(PlatformApplicationReferenceMapper references,
                                     PlatformApplicationMapper applications) {
        this.references = references;
        this.applications = applications;
    }

    /** 被应用引用时拒绝删除，并列出引用它的应用名（用户才知道去哪个应用移除依赖）。 */
    public void assertNotReferenced(String instanceId) {
        assertNotReferencedExcept(instanceId, null);
    }

    /** 同上，但不把 exceptAppId 自己的引用算进去（应用移除自己的依赖并删除实例时用）。 */
    public void assertNotReferencedExcept(String instanceId, String exceptAppId) {
        List<PlatformApplicationReference> refs = references.selectByRef(MIDDLEWARE_INSTANCE, instanceId)
                .stream().filter(r -> exceptAppId == null || !exceptAppId.equals(r.getAppId())).toList();
        if (refs.isEmpty()) {
            return;
        }
        String apps = refs.stream().map(r -> {
            PlatformApplication a = applications.selectById(r.getAppId());
            return a == null ? r.getAppId() : a.getName();
        }).distinct().collect(Collectors.joining("、"));
        throw new CloudPlatformException(EnumResponseType.ERROR,
                "该实例被应用 " + apps + " 使用，请先在应用里移除依赖");
    }

    /** 应用 id → 应用名（实例视图标注来源用）；查不到的 id 不出现在结果里。 */
    public Map<String, String> appNames(Collection<String> appIds) {
        Map<String, String> out = new HashMap<>();
        for (String id : appIds) {
            PlatformApplication a = id == null ? null : applications.selectById(id);
            if (a != null && a.getDeletedAt() == null) {
                out.put(id, a.getName());
            }
        }
        return out;
    }
}
