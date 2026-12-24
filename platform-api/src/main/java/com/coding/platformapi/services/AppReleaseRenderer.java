package com.coding.platformapi.services;

import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformApplication;

/** 把一次发布的快照翻译成渲染请求。快照格式归实现方，执行器不解析。 */
public interface AppReleaseRenderer {

    /**
     * 根据应用和发布记录构建渲染请求。
     *
     * @param app 应用记录
     * @param release 应用发布记录
     * @return 渲染请求
     */
    AppRenderRequestDTO build(PlatformApplication app, PlatformAppRelease release);
}
