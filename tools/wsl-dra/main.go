// Single-card WSL2 smoke tests only. Kubernetes owns allocation; the host
// Toolkit owns the read-only CDI entry for the one visible NVIDIA GPU.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log"
	"os"
	"os/exec"
	"os/signal"
	"regexp"
	"strconv"
	"strings"
	"syscall"
	"time"

	r "k8s.io/api/resource/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	m "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/validation"
	"k8s.io/client-go/kubernetes"
	"k8s.io/client-go/tools/clientcmd"
	kp "k8s.io/dynamic-resource-allocation/kubeletplugin"
)

const driver = "wsl.gpu.ackcp.cloud"
const cdi = "nvidia.com/gpu=all"

type gpu struct {
	UUID, Product string
	Memory        int64
}

func (g gpu) id() string { return strings.ToLower(g.UUID) }

var uuidPattern = regexp.MustCompile("^GPU-[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}$")

func parseGPU(out string) (gpu, error) {
	line := strings.TrimSpace(out)
	parts := strings.Split(line, ",")
	if strings.ContainsAny(line, "\r\n") || len(parts) != 3 || !uuidPattern.MatchString(parts[0]) || strings.TrimSpace(parts[1]) == "" {
		return gpu{}, errors.New("need exactly one visible GPU with a UUID and product name")
	}
	mem, err := strconv.ParseInt(strings.TrimSpace(parts[2]), 10, 64)
	if err != nil || mem <= 0 || mem > 1<<30 {
		return gpu{}, errors.New("invalid GPU memory in MiB")
	}
	return gpu{parts[0], strings.TrimSpace(parts[1]), mem}, nil
}

func inspect() (gpu, error) {
	version, err := os.ReadFile("/proc/sys/kernel/osrelease")
	if err != nil || !strings.Contains(strings.ToLower(string(version)), "wsl2") {
		return gpu{}, errors.New("requires WSL2")
	}
	if info, err := os.Stat("/dev/dxg"); err != nil || info.Mode()&os.ModeCharDevice == 0 {
		return gpu{}, errors.New("missing /dev/dxg")
	}
	ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	list, err := exec.CommandContext(ctx, "nvidia-ctk", "cdi", "list").Output()
	if err != nil {
		return gpu{}, fmt.Errorf("CDI inspection: %w", err)
	}
	if !strings.Contains("\n"+string(list)+"\n", "\n"+cdi+"\n") {
		return gpu{}, fmt.Errorf("missing CDI device %s", cdi)
	}
	out, err := exec.CommandContext(ctx, "nvidia-smi", "--query-gpu=uuid,name,memory.total", "--format=csv,noheader,nounits").Output()
	if err != nil {
		return gpu{}, fmt.Errorf("query GPU: %w", err)
	}
	return parseGPU(string(out))
}

func (g gpu) slice(node string) *r.ResourceSlice {
	device := r.Device{
		Name: g.id(),
		Attributes: map[r.QualifiedName]r.DeviceAttribute{
			"productName": {StringValue: &g.Product},
			"uuid":        {StringValue: &g.UUID},
		},
		Capacity: map[r.QualifiedName]r.DeviceCapacity{
			"memory": {Value: *resource.NewQuantity(g.Memory<<20, resource.BinarySI)},
		},
	}
	return &r.ResourceSlice{
		TypeMeta:   m.TypeMeta{APIVersion: "resource.k8s.io/v1", Kind: "ResourceSlice"},
		ObjectMeta: m.ObjectMeta{Name: node + "." + driver},
		Spec: r.ResourceSliceSpec{
			Driver: driver, NodeName: &node,
			Pool:    r.ResourcePool{Name: node, Generation: 1, ResourceSliceCount: 1},
			Devices: []r.Device{device},
		},
	}
}

type plugin struct {
	node, ns string
	g        gpu
	probe    func() (gpu, error)
	cancel   context.CancelFunc
}

