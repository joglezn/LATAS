// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#pragma once

#include <algorithm>
#include <cmath>
#include <vector>

// DPM++ 2M SDE with Karras sigmas, for the SDXL (DreamShaper XL Turbo) path of the NPU engine: k-diffusion's
// sample_dpmpp_2m_sde (solver_type "midpoint", eta = s_noise = 1), the "DPM++ 2M SDE Karras" the CPU path of the
// app uses (stable-diffusion.cpp's dpm++2m_sde + karras). No QNN dependency: tools/npu_finetune/engine_tests checks
// it against the Python reference (sdxl_reference_pipeline.py) with the same noise.
//
// The model works in sigma space: scaled_linear betas 0.00085..0.012 over 1000 steps, sigma = sqrt((1 - a) / a);
// the UNet sees x / sqrt(sigma^2 + 1) and predicts epsilon, so the denoised image is x - sigma * epsilon.
namespace latas_npu {

struct SdeKarras {
    std::vector<float> sigmas;     // steps + 1 values, descending, ending at 0
    std::vector<float> timesteps;  // fractional model timestep of each step (0..999)
    // LCM / DMD2 consistency sampling (distilled few-step models, CFG 1): the denoised image x0 = x - sigma * eps, then fresh noise put back
    // up to the next sigma (x = x0 + sigma_next * noise); the last step returns x0. Use with evenly spaced timesteps (uniform = true).
    bool lcm = false;
    // SDXL-Lightning: deterministic Euler, x = x0 + sigma_next * eps (the last step returns x0). Evenly spaced timesteps, CFG 1.
    bool euler = false;

    struct State {
        std::vector<float> old;    // denoised image of the previous step (empty before the first)
        double h_last = 0.0;
    };

    // `uniform`: evenly spaced timesteps, linspace(999, 0, steps + 1) without the last one (stable-diffusion.cpp's sgm_uniform,
    // the "trailing" spacing few-step distilled models are run with) instead of Karras. With 4 steps Karras reaches sigma 0.03 by the
    // fourth step and the picture comes out with halos (docs/modelos.md, section 6).
    // `sigma_hi` (uniform only, > 0): start from this noise level instead of the top of the table, evenly spaced in timestep down to 0:
    // the schedule of a refine ("restart") pass that puts some noise back into a finished latent and denoises it again.
    // `ays`: Align Your Steps (NVIDIA) for SDXL: its published 10-step timesteps (999, 845, 730, 587, 443, 310, 193, 116, 53, 13), resampled
    // in log-sigma along the step index for any other step count (what ComfyUI does). Takes precedence over `uniform`.
    explicit SdeKarras(int steps, bool uniform = false, double sigma_hi = 0.0, bool ays = false) {
        const int train = 1000;
        std::vector<double> full(train);
        const double b0 = std::sqrt(0.00085), b1 = std::sqrt(0.012);
        double prod = 1.0;
        for (int i = 0; i < train; ++i) {
            const double b = b0 + (b1 - b0) * i / (train - 1);
            prod *= 1.0 - b * b;
            full[i] = std::sqrt((1.0 - prod) / prod);
        }
        if (ays) {
            static const double t10[10] = {999, 845, 730, 587, 443, 310, 193, 116, 53, 13};
            double ls[10];
            for (int k = 0; k < 10; ++k) {
                const int lo = std::min(train - 2, (int) std::floor(t10[k]));
                const double w = t10[k] - lo;
                ls[k] = (1.0 - w) * std::log(full[lo]) + w * std::log(full[lo + 1]);
            }
            for (int i = 0; i < steps; ++i) {
                const double pos = steps == 1 ? 0.0 : 9.0 * i / (steps - 1);
                const int k0 = std::min(8, (int) std::floor(pos));
                const double w = pos - k0, l = (1.0 - w) * ls[k0] + w * ls[k0 + 1];
                sigmas.push_back((float) std::exp(l));
                int hi = 0;
                while (hi < train - 2 && full[hi + 1] < std::exp(l)) ++hi;
                const double l0 = std::log(full[hi]), l1 = std::log(full[hi + 1]);
                timesteps.push_back((float) (hi + std::fmin(1.0, std::fmax(0.0, (l - l0) / (l1 - l0)))));
            }
            sigmas.push_back(0.0f);
            return;
        }
        if (uniform) {
            double t_top = 999.0;
            if (sigma_hi > 0.0) {   // timestep whose sigma is sigma_hi (log-linear inverse of the table)
                int hi = 0;
                while (hi < train - 2 && full[hi + 1] < sigma_hi) ++hi;
                const double l0 = std::log(full[hi]), l1 = std::log(full[hi + 1]);
                t_top = hi + std::fmin(1.0, std::fmax(0.0, (std::log(sigma_hi) - l0) / (l1 - l0)));
            }
            for (int i = 0; i < steps; ++i) {
                const double t = t_top * (steps - i) / steps;
                const int lo = std::min(train - 2, (int) std::floor(t));
                const double w = t - lo;
                sigmas.push_back((float) std::exp((1.0 - w) * std::log(full[lo]) + w * std::log(full[lo + 1])));
                timesteps.push_back((float) t);
            }
            sigmas.push_back(0.0f);
            return;
        }
        const double rho = 7.0;
        const double inv_min = std::pow(full[0], 1.0 / rho), inv_max = std::pow(full[train - 1], 1.0 / rho);
        for (int i = 0; i < steps; ++i) {
            const double ramp = steps == 1 ? 0.0 : (double) i / (steps - 1);
            const double sigma = std::pow(inv_max + ramp * (inv_min - inv_max), rho);
            sigmas.push_back((float) sigma);
            int hi = 0;
            while (hi < train - 2 && full[hi + 1] < sigma) ++hi;
            const double l0 = std::log(full[hi]), l1 = std::log(full[hi + 1]);
            const double w = std::fmin(1.0, std::fmax(0.0, (std::log(sigma) - l0) / (l1 - l0)));
            timesteps.push_back((float) (hi + w));
        }
        sigmas.push_back(0.0f);
    }

