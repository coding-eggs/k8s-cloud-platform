package com.coding.common.models.k8s.dto;

import java.util.List;

/** 详情只读投影。设备的完整标识是 driver、pool 和 device 三元组。 */
public final class DraView {
    private DraView() {}

    /** 汇总设备切片及其读取状态。 */
    public record Slices(String state, List<Slice> items) {}
    /** 设备资源池中单个切片的观测信息。 */
    public record Slice(String name, String driver, String pool, long generation,
                        int received, int expected, List<Device> devices) {}
    /** 设备切片中的单个设备。 */
    public record Device(String name, String type, String product, String uuid, String memory, String state) {}

    /** 动态资源申请的展示信息。 */
    public record Claim(String name, String state, List<Request> requests, List<Allocation> devices) {}
    /** 申请中的设备请求。 */
    public record Request(String container, String resource, String request, String count) {}
    /** 设备请求的分配结果。 */
    public record Allocation(String request, String driver, String pool, String device) {}
}
