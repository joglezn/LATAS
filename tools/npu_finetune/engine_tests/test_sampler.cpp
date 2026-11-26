// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

// Host test of app/src/main/cpp/sd_subproject/npu_sampler.h against the Python reference.
//   python3 gen_sampler_vectors.py /tmp/sampler.bin 4 && g++ -O2 -std=c++17 -I../../../app/src/main/cpp/sd_subproject \
//       test_sampler.cpp -o /tmp/test_sampler && /tmp/test_sampler /tmp/sampler.bin
#include <cmath>
#include <cstdio>
#include <vector>

#include "npu_sampler.h"

int main(int argc, char ** argv) {
    FILE * f = fopen(argv[1], "rb");
    if (!f) { printf("no vectors file\n"); return 2; }
    int steps, n, uniform;
    if (fread(&steps, 4, 1, f) != 1 || fread(&n, 4, 1, f) != 1 || fread(&uniform, 4, 1, f) != 1) return 2;
    std::vector<float> sig(steps + 1), ts(steps), x(n), x_ref(n);
    bool ok = fread(sig.data(), 4, steps + 1, f) == (size_t) steps + 1 && fread(ts.data(), 4, steps, f) == (size_t) steps &&
              fread(x.data(), 4, n, f) == (size_t) n;
    std::vector<std::vector<float>> eps(steps, std::vector<float>(n)), noise(steps, std::vector<float>(n));
    for (int i = 0; ok && i < steps; ++i) {
        ok = fread(eps[i].data(), 4, n, f) == (size_t) n && fread(noise[i].data(), 4, n, f) == (size_t) n;
    }
    ok = ok && fread(x_ref.data(), 4, n, f) == (size_t) n;
    if (!ok) { printf("short file\n"); return 2; }

    latas_npu::SdeKarras s(steps, uniform == 1, 0.0, uniform == 2);
    double d_sig = 0, d_ts = 0, d_x = 0;
    for (int i = 0; i <= steps; ++i) d_sig = std::fmax(d_sig, std::fabs(s.sigmas[i] - sig[i]) / (1e-6 + sig[i]));
    for (int i = 0; i < steps; ++i) d_ts = std::fmax(d_ts, std::fabs(s.timesteps[i] - ts[i]));
    latas_npu::SdeKarras::State st;
    for (int i = 0; i < steps; ++i) s.step(i, eps[i].data(), x.data(), st, noise[i].data(), n);
    for (int j = 0; j < n; ++j) d_x = std::fmax(d_x, std::fabs(x[j] - x_ref[j]));
    printf("steps %d %s: max rel sigma diff %.2e, max timestep diff %.2e, max |x - x_ref| %.2e\n", steps, uniform == 2 ? "ays" : uniform ? "uniform" : "karras", d_sig, d_ts, d_x);
    const bool pass = d_sig < 1e-5 && d_ts < 1e-3 && d_x < 1e-4;
    printf(pass ? "PASS\n" : "FAIL\n");
    return pass ? 0 : 1;
}