    float init_sigma() const { return sigmas[0]; }

    // One step. `x` is the sample at sigmas[i], `eps` the (guided) epsilon the UNet predicted for the scaled
    // input, `noise` n standard normal values (not read on the last step). Leaves x at sigmas[i + 1].
    void step(int i, const float * eps, float * x, State & st, const float * noise, size_t n) const {
        const double s0 = sigmas[i], s1 = sigmas[i + 1];
        std::vector<float> den(n);
        for (size_t j = 0; j < n; ++j) den[j] = (float) (x[j] - s0 * eps[j]);
        if (euler) {
            for (size_t j = 0; j < n; ++j) x[j] = s1 == 0.0 ? den[j] : (float) (den[j] + s1 * eps[j]);
            return;
        }
        if (lcm) {
            for (size_t j = 0; j < n; ++j) x[j] = s1 == 0.0 ? den[j] : (float) (den[j] + s1 * noise[j]);
            return;
        }
        if (s1 == 0.0) {
            for (size_t j = 0; j < n; ++j) x[j] = den[j];
        } else {
            const double h = -std::log(s1) + std::log(s0), eta_h = h;
            const double a = s1 / s0 * std::exp(-eta_h), b = -std::expm1(-h - eta_h);
            const double c = st.old.empty() ? 0.0 : 0.5 * b * (h / st.h_last);   // 0.5 * b * (1 / r), r = h_last / h
            const double ns = s1 * std::sqrt(-std::expm1(-2.0 * eta_h));
            for (size_t j = 0; j < n; ++j) {
                double v = a * x[j] + b * den[j];
                if (!st.old.empty()) v += c * (den[j] - st.old[j]);
                x[j] = (float) (v + noise[j] * ns);
            }
            st.h_last = h;
        }
        st.old = std::move(den);
    }
};

}  // namespace latas_npu
