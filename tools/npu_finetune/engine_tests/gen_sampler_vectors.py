#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
# Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

"""Writes test vectors for test_sampler.cpp: the Python reference sampler (sdxl_reference_pipeline.py) run with fixed
epsilons and fixed noise. Format (little endian): int32 steps, int32 n, int32 kind (0 = Karras, 1 = uniform, 2 = AYS), float32 sigmas[steps+1], float32 timesteps[steps],
float32 x0[n], then per step eps[n] and noise[n], then float32 x_final[n]."""
import os, struct, sys
import numpy as np
sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))
from sdxl_reference_pipeline import schedule, sde_step

class FixedNoise:                       # sde_step draws rng.standard_normal(shape)
    def __init__(self, arrs): self.arrs, self.k = arrs, 0
    def standard_normal(self, shape):
        a = self.arrs[self.k]; self.k += 1; return a.astype(np.float64)

steps, n = int(sys.argv[2]) if len(sys.argv) > 2 else 4, 1000
kind = sys.argv[3] if len(sys.argv) > 3 else "karras"
rs = np.random.RandomState(1)
sig, ts = schedule(steps, kind)
x = (rs.randn(n) * sig[0]).astype(np.float32)
eps = [rs.randn(n).astype(np.float32) for _ in range(steps)]
noise = [rs.randn(n).astype(np.float32) for _ in range(steps)]
x0, st, rng = x.copy(), [None, None], FixedNoise(noise)
for i in range(steps):
    x = sde_step(x, (x - sig[i] * eps[i]).astype(np.float32), i, sig, st, rng)
with open(sys.argv[1], "wb") as f:
    f.write(struct.pack("<iii", steps, n, {"karras": 0, "uniform": 1, "ays": 2}[kind]))
    for a in (sig.astype(np.float32), ts.astype(np.float32), x0):
        f.write(a.tobytes())
    for i in range(steps):
        f.write(eps[i].tobytes()); f.write(noise[i].tobytes())
    f.write(x.astype(np.float32).tobytes())
print("wrote", sys.argv[1], "steps", steps, kind)
