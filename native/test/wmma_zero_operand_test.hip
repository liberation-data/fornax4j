// Whether one RDNA3/4 WMMA instruction's result depends on the values of B that it multiplies by exact zeros in A, as
// attention multiplies a masked KV cell's V by a weight of zero (#875, patch 0031). D = A * B (16x16 f16 each), with f32
// and with f16 accumulators; A is nonzero for k < KV and exactly zero after. Each trial runs it twice, B's rows past KV
// zero and then random, the rest the same: in exact arithmetic the two results are equal.
#include <hip/hip_runtime.h>
#include <cstdio>
#include <cmath>
#include <random>

typedef _Float16 half16 __attribute__((ext_vector_type(16)));
typedef float float8 __attribute__((ext_vector_type(8)));

__global__ void wmma_f32(const _Float16 * A, const _Float16 * B, float * D) {
    const int lane = threadIdx.x;                 // wave32: lanes 0-15 and 16-31 hold the same A/B rows/cols
    half16 a, b;
    for (int k = 0; k < 16; k++) { a[k] = A[(lane % 16) * 16 + k]; b[k] = B[k * 16 + (lane % 16)]; }
    float8 c = {};
    c = __builtin_amdgcn_wmma_f32_16x16x16_f16_w32(a, b, c);
    for (int i = 0; i < 8; i++) D[(2 * i + lane / 16) * 16 + (lane % 16)] = c[i];
}

__global__ void wmma_f16(const _Float16 * A, const _Float16 * B, float * D) {
    const int lane = threadIdx.x;
    half16 a, b;
    for (int k = 0; k < 16; k++) { a[k] = A[(lane % 16) * 16 + k]; b[k] = B[k * 16 + (lane % 16)]; }
    half16 c = {};
    c = __builtin_amdgcn_wmma_f16_16x16x16_f16_w32(a, b, c, false);
    for (int i = 0; i < 8; i++) D[(2 * i + lane / 16) * 16 + (lane % 16)] = (float) c[2 * i];
}

int main() {
    const int KV = 9;   // valid k: 0..8; zero weight for 9..15
    std::mt19937 rng(850); std::normal_distribution<float> nd(0.f, 1.f);
    _Float16 hA[256], hB0[256], hB1[256];
    for (int r = 0; r < 16; r++) for (int k = 0; k < 16; k++) {
        float w = std::exp(nd(rng) * 3.f) * 1e-3f;
        hA[r * 16 + k] = (_Float16) (k < KV ? w : 0.f);
    }
    int diffs32 = 0, diffs16 = 0, trials = 2000; double mx32 = 0, mx16 = 0;
    _Float16 *dA, *dB; float * dD; hipMalloc(&dA, 512); hipMalloc(&dB, 512); hipMalloc(&dD, 1024);
    hipMemcpy(dA, hA, 512, hipMemcpyHostToDevice);
    float D0[256], D1[256];
    for (int t = 0; t < trials; t++) {
        for (int k = 0; k < 16; k++) for (int c = 0; c < 16; c++) {
            float v = nd(rng) * 0.2f; hB0[k * 16 + c] = (_Float16) (k < KV ? v : 0.f);
            hB1[k * 16 + c] = (_Float16) (k < KV ? v : nd(rng) * 0.5f);
        }
        for (int mode = 0; mode < 2; mode++) {
            hipMemcpy(dB, hB0, 512, hipMemcpyHostToDevice);
            if (mode == 0) wmma_f32<<<1, 32>>>(dA, dB, dD); else wmma_f16<<<1, 32>>>(dA, dB, dD);
            hipMemcpy(D0, dD, 1024, hipMemcpyDeviceToHost);
            hipMemcpy(dB, hB1, 512, hipMemcpyHostToDevice);
            if (mode == 0) wmma_f32<<<1, 32>>>(dA, dB, dD); else wmma_f16<<<1, 32>>>(dA, dB, dD);
            hipMemcpy(D1, dD, 1024, hipMemcpyDeviceToHost);
            for (int i = 0; i < 256; i++) {
                double d = std::fabs((double) D0[i] - D1[i]);
                if (d > 0) { if (mode == 0) { diffs32++; mx32 = std::max(mx32, d); } else { diffs16++; mx16 = std::max(mx16, d); } }
            }
        }
    }
    printf("v_wmma_f32_16x16x16_f16: %d of %d outputs changed (max %.3g)\n", diffs32, trials * 256, mx32);
    printf("v_wmma_f16_16x16x16_f16: %d of %d outputs changed (max %.3g)\n", diffs16, trials * 256, mx16);
    return 0;
}
