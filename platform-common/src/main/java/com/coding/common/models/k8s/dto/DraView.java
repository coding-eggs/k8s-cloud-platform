package com.coding.common.models.k8s.dto;

import java.util.List;

/** 详情只读投影。设备的完整标识是 driver、pool 和 device 三元组。 */
public final class DraView {
    private DraView() {}

    public record Slices(String state, List<Slice> items) {}
    public record Slice(String name, String driver, String pool, long generation,
                        int received, int expected, List<Device> devices) {}
    public record Device(String name, String type, String product, String uuid, String memory, String state) {}

    public record Claim(String name, String state, List<Request> requests, List<Allocation> devices) {}
    public record Request(String container, String resource, String request, String count) {}
    public record Allocation(String request, String driver, String pool, String device) {}
}
