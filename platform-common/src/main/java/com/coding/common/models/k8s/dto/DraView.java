package com.coding.common.models.k8s.dto;

import java.util.List;

/** 详情只读投影。设备的完整标识是 driver、pool 和 device 三元组。 */
public final class DraView {
    private DraView() {}

    /**
     * 汇总设备切片及其读取状态。
     *
     * @param state 切片读取状态
     * @param items 资源切片列表
     */
    public record Slices(String state, List<Slice> items) {}
    /**
     * 设备资源池中单个切片的观测信息。
     *
     * @param name 资源切片名称
     * @param driver 资源驱动名称
     * @param pool 资源池名称
     * @param generation 资源池代次
     * @param received 已收到的切片数
     * @param expected 声明的切片总数
     * @param devices 切片中的设备
     */
    public record Slice(String name, String driver, String pool, long generation,
                        int received, int expected, List<Device> devices) {}
    /**
     * 设备切片中的单个设备。
     *
     * @param name 设备名称
     * @param type 设备类型
     * @param product 设备型号
     * @param uuid 设备唯一标识
     * @param memory 设备内存信息
     * @param state 设备状态
     */
    public record Device(String name, String type, String product, String uuid, String memory, String state) {}

    /**
     * 动态资源申请的展示信息。
     *
     * @param name 资源申领名称
     * @param state 申领状态
     * @param requests 设备请求列表
     * @param devices 已分配的设备
     */
    public record Claim(String name, String state, List<Request> requests, List<Allocation> devices) {}
    /**
     * 申请中的设备请求。
     *
     * @param container 发起请求的容器
     * @param resource 请求的资源
     * @param request 请求名称
     * @param count 请求数量
     */
    public record Request(String container, String resource, String request, String count) {}
    /**
     * 设备请求的分配结果。
     *
     * @param request 对应的请求名称
     * @param driver 资源驱动名称
     * @param pool 资源池名称
     * @param device 分配的设备名称
     */
    public record Allocation(String request, String driver, String pool, String device) {}
}
