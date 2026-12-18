package main

import (
	"context"
	"testing"

	r "k8s.io/api/resource/v1"
	m "k8s.io/apimachinery/pkg/apis/meta/v1"
	kp "k8s.io/dynamic-resource-allocation/kubeletplugin"
)

func TestSingleGPU(t *testing.T) {
	line := "GPU-12345678-1234-abcd-1234-123456789012, NVIDIA GeForce RTX 5090 D, 32607"
	g, err := parseGPU(line + "\n")
	if err != nil || g.Product != "NVIDIA GeForce RTX 5090 D" || g.Memory != 32607 {
		t.Fatal(g, err)
	}
	for _, bad := range []string{"", line + "\n" + line, "invalid, gpu, 2", "GPU-12345678-1234-abcd-1234-123456789012, gpu, 0"} {
		if _, err := parseGPU(bad); err == nil {
			t.Fatal("accepted", bad)
		}
	}
	s := g.slice("node1")
	if s.Spec.Driver != driver || *s.Spec.NodeName != "node1" || len(s.Spec.Devices) != 1 || s.Spec.Devices[0].Name != g.id() || *s.Spec.Devices[0].Attributes["productName"].StringValue != g.Product {
		t.Fatal(s)
	}
}

func TestPrepare(t *testing.T) {
	g := gpu{"GPU-12345678-1234-abcd-1234-123456789012", "GPU", 100}
	p := plugin{node: "node1", ns: "test", g: g, probe: func() (gpu, error) { return g, nil }}
	good := r.DeviceRequestAllocationResult{Request: "gpu", Driver: driver, Pool: p.node, Device: g.id()}
	claim := &r.ResourceClaim{
		ObjectMeta: m.ObjectMeta{Namespace: p.ns, Name: "test-claim", UID: "a"},
		Status: r.ResourceClaimStatus{Allocation: &r.AllocationResult{
			Devices: r.DeviceAllocationResult{Results: []r.DeviceRequestAllocationResult{good}},
		}},
	}
	ctx := context.Background()
	for i := 0; i < 2; i++ {
		out, err := p.PrepareResourceClaims(ctx, []*r.ResourceClaim{claim})
		if err != nil || out["a"].Err != nil || len(out["a"].Devices) != 1 || out["a"].Devices[0].CDIDeviceIDs[0] != "nvidia.com/gpu=all" {
			t.Fatal(out, err)
		}
	}
	for _, mutate := range []func(*r.ResourceClaim){
		func(c *r.ResourceClaim) { admin := true; c.Status.Allocation.Devices.Results[0].AdminAccess = &admin },
		func(c *r.ResourceClaim) { c.Status.Allocation.Devices.Results[0].Request = "" },
		func(c *r.ResourceClaim) { c.Namespace = "wrong" },
		func(c *r.ResourceClaim) { c.Status.Allocation = nil },
		func(c *r.ResourceClaim) { c.Status.Allocation.Devices.Results[0].Device = "bad" },
		func(c *r.ResourceClaim) { c.Status.Allocation.Devices.Results[0].Pool = "node2" },
		func(c *r.ResourceClaim) { c.Status.Allocation.Devices.Results[0].Driver = "nvidia.com" },
		func(c *r.ResourceClaim) {
			c.Status.Allocation.Devices.Results = append(c.Status.Allocation.Devices.Results, good)
		},
	} {
		bad := claim.DeepCopy()
		mutate(bad)
		out, _ := p.PrepareResourceClaims(ctx, []*r.ResourceClaim{bad})
		if out["a"].Err == nil || len(out["a"].Devices) > 0 {
			t.Fatal("accepted invalid allocation", out)
		}
	}
	p.probe = func() (gpu, error) { return gpu{}, nil }
	out, _ := p.PrepareResourceClaims(ctx, []*r.ResourceClaim{claim})
	if out["a"].Err == nil {
		t.Fatal("changed device")
	}
	for i := 0; i < 2; i++ {
		done, err := p.UnprepareResourceClaims(ctx, []kp.NamespacedObject{{UID: "a"}})
		if v, ok := done["a"]; !ok || v != nil || err != nil {
			t.Fatal(done, err)
		}
	}
}