func (p *plugin) prepare(c *r.ResourceClaim) kp.PrepareResult {
	if c.Namespace != p.ns || c.UID == "" || c.DeletionTimestamp != nil || c.Status.Allocation == nil || len(c.Status.Allocation.Devices.Results) != 1 {
		return kp.PrepareResult{Err: errors.New("expected a single allocated GPU in the test namespace")}
	}
	a := c.Status.Allocation.Devices.Results[0]
	if a.Driver != driver || a.Pool != p.node || a.Device != p.g.id() || a.Request == "" ||
		(a.AdminAccess != nil && *a.AdminAccess) || a.ShareID != nil {
		return kp.PrepareResult{Err: errors.New("not an exclusive allocation for this WSL GPU")}
	}
	if now, err := p.probe(); err != nil || now != p.g {
		return kp.PrepareResult{Err: fmt.Errorf("device changed or CDI unavailable, refusing injection (probe error: %v)", err)}
	}
	log.Printf("prepared %s/%s -> %s", c.Namespace, c.Name, cdi)
	return kp.PrepareResult{Devices: []kp.Device{{Requests: []string{a.Request}, PoolName: a.Pool, DeviceName: a.Device, CDIDeviceIDs: []string{cdi}}}}
}

func (p *plugin) PrepareResourceClaims(_ context.Context, claims []*r.ResourceClaim) (map[types.UID]kp.PrepareResult, error) {
	out := make(map[types.UID]kp.PrepareResult)
	for _, c := range claims {
		out[c.UID] = p.prepare(c)
	}
	return out, nil
}

func (p *plugin) UnprepareResourceClaims(_ context.Context, claims []kp.NamespacedObject) (map[types.UID]error, error) {
	// Nothing to tear down. The shared host CDI spec must survive a claim.
	out := make(map[types.UID]error)
	for _, c := range claims {
		log.Printf("unprepared %s/%s", c.Namespace, c.Name)
		out[c.UID] = nil
	}
	return out, nil
}

func (p *plugin) HandleError(_ context.Context, err error, msg string) {
	log.Printf("%s: %v", msg, err)
	if !errors.Is(err, kp.ErrRecoverable) {
		p.cancel()
	}
}

func run() error {
	node := flag.String("node", "", "Kubernetes node name")
	namespace := flag.String("namespace", "", "only accept claims in this test namespace")
	cfg := flag.String("kubeconfig", "", "short-lived credential with namespace-scoped get on resourceclaims")
	render := flag.Bool("print-slice", false, "print the host's ResourceSlice and exit")
	flag.Parse()
	if len(validation.IsDNS1123Subdomain(*node+"."+driver)) != 0 || *node == "" {
		return errors.New("invalid node name")
	}
	g, err := inspect()
	if err != nil {
		return err
	}
	if *render {
		return json.NewEncoder(os.Stdout).Encode(g.slice(*node))
	}
	if *cfg == "" || len(validation.IsDNS1123Label(*namespace)) != 0 {
		return errors.New("set --namespace and --kubeconfig")
	}
	conf, err := clientcmd.BuildConfigFromFlags("", *cfg)
	if err != nil {
		return err
	}
	client, err := kubernetes.NewForConfig(conf)
	if err != nil {
		return err
	}
	ctx, cancel := signal.NotifyContext(context.Background(), syscall.SIGTERM, os.Interrupt)
	defer cancel()
	p := &plugin{node: *node, ns: *namespace, g: g, probe: inspect, cancel: cancel}
	h, err := kp.Start(ctx, p, kp.DriverName(driver), kp.NodeName(*node), kp.KubeClient(client), kp.NodeV1beta1(false))
	if err != nil {
		return err
	}
	defer h.Stop()
	for i := 0; i < 60; i++ {
		if status := h.RegistrationStatus(); status != nil {
			if !status.PluginRegistered {
				return fmt.Errorf("kubelet registration: %s", status.Error)
			}
			log.Printf("registered %s on %s for %s, %d MiB", driver, *node, g.Product, g.Memory)
			<-ctx.Done()
			return nil
		}
		select {
		case <-ctx.Done():
			return ctx.Err()
		case <-time.After(time.Second):
		}
	}
	return errors.New("kubelet registration timed out")
}

func main() {
	if err := run(); err != nil {
		log.Fatal(err)
	}
}
