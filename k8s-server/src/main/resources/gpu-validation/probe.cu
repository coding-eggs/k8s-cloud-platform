#include <cuda_runtime.h>
#include <cstdio>

// Exit 40 identifies an environment/device problem. Exit 41 identifies failed computation.
static int check(cudaError_t status, const char *operation, int code) {
    if (status == cudaSuccess) return 0;
    std::fprintf(stderr, "%s: %s\n", operation, cudaGetErrorString(status));
    return code;
}
#define REQUIRE(call, code) do { int err = check((call), #call, code); if (err) return err; } while (0)

__global__ void transform(const int *input, int *output) {
    int i = threadIdx.x;
    output[i] = 3 * input[i] + 1;
}

int main() {
    int count = 0, runtime = 0;
    REQUIRE(cudaGetDeviceCount(&count), 40);
    if (count != 1) {
        std::fprintf(stderr, "Expected exactly one visible CUDA device, found %d\n", count);
        return 40;
    }
    cudaDeviceProp device{};
    REQUIRE(cudaSetDevice(0), 40);
    REQUIRE(cudaGetDeviceProperties(&device, 0), 40);
    REQUIRE(cudaRuntimeGetVersion(&runtime), 40);
    char uuid[41] = "GPU-";
    int next = 4;
    for (int i = 0; i < 16; ++i) {
        if (i == 4 || i == 6 || i == 8 || i == 10) uuid[next++] = '-';
        std::snprintf(uuid + next, sizeof(uuid) - next, "%02x", (unsigned char)device.uuid.bytes[i]);
        next += 2;
    }
    int values[256], output[256];
    for (int i = 0; i < 256; ++i) values[i] = i;
    int *src = nullptr, *dst = nullptr;
    REQUIRE(cudaMalloc(&src, sizeof(values)), 40);
    REQUIRE(cudaMalloc(&dst, sizeof(output)), 40);
    REQUIRE(cudaMemcpy(src, values, sizeof(values), cudaMemcpyHostToDevice), 41);
    REQUIRE(cudaMemset(dst, 0, sizeof(output)), 41);
    transform<<<1, 256>>>(src, dst);
    REQUIRE(cudaGetLastError(), 41);
    REQUIRE(cudaDeviceSynchronize(), 41);
    REQUIRE(cudaMemcpy(output, dst, sizeof(output), cudaMemcpyDeviceToHost), 41);
    int sum = 0;
    for (int i = 0; i < 256; ++i) {
        if (output[i] != 3 * i + 1) {
            std::fprintf(stderr, "Mismatch at %d: expected %d, received %d\n", i, 3 * i + 1, output[i]);
            return 41;
        }
        sum += output[i];
    }
    REQUIRE(cudaFree(src), 41);
    REQUIRE(cudaFree(dst), 41);
    std::printf("GPU-PROBE-V1\t%s\t%s\t%llu\t%d\t%d\n", uuid, device.name,
        (unsigned long long)(device.totalGlobalMem / 1048576), runtime, sum);
    return 0;
}
