package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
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
    @Schema(description = "动态资源切片的读取状态与切片列表")
    public record Slices(
            @Schema(description = "切片读取状态") String state,
            @Schema(description = "资源切片列表") List<Slice> items) {}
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
    @Schema(description = "设备资源池中单个资源切片的代次与设备明细")
    public record Slice(
            @Schema(description = "资源切片名称") String name,
            @Schema(description = "资源驱动名称") String driver,
            @Schema(description = "资源池名称") String pool,
            @Schema(description = "资源池代次") long generation,
            @Schema(description = "已收到的切片数") int received,
            @Schema(description = "声明的切片总数") int expected,
            @Schema(description = "切片中的设备") List<Device> devices) {}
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
    @Schema(description = "动态资源切片中的设备信息")
    public record Device(
            @Schema(description = "设备名称") String name,
            @Schema(description = "设备类型") String type,
            @Schema(description = "设备型号") String product,
            @Schema(description = "设备唯一标识") String uuid,
            @Schema(description = "设备内存信息") String memory,
            @Schema(description = "设备状态") String state) {}

    /**
     * 动态资源申请的展示信息。
     *
     * @param name 资源申领名称
     * @param state 申领状态
     * @param requests 设备请求列表
     * @param devices 已分配的设备
     */
    @Schema(description = "动态资源申领的状态、请求与已分配设备")
    public record Claim(
            @Schema(description = "资源申领名称") String name,
            @Schema(description = "申领状态") String state,
            @Schema(description = "设备请求列表") List<Request> requests,
            @Schema(description = "已分配的设备") List<Allocation> devices) {}
    /**
     * 申请中的设备请求。
     *
     * @param container 发起请求的容器
     * @param resource 请求的资源
     * @param request 请求名称
     * @param count 请求数量
     */
    @Schema(name = "DraDeviceRequest", description = "动态资源申领中的单项设备请求")
    public record Request(
            @Schema(description = "发起请求的容器") String container,
            @Schema(description = "请求的资源") String resource,
            @Schema(description = "请求名称") String request,
            @Schema(description = "请求数量") String count) {}
    /**
     * 设备请求的分配结果。
     *
     * @param request 对应的请求名称
     * @param driver 资源驱动名称
     * @param pool 资源池名称
     * @param device 分配的设备名称
     */
    @Schema(description = "动态资源请求分配到的驱动、资源池与设备")
    public record Allocation(
            @Schema(description = "对应的请求名称") String request,
            @Schema(description = "资源驱动名称") String driver,
            @Schema(description = "资源池名称") String pool,
            @Schema(description = "分配的设备名称") String device) {}
}
