package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.ReleaseSpec;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.install.InstallSupport.asString;
import static com.coding.platformapi.components.install.InstallSupport.firstNonBlank;

/** 按本次表单、上次快照和配方默认值的顺序选择 Tekton 安装规格。 */
@Component("tekton")
public final class TektonInstallHandler implements ComponentInstallHandler {

    @Override
    public Prepared prepareInputs(InstallForm form) {
        if (!form.recipe().tektonProfile()) {
            return Prepared.NONE;
        }
        // 仅接受 lite、basic 和 all，空表单优先恢复上次的选择。
        String profile = resolveTektonProfile(form.request().getTektonProfile(),
                asString(form.history().platformInputs().get("tektonProfile")));
        return new TektonInstall(profile);
    }

    /**
     * 本次渲染和表单回填共用同一规格。
     *
     * @param profile 已通过配方允许列表校验的安装规格
     */
    private record TektonInstall(String profile) implements Prepared {

        @Override
        public List<ReleaseSpec> resolveValues(List<ReleaseSpec> releases, Map<String, String> variables) {
            // 只有第二次发布携带 TektonConfig，首遍仍只安装 Operator。
            variables.put("tekton.profile", profile);
            return InstallValues.resolve(releases, variables);
        }

        @Override
        public void writeSnapshot(Map<String, Object> platform) {
            platform.put("tektonProfile", profile);
        }
    }

    /** Tekton 安装规格优先取表单值，其次取历史快照，缺省时使用 all。 */
    private static String resolveTektonProfile(String requested, String previous) {
        String value = firstNonBlank(requested, previous, ComponentRecipeCatalog.DEFAULT_TEKTON_PROFILE);
        if (!ComponentRecipeCatalog.TEKTON_PROFILES.contains(value)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "不支持的 Tekton profile：" + value + "（可选 lite / basic / all）");
        }
        return value;
    }
}
