package com.coding.common.models.pipeline;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.regex.Pattern;

/** 只为默认命令和显式引用变量的 Java 节点开放对应参数。 */
public final class MavenBuildParameters {
    private static final Pattern PROFILES = Pattern.compile("[\\w][\\w.-]*(,[\\w][\\w.-]*)*");

    private MavenBuildParameters() { }

    /** 判断是否允许指定 Maven Profile。 */
    public static boolean allowsProfile(String command) {
        return command.isBlank() || command.contains("${MAVEN_PROFILE}");
    }

    /** 判断是否允许配置跳过测试。 */
    public static boolean allowsSkipTests(String command) {
        return command.isBlank() || command.contains("${SKIP_TESTS}");
    }

    /** 校验构建使用的 Profile 参数。 */
    public static void validateProfile(String profile) {
        if (profile == null || profile.length() > 128 || !PROFILES.matcher(profile).matches()) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID,
                    "Maven Profile 必须以字母、数字或下划线开头，可含点和短横线，多个用英文逗号分隔，总长不超过 128");
        }
    }
}
