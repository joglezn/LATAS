// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include "npu_engine.h"

#include <android/log.h>

#define LOG_TAG "LATAS_NPU"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#if !defined(LATAS_HAS_QNN)

namespace latas_npu {
bool compiled_in() { return false; }
std::string upscale_image(const std::string &, const std::string &, std::vector<uint8_t> &, int &, int &, int) {
    return "esta compilación no incluye el soporte de NPU";
}
Image generate(const std::string &, const std::string &, const std::string &, const std::string &,
               int, float, uint64_t, int, const std::string &, int, int, int, const std::string &,
               const std::vector<uint8_t> &, float) {
    Image img;
    img.error = "esta compilación no incluye el soporte de NPU (falta el SDK QAIRT al compilar)";
    return img;
}
}  // namespace latas_npu

#else  // LATAS_HAS_QNN

#include "progress.h"

#include <dlfcn.h>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdarg>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <random>

#include "HTP/QnnHtpDevice.h"
#include "HTP/QnnHtpPerfInfrastructure.h"
#include "QnnInterface.h"
#include "System/QnnSystemInterface.h"
#include "tokenizers/clip_tokenizer.h"

namespace latas_npu {

bool compiled_in() { return true; }

namespace {

double now_ms() {
    using namespace std::chrono;
    return duration<double, std::milli>(steady_clock::now().time_since_epoch()).count();
}

void qnn_log(const char * fmt, QnnLog_Level_t level, uint64_t /*timestamp*/, va_list args) {
    char buf[1024];
    vsnprintf(buf, sizeof(buf), fmt, args);
    const int prio = level == QNN_LOG_LEVEL_ERROR ? ANDROID_LOG_ERROR
                   : level == QNN_LOG_LEVEL_WARN  ? ANDROID_LOG_WARN
                                                  : ANDROID_LOG_DEBUG;
    __android_log_print(prio, LOG_TAG, "qnn: %s", buf);
}

// Qnn_TensorV1_t and Qnn_TensorV2_t start with the same members, so the common part
// of either version can be read and written through v1.
Qnn_TensorV1_t & base(Qnn_Tensor_t & t) { return t.v1; }
const Qnn_TensorV1_t & base(const Qnn_Tensor_t & t) { return t.v1; }

size_t type_size(Qnn_DataType_t t) {
    switch (t) {
        case QNN_DATATYPE_UFIXED_POINT_8: case QNN_DATATYPE_UINT_8: case QNN_DATATYPE_INT_8:
        case QNN_DATATYPE_SFIXED_POINT_8: case QNN_DATATYPE_BOOL_8:
            return 1;
        case QNN_DATATYPE_UFIXED_POINT_16: case QNN_DATATYPE_SFIXED_POINT_16: case QNN_DATATYPE_UINT_16:
        case QNN_DATATYPE_INT_16: case QNN_DATATYPE_FLOAT_16:
            return 2;
        case QNN_DATATYPE_INT_32: case QNN_DATATYPE_UINT_32: case QNN_DATATYPE_FLOAT_32:
        case QNN_DATATYPE_UFIXED_POINT_32: case QNN_DATATYPE_SFIXED_POINT_32:
            return 4;
        default:
            return 0;
    }
}

// One graph input or output, copied out of the binary info (which is freed after loading).
struct TensorSpec {
    Qnn_Tensor_t desc{};
    std::string name;
    std::vector<uint32_t> dims;
    size_t elements = 1;
    size_t bytes = 0;
    float scale = 1.0f;
    int32_t offset = 0;
    bool quantized = false;

    void init(const Qnn_Tensor_t & src) {
        desc = src;
        const Qnn_TensorV1_t & b = base(src);
        name = b.name ? b.name : "";
        dims.assign(b.dimensions, b.dimensions + b.rank);
        elements = 1;
        for (uint32_t d : dims) elements *= d;
        bytes = elements * type_size(b.dataType);
        if (b.quantizeParams.encodingDefinition == QNN_DEFINITION_DEFINED &&
            b.quantizeParams.quantizationEncoding == QNN_QUANTIZATION_ENCODING_SCALE_OFFSET) {
            quantized = true;
            scale = b.quantizeParams.scaleOffsetEncoding.scale;
            offset = b.quantizeParams.scaleOffsetEncoding.offset;
        }
        // Point the copy at our own storage; the buffer is attached per execution.
        Qnn_TensorV1_t & d = base(desc);
        d.name = name.c_str();
        d.dimensions = dims.data();
        d.memType = QNN_TENSORMEMTYPE_RAW;
        d.clientBuf = {nullptr, 0};
    }

    std::string describe() const {
        std::string s = name + " [";
        for (size_t i = 0; i < dims.size(); ++i) s += (i ? "," : "") + std::to_string(dims[i]);
        char q[96];
        snprintf(q, sizeof(q), "] type=0x%x scale=%g offset=%d", (unsigned) base(desc).dataType, scale, offset);
        return s + q;
    }

    // real = scale * (q + offset)
    void quantize(const float * x, uint16_t * q) const {
        for (size_t i = 0; i < elements; ++i) {
            const float v = std::round(x[i] / scale) - (float) offset;
            q[i] = (uint16_t) std::min(65535.0f, std::max(0.0f, v));
        }
    }
    void dequantize(const uint16_t * q, float * x) const {
        for (size_t i = 0; i < elements; ++i) x[i] = scale * ((float) q[i] + (float) offset);
    }
};

class Runtime;

class Graph {
public:
    std::string file;
    std::string graph_name;
    Qnn_ContextHandle_t context = nullptr;
    Qnn_GraphHandle_t handle = nullptr;
    std::vector<std::unique_ptr<TensorSpec>> inputs;
    std::vector<std::unique_ptr<TensorSpec>> outputs;

    // Input whose shape matches; names differ between exports, shapes do not.
    const TensorSpec * input_with_shape(const std::vector<uint32_t> & dims) const {
        for (const auto & t : inputs) if (t->dims == dims) return t.get();
        return nullptr;
    }
};

class Runtime {
public:
    ~Runtime() { release(); }

    std::string init(const std::string & lib_dir) {
        // The NPU side (…Skel.so) is loaded by the DSP from ADSP_LIBRARY_PATH.
        const std::string adsp = lib_dir + ";/vendor/dsp/cdsp;/vendor/lib/rfsa/adsp;/system/lib/rfsa/adsp;/dsp";
        setenv("ADSP_LIBRARY_PATH", adsp.c_str(), 1);

        htp_lib_ = dlopen((lib_dir + "/libQnnHtp.so").c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!htp_lib_) htp_lib_ = dlopen("libQnnHtp.so", RTLD_NOW | RTLD_LOCAL);
        if (!htp_lib_) return std::string("no se pudo cargar libQnnHtp.so: ") + dlerror();
        sys_lib_ = dlopen((lib_dir + "/libQnnSystem.so").c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!sys_lib_) sys_lib_ = dlopen("libQnnSystem.so", RTLD_NOW | RTLD_LOCAL);
        if (!sys_lib_) return std::string("no se pudo cargar libQnnSystem.so: ") + dlerror();

        using GetProviders = Qnn_ErrorHandle_t (*)(const QnnInterface_t ***, uint32_t *);
        auto get_providers = (GetProviders) dlsym(htp_lib_, "QnnInterface_getProviders");
        const QnnInterface_t ** providers = nullptr;
        uint32_t n = 0;
        if (!get_providers || get_providers(&providers, &n) != QNN_SUCCESS || n == 0) {
            return "libQnnHtp.so no expone ningún proveedor QNN";
        }
        for (uint32_t i = 0; i < n; ++i) {
            if (providers[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR) {
                qnn_ = providers[i]->QNN_INTERFACE_VER_NAME;
                have_qnn_ = true;
                break;
            }
        }
        if (!have_qnn_) return "versión de la API QNN incompatible";

        using GetSysProviders = Qnn_ErrorHandle_t (*)(const QnnSystemInterface_t ***, uint32_t *);
        auto get_sys = (GetSysProviders) dlsym(sys_lib_, "QnnSystemInterface_getProviders");
        const QnnSystemInterface_t ** sys_providers = nullptr;
        n = 0;
        if (!get_sys || get_sys(&sys_providers, &n) != QNN_SUCCESS || n == 0) {
            return "libQnnSystem.so no expone ningún proveedor";
        }
        for (uint32_t i = 0; i < n; ++i) {
            if (sys_providers[i]->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR) {
                sys_ = sys_providers[i]->QNN_SYSTEM_INTERFACE_VER_NAME;
                have_sys_ = true;
                break;
            }
        }
        if (!have_sys_) return "versión de la API QNN System incompatible";

        if (qnn_.logCreate) qnn_.logCreate(qnn_log, QNN_LOG_LEVEL_WARN, &log_);
        if (qnn_.backendCreate(log_, nullptr, &backend_) != QNN_SUCCESS) {
            return "no se pudo crear el backend HTP (¿NPU no compatible?)";
        }
        if (qnn_.deviceCreate && qnn_.deviceCreate(log_, nullptr, &device_) != QNN_SUCCESS) {
            LOGW("deviceCreate failed; continuing without a device handle");
            device_ = nullptr;
        }
        set_burst();
        return "";
    }

    std::string load(const std::string & path, Graph & g) {
        g.file = path;
        const int fd = open(path.c_str(), O_RDONLY);
        if (fd < 0) return "no existe " + path;
        struct stat st {};
        fstat(fd, &st);
        const size_t size = (size_t) st.st_size;
        // Private writable mapping: the parser takes a non-const pointer.
        void * buf = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        close(fd);
        if (buf == MAP_FAILED) return "no se pudo leer " + path;

        std::string err = read_info(buf, size, g);
        if (err.empty() &&
            qnn_.contextCreateFromBinary(backend_, device_, nullptr, buf, size, &g.context, nullptr) != QNN_SUCCESS) {
            err = "el NPU rechazó " + path + " (¿modelo para otro chip o versión de QNN?)";
        }
        munmap(buf, size);
        if (!err.empty()) return err;
        if (qnn_.graphRetrieve(g.context, g.graph_name.c_str(), &g.handle) != QNN_SUCCESS) {
            return "no se encontró el grafo " + g.graph_name + " en " + path;
        }
        return "";
    }

    std::string execute(Graph & g, const std::vector<void *> & in, const std::vector<void *> & out) {
        std::vector<Qnn_Tensor_t> ins, outs;
        for (size_t i = 0; i < g.inputs.size(); ++i) {
            Qnn_Tensor_t t = g.inputs[i]->desc;
            base(t).clientBuf = {in[i], (uint32_t) g.inputs[i]->bytes};
            ins.push_back(t);
        }
        for (size_t i = 0; i < g.outputs.size(); ++i) {
            Qnn_Tensor_t t = g.outputs[i]->desc;
            base(t).clientBuf = {out[i], (uint32_t) g.outputs[i]->bytes};
            outs.push_back(t);
        }
        const Qnn_ErrorHandle_t rc = qnn_.graphExecute(g.handle, ins.data(), (uint32_t) ins.size(),
                                                       outs.data(), (uint32_t) outs.size(), nullptr, nullptr);
        if (rc != QNN_SUCCESS) return "fallo al ejecutar " + g.graph_name + " (código " + std::to_string((unsigned long) rc) + ")";
        return "";
    }

    void free_graph(Graph & g) {
        if (g.context) qnn_.contextFree(g.context, nullptr);
        g.context = nullptr;
        g.handle = nullptr;
    }

private:
    void * htp_lib_ = nullptr;
    void * sys_lib_ = nullptr;
    QNN_INTERFACE_VER_TYPE qnn_{};
    QNN_SYSTEM_INTERFACE_VER_TYPE sys_{};
    bool have_qnn_ = false;
    bool have_sys_ = false;
    Qnn_LogHandle_t log_ = nullptr;
    Qnn_BackendHandle_t backend_ = nullptr;
    Qnn_DeviceHandle_t device_ = nullptr;
    QnnHtpDevice_PerfInfrastructure_t perf_{};
    uint32_t power_id_ = 0;
    bool have_power_ = false;

    std::string read_info(void * buf, size_t size, Graph & g) {
        QnnSystemContext_Handle_t sys_ctx = nullptr;
        if (sys_.systemContextCreate(&sys_ctx) != QNN_SUCCESS) return "systemContextCreate falló";
        const QnnSystemContext_BinaryInfo_t * info = nullptr;
        Qnn_ContextBinarySize_t info_size = 0;
        std::string err;
        if (sys_.systemContextGetBinaryInfo(sys_ctx, buf, size, &info, &info_size) != QNN_SUCCESS || !info) {
            err = "no se pudo leer la cabecera de " + g.file;
        } else {
            uint32_t n_graphs = 0;
            const QnnSystemContext_GraphInfo_t * graphs = nullptr;
            switch (info->version) {
                case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_1:
                    n_graphs = info->contextBinaryInfoV1.numGraphs; graphs = info->contextBinaryInfoV1.graphs; break;
                case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_2:
                    n_graphs = info->contextBinaryInfoV2.numGraphs; graphs = info->contextBinaryInfoV2.graphs; break;
                case QNN_SYSTEM_CONTEXT_BINARY_INFO_VERSION_3:
                    n_graphs = info->contextBinaryInfoV3.numGraphs; graphs = info->contextBinaryInfoV3.graphs; break;
                default: break;
            }
            if (n_graphs < 1 || !graphs) {
                err = "el archivo no contiene ningún grafo: " + g.file;
            } else {
                const char * name = nullptr;
                const Qnn_Tensor_t * in = nullptr; uint32_t n_in = 0;
                const Qnn_Tensor_t * out = nullptr; uint32_t n_out = 0;
                const QnnSystemContext_GraphInfo_t & gi = graphs[0];
#define LATAS_GRAPH_FIELDS(V) name = gi.V.graphName; in = gi.V.graphInputs; n_in = gi.V.numGraphInputs; \
                              out = gi.V.graphOutputs; n_out = gi.V.numGraphOutputs
                switch (gi.version) {
                    case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_1: LATAS_GRAPH_FIELDS(graphInfoV1); break;
                    case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_2: LATAS_GRAPH_FIELDS(graphInfoV2); break;
                    case QNN_SYSTEM_CONTEXT_GRAPH_INFO_VERSION_3: LATAS_GRAPH_FIELDS(graphInfoV3); break;
                    default: break;
                }
#undef LATAS_GRAPH_FIELDS
                if (!name) {
                    err = "versión de grafo desconocida en " + g.file;
                } else {
                    g.graph_name = name;
                    for (uint32_t i = 0; i < n_in; ++i) {
                        g.inputs.emplace_back(new TensorSpec());
                        g.inputs.back()->init(in[i]);
                    }
                    for (uint32_t i = 0; i < n_out; ++i) {
                        g.outputs.emplace_back(new TensorSpec());
                        g.outputs.back()->init(out[i]);
                    }
                    LOGI("%s: graph '%s'", g.file.c_str(), name);
                    for (const auto & t : g.inputs) LOGI("  in  %s", t->describe().c_str());
                    for (const auto & t : g.outputs) LOGI("  out %s", t->describe().c_str());
                }
            }
        }
        sys_.systemContextFree(sys_ctx);
        return err;
    }

    // Run the NPU at its highest clocks while generating (DCVS off, no sleep).
    void set_burst() {
        if (!device_ || !qnn_.deviceGetInfrastructure) return;
        QnnDevice_Infrastructure_t infra = nullptr;
        if (qnn_.deviceGetInfrastructure(&infra) != QNN_SUCCESS || !infra) return;
        auto * htp = reinterpret_cast<QnnHtpDevice_Infrastructure_t *>(infra);
        if (htp->infraType != QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF) return;
        perf_ = htp->perfInfra;
        if (!perf_.createPowerConfigId || perf_.createPowerConfigId(0, 0, &power_id_) != QNN_SUCCESS) return;
        have_power_ = true;

        QnnHtpPerfInfrastructure_PowerConfig_t cfg{};
        cfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
        auto & d = cfg.dcvsV3Config;
        d.contextId = power_id_;
        d.setDcvsEnable = 1;
        d.dcvsEnable = 0;
        d.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_PERFORMANCE_MODE;
        d.setSleepLatency = 1;
        d.sleepLatency = 40;
        d.setSleepDisable = 1;
        d.sleepDisable = 1;
        d.setBusParams = 1;
        d.busVoltageCornerMin = d.busVoltageCornerTarget = d.busVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;
        d.setCoreParams = 1;
        d.coreVoltageCornerMin = d.coreVoltageCornerTarget = d.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_MAX_VOLTAGE_CORNER;
        const QnnHtpPerfInfrastructure_PowerConfig_t * cfgs[] = {&cfg, nullptr};
        if (perf_.setPowerConfig(power_id_, cfgs) != QNN_SUCCESS) LOGW("could not set the NPU burst mode");
    }

    void release() {
        if (have_power_ && perf_.destroyPowerConfigId) perf_.destroyPowerConfigId(power_id_);
        have_power_ = false;
        if (have_qnn_) {
            if (device_ && qnn_.deviceFree) qnn_.deviceFree(device_);
            if (backend_) qnn_.backendFree(backend_);
            if (log_ && qnn_.logFree) qnn_.logFree(log_);
        }
        device_ = nullptr;
        backend_ = nullptr;
        log_ = nullptr;
        if (sys_lib_) dlclose(sys_lib_);
        if (htp_lib_) dlclose(htp_lib_);
        sys_lib_ = htp_lib_ = nullptr;
    }
};

// ---------------------------------------------------------------- scheduler

// DPM++ 2M with Karras sigmas (k-diffusion's sample_dpmpp_2m / get_sigmas_karras, rho 7: the
// "DPM++ 2M Karras" of AUTOMATIC1111). Both models work in sigma space: scaled_linear betas
// 0.00085..0.012 over 1000 steps, sigma = sqrt((1 - a) / a). The UNet sees x / sqrt(sigma^2 + 1);
// SD 1.5 predicts the noise (epsilon), SD 2.1 predicts v. Either one is turned into the
// denoised image x0 the solver works with. It reaches in ~25-30 steps what Euler needed ~40 for.
struct Dpm {
    std::vector<float> sigmas;     // steps + 1 values, descending, ending at 0
    std::vector<float> timesteps;  // model timestep per step
    float init_sigma = 1.0f;

    // `sigma_hi` > 0 starts the schedule there instead of at the model's largest sigma (used by the
    // refine pass, which re-noises a finished picture only part of the way).
    explicit Dpm(int steps, double sigma_hi = 0.0) {
        const int train = 1000;
        std::vector<double> full(train);
        const double b0 = std::sqrt(0.00085), b1 = std::sqrt(0.012);
        double prod = 1.0;
        for (int i = 0; i < train; ++i) {
            const double b = b0 + (b1 - b0) * i / (train - 1);
            prod *= 1.0 - b * b;
            full[i] = std::sqrt((1.0 - prod) / prod);
        }
        const double smin = full[0], smax = sigma_hi > 0.0 ? sigma_hi : full[train - 1], rho = 7.0;
        const double inv_min = std::pow(smin, 1.0 / rho), inv_max = std::pow(smax, 1.0 / rho);
        for (int i = 0; i < steps; ++i) {
            const double ramp = steps == 1 ? 0.0 : (double) i / (steps - 1);
            const double sigma = std::pow(inv_max + ramp * (inv_min - inv_max), rho);
            sigmas.push_back((float) sigma);
            // sigma -> fractional timestep, interpolating log(sigma) between neighbouring steps.
            int hi = 0;
            while (hi < train - 2 && full[hi + 1] < sigma) ++hi;  // full[hi] < sigma <= full[hi+1]
            const double l0 = std::log(full[hi]), l1 = std::log(full[hi + 1]);
            const double w = std::min(1.0, std::max(0.0, (std::log(sigma) - l0) / (l1 - l0)));
            timesteps.push_back((float) (hi + w));
        }
        sigmas.push_back(0.0f);
        init_sigma = sigmas[0];
    }

    // One solver step. `x` is the sample at sigmas[i]; `out` is the UNet output (epsilon, or v
    // when `vpred`) computed for the scaled input; `old` carries the previous denoised image
    // (empty before the first step). Leaves x at sigmas[i + 1].
    void step(int i, const float * out, bool vpred, float * x, std::vector<float> & old, size_t n) const {
        const double sg = sigmas[i], sn = sigmas[i + 1];
        const double c_in = 1.0 / std::sqrt(sg * sg + 1.0);
        std::vector<float> den(n);
        for (size_t j = 0; j < n; ++j) {
            den[j] = vpred ? (float) (c_in * c_in * x[j] - sg * c_in * out[j])  // x0 = a*x_in - sqrt(1-a)*v
                           : (float) (x[j] - sg * out[j]);
        }
        if (sn == 0.0) {
            for (size_t j = 0; j < n; ++j) x[j] = den[j];  // last step: the denoised image itself
        } else {
            const double t = -std::log(sg), tn = -std::log(sn), h = tn - t;
            const double ratio = sn / sg, e = std::expm1(-h);
            if (old.empty()) {
                for (size_t j = 0; j < n; ++j) x[j] = (float) (ratio * x[j] - e * den[j]);
            } else {
                const double r = (t - (-std::log(sigmas[i - 1]))) / h;
                const double c1 = 1.0 + 1.0 / (2.0 * r), c2 = 1.0 / (2.0 * r);
                for (size_t j = 0; j < n; ++j) {
                    const double d = c1 * den[j] - c2 * old[j];
                    x[j] = (float) (ratio * x[j] - e * d);
                }
            }
        }
        old = std::move(den);
    }
};

// Sigma of the training schedule at `strength` (0..1) of its timesteps: where an image-to-image run starts.
double sigma_for_strength(float strength) {
    const int train = 1000;
    const double b0 = std::sqrt(0.00085), b1 = std::sqrt(0.012);
    double prod = 1.0, sigma = 0.0;
    const int target = std::max(0, std::min(train - 1, (int) std::lround(strength * (train - 1))));
    for (int i = 0; i <= target; ++i) {
        const double b = b0 + (b1 - b0) * i / (train - 1);
        prod *= 1.0 - b * b;
        sigma = std::sqrt((1.0 - prod) / prod);
    }
    return sigma;
}

// `pad_id`: SD 1.x pads with <|endoftext|> (49407); SD 2.x (OpenCLIP) pads with token 0 ("!").
std::vector<int32_t> clip_tokens(CLIPTokenizer & tok, const std::string & text, int pad_id) {
    const int BOS = 49406, EOS = 49407, LEN = 77;
    std::vector<int> ids;
    tok.tokenize(text, ids);
    std::vector<int32_t> out;
    out.push_back(BOS);
    for (int id : ids) {
        if (id == BOS || id == EOS) continue;
        if ((int) out.size() >= LEN - 1) break;  // truncate like the original tokenizer
        out.push_back(id);
    }
    out.push_back(EOS);
    while ((int) out.size() < LEN) out.push_back(pad_id);
    return out;
}

// Real-ESRGAN-General-x4v3 (Qualcomm AI Hub, float, QNN context binary): 128x128 tile in,
// 512x512 out, float32 RGB in 0..1. The picture is cut into overlapping tiles; only the
// central part of each (8 px margin per side, except at the picture border) is kept, which
// hides the seams. Returns an empty string on success; `rgb` is replaced by the x4 picture.
std::string upscale4x(Runtime & rt, Graph & g, std::vector<uint8_t> & rgb, int & w, int & h) {
    const int T = 128, S = 4, M = 8;
    if (g.inputs.size() != 1 || g.outputs.size() != 1 ||
        g.inputs[0]->elements != (size_t) T * T * 3 || g.outputs[0]->elements != (size_t) T * S * T * S * 3 ||
        base(g.inputs[0]->desc).dataType != QNN_DATATYPE_FLOAT_32 ||
        base(g.outputs[0]->desc).dataType != QNN_DATATYPE_FLOAT_32) {
        return "el modelo del ampliador no tiene la forma esperada (128x128 float32 -> x4)";
    }
    if (w < T || h < T) return "imagen demasiado pequeña para ampliar";
    const int W = w * S, H = h * S;
    std::vector<uint8_t> out((size_t) W * H * 3);
    std::vector<float> in(T * T * 3), res((size_t) T * S * T * S * 3);
    auto starts = [&](int len) {
        std::vector<int> v;
        for (int p = 0;; p += T - 2 * M) {
            if (p + T >= len) { v.push_back(len - T); break; }
            v.push_back(p);
        }
        return v;
    };
    for (int y0 : starts(h)) {
        for (int x0 : starts(w)) {
            for (int y = 0; y < T; ++y) {
                for (int x = 0; x < T; ++x) {
                    const uint8_t * p = &rgb[((size_t) (y0 + y) * w + (x0 + x)) * 3];
                    float * d = &in[((size_t) y * T + x) * 3];
                    d[0] = p[0] / 255.0f; d[1] = p[1] / 255.0f; d[2] = p[2] / 255.0f;
                }
            }
            std::string err = rt.execute(g, {in.data()}, {res.data()});
            if (!err.empty()) return err;
            const int kx0 = x0 > 0 ? M : 0, kx1 = (x0 + T < w) ? T - M : T;
            const int ky0 = y0 > 0 ? M : 0, ky1 = (y0 + T < h) ? T - M : T;
            for (int y = ky0 * S; y < ky1 * S; ++y) {
                for (int x = kx0 * S; x < kx1 * S; ++x) {
                    const float * s = &res[((size_t) y * T * S + x) * 3];
                    uint8_t * d = &out[((size_t) (y0 * S + y) * W + (x0 * S + x)) * 3];
                    for (int c = 0; c < 3; ++c) d[c] = (uint8_t) std::lround(std::min(1.0f, std::max(0.0f, s[c])) * 255.0f);
                }
            }
        }
    }
    rgb.swap(out);
    w = W;
    h = H;
    return "";
}

// Halves a picture by averaging 2x2 blocks (the x4 result becomes a cleaner x2).
void halve(std::vector<uint8_t> & rgb, int & w, int & h) {
    const int nw = w / 2, nh = h / 2;
    std::vector<uint8_t> o((size_t) nw * nh * 3);
    for (int y = 0; y < nh; ++y) {
        for (int x = 0; x < nw; ++x) {
            for (int c = 0; c < 3; ++c) {
                const int s = rgb[((size_t) (2 * y) * w + 2 * x) * 3 + c] + rgb[((size_t) (2 * y) * w + 2 * x + 1) * 3 + c] +
                              rgb[((size_t) (2 * y + 1) * w + 2 * x) * 3 + c] + rgb[((size_t) (2 * y + 1) * w + 2 * x + 1) * 3 + c];
                o[((size_t) y * nw + x) * 3 + c] = (uint8_t) ((s + 2) / 4);
            }
        }
    }
    rgb.swap(o);
    w = nw;
    h = nh;
}

}  // namespace

std::string upscale_image(const std::string & lib_dir, const std::string & upscaler_model,
                          std::vector<uint8_t> & rgb, int & width, int & height, int upscale_to) {
    if (upscaler_model.empty() || upscale_to <= width) return "";
    const double t0 = now_ms();
    Runtime rt;
    std::string err = rt.init(lib_dir);
    if (!err.empty()) return err;
    Graph up;
    err = rt.load(upscaler_model, up);
    if (err.empty()) {
        int w = width, h = height;
        std::vector<uint8_t> big = rgb;
        err = upscale4x(rt, up, big, w, h);
        if (err.empty()) {
            if (upscale_to <= w / 2) halve(big, w, h);
            rgb.swap(big);
            width = w;
            height = h;
            LOGI("NPU upscale to %dx%d in %.2fs", w, h, (now_ms() - t0) / 1000.0);
        }
    }
    rt.free_graph(up);
    return err;
}

Image generate(const std::string & model_dir,
               const std::string & lib_dir,
               const std::string & prompt,
               const std::string & negative_prompt,
               int steps,
               float guidance,
               uint64_t seed,
               int sd_version,
               const std::string & upscaler_model,
               int upscale_to,
               int refine_steps,
               int refine_passes,
               const std::string & init_encoder_model,
               const std::vector<uint8_t> & init_rgb,
               float strength) {
    Image img;
    const bool v2 = sd_version == 2;  // SD 2.1: 1024-d text embeddings, DDIM with v-prediction
    const double t_start = now_ms();
    steps = std::max(1, std::min(steps, 50));

    Runtime rt;
    std::string err = rt.init(lib_dir);
    if (!err.empty()) { img.error = err; return img; }

    // Image-to-image: encode the photo first with the separate VAE encoder (loaded only now, freed right away so it
    // does not share the NPU's memory with the other three networks).
    std::vector<float> init_latent;
    if (!init_encoder_model.empty()) {
        Graph enc;
        err = rt.load(init_encoder_model, enc);
        if (err.empty()) {
            const TensorSpec * e_in = enc.inputs.size() == 1 ? enc.inputs[0].get() : nullptr;
            const TensorSpec * e_out = enc.outputs.size() == 1 ? enc.outputs[0].get() : nullptr;
            if (!e_in || !e_out || e_in->elements != 512 * 512 * 3 || e_out->elements != 64 * 64 * 4 ||
                !e_in->quantized || !e_out->quantized || init_rgb.size() != 512 * 512 * 3) {
                err = "el codificador de imagen del NPU no tiene la forma esperada (512x512 -> 64x64x4)";
            } else {
                std::vector<float> px(init_rgb.size());
                for (size_t j = 0; j < px.size(); ++j) px[j] = init_rgb[j] / 255.0f;
                std::vector<uint16_t> in_q(e_in->elements), out_q(e_out->elements);
                e_in->quantize(px.data(), in_q.data());
                err = rt.execute(enc, {in_q.data()}, {out_q.data()});
                if (err.empty()) {
                    init_latent.resize(e_out->elements);
                    e_out->dequantize(out_q.data(), init_latent.data());   // already in the UNet's latent scale
                }
            }
        }
        rt.free_graph(enc);
        if (!err.empty()) { img.error = err; return img; }
        LOGI("photo encoded in %.2fs", (now_ms() - t_start) / 1000.0);
    }

    Graph te, unet, vae;
    if ((err = rt.load(model_dir + "/text_encoder.bin", te)).empty() &&
        (err = rt.load(model_dir + "/unet.bin", unet)).empty()) {
        err = rt.load(model_dir + "/vae.bin", vae);
    }
    if (!err.empty()) {
        img.error = err;
        rt.free_graph(te); rt.free_graph(unet); rt.free_graph(vae);
        return img;
    }
    const double t_loaded = now_ms();
    LOGI("models loaded in %.1fs", (t_loaded - t_start) / 1000.0);

    // Check the shapes this pipeline relies on.
    const TensorSpec * te_out = te.outputs.size() == 1 ? te.outputs[0].get() : nullptr;
    const TensorSpec * u_lat = unet.input_with_shape({1, 64, 64, 4});
    const TensorSpec * u_t = unet.input_with_shape({1, 1});
    // Text embedding width: 768 for SD 1.5, 1024 for SD 2.1 (read from the model, then checked).
    const size_t dim = te_out ? te_out->elements / 77 : 0;
    const TensorSpec * u_emb = unet.input_with_shape({1, 77, (uint32_t) dim});
    const TensorSpec * u_out = unet.outputs.size() == 1 ? unet.outputs[0].get() : nullptr;
    const TensorSpec * v_in = vae.inputs.size() == 1 ? vae.inputs[0].get() : nullptr;
    const TensorSpec * v_out = vae.outputs.size() == 1 ? vae.outputs[0].get() : nullptr;
    if (te_out && dim != (v2 ? 1024u : 768u)) {
        img.error = v2 ? "el modelo descargado no es SD 2.1 (embeddings de texto de " + std::to_string(dim) + ")"
                       : "el modelo descargado no es SD 1.5 (embeddings de texto de " + std::to_string(dim) + ")";
    } else if (te.inputs.size() != 1 || te.inputs[0]->elements != 77 || !te_out || te_out->elements != 77 * dim ||
        unet.inputs.size() != 3 || !u_lat || !u_t || !u_emb || !u_out || u_out->elements != 64 * 64 * 4 ||
        !v_in || v_in->elements != 64 * 64 * 4 || !v_out || v_out->dims.size() != 4 || v_out->dims[3] != 3) {
        img.error = "el modelo NPU no tiene la forma esperada (512x512); revisa el log LATAS_NPU";
    } else if (base(te.inputs[0]->desc).dataType != QNN_DATATYPE_INT_32 ||
               !te_out->quantized || !u_lat->quantized || !u_t->quantized || !u_emb->quantized ||
               !u_out->quantized || !v_in->quantized || !v_out->quantized ||
               type_size(base(u_lat->desc).dataType) != 2 || type_size(base(v_out->desc).dataType) != 2) {
        img.error = "tipos de tensor no soportados (se espera w8a16 de Qualcomm AI Hub)";
    }

    if (img.error.empty()) {
        // 1. Text: conditional and unconditional embeddings, requantized for the UNet input.
        CLIPTokenizer tok;
        std::vector<uint16_t> emb_q[2];
        const std::string texts[2] = {prompt, negative_prompt};
        std::vector<uint16_t> te_buf(77 * dim);
        std::vector<float> emb_f(77 * dim);
        for (int k = 0; k < 2 && img.error.empty(); ++k) {
            std::vector<int32_t> ids = clip_tokens(tok, texts[k], v2 ? 0 : 49407);
            img.error = rt.execute(te, {ids.data()}, {te_buf.data()});
            if (!img.error.empty()) break;
            te_out->dequantize(te_buf.data(), emb_f.data());
            emb_q[k].resize(77 * dim);
            u_emb->quantize(emb_f.data(), emb_q[k].data());
        }
        const double t_text = now_ms();

        // 2. Denoising loop (latents NHWC, as the UNet expects).
        const size_t n = 64 * 64 * 4;
        // From a photo only the last part of the schedule runs: strength 0.6 of 30 steps = 18 steps, starting at the
        // sigma that corresponds to 60 % of the noise, from the photo's latent plus that much noise.
        const bool from_photo = init_latent.size() == n;
        const int run_steps = from_photo ? std::max(1, std::min(steps, (int) std::lround(steps * strength))) : steps;
        Dpm sched(run_steps, from_photo ? sigma_for_strength(strength) : 0.0);
        std::vector<float> old_den;
        std::mt19937_64 rng(seed);
        std::normal_distribution<float> normal(0.0f, 1.0f);
        std::vector<float> x(n), in_f(n), eps_c(n), eps_u(n);
        for (size_t j = 0; j < n; ++j) x[j] = (from_photo ? init_latent[j] : 0.0f) + normal(rng) * sched.init_sigma;
        if (from_photo) {
            // What the phone made of the photo: a healthy latent has a mean near 0 and a standard deviation near 0.9-1.1
            // (scaled); something else means the encoder output is wrong and the result will ignore the photo.
            double sum = 0.0, sq = 0.0;
            float lo = init_latent[0], hi = init_latent[0];
            for (float v : init_latent) { sum += v; sq += (double) v * v; lo = std::min(lo, v); hi = std::max(hi, v); }
            const double mean = sum / n, sd = std::sqrt(std::max(0.0, sq / n - mean * mean));
            LOGI("img2img: strength %.2f -> %d of %d steps from sigma %.3f; photo latent mean %.3f std %.3f min %.2f max %.2f",
                 strength, run_steps, steps, sched.init_sigma, mean, sd, lo, hi);
        }
        std::vector<uint16_t> lat_q(n), out_q(n);
        uint16_t t_q = 0;

        // Map UNet inputs by position to our buffers.
        auto unet_inputs = [&](uint16_t * emb) {
            std::vector<void *> v(unet.inputs.size());
            for (size_t i = 0; i < unet.inputs.size(); ++i) {
                const TensorSpec * s = unet.inputs[i].get();
                v[i] = s == u_lat ? (void *) lat_q.data() : s == u_t ? (void *) &t_q : (void *) emb;
            }
            return v;
        };

        auto denoise = [&](const Dpm & sd, int count) {
            const double t_loop = now_ms();
            for (int i = 0; i < count && img.error.empty(); ++i) {
                latas_progress::set(latas_progress::SAMPLING, i, count, i > 0 ? (float) ((now_ms() - t_loop) / 1000.0 / i) : 0.0f);
                const float sigma = sd.sigmas[i];
                const float c_in = 1.0f / std::sqrt(sigma * sigma + 1.0f);
                for (size_t j = 0; j < n; ++j) in_f[j] = x[j] * c_in;
                u_lat->quantize(in_f.data(), lat_q.data());
                const float t = sd.timesteps[i];
                u_t->quantize(&t, &t_q);

                img.error = rt.execute(unet, unet_inputs(emb_q[0].data()), {out_q.data()});
                if (!img.error.empty()) break;
                u_out->dequantize(out_q.data(), eps_c.data());
                if (guidance > 1.0f) {
                    img.error = rt.execute(unet, unet_inputs(emb_q[1].data()), {out_q.data()});
                    if (!img.error.empty()) break;
                    u_out->dequantize(out_q.data(), eps_u.data());
                    for (size_t j = 0; j < n; ++j) eps_c[j] = eps_u[j] + guidance * (eps_c[j] - eps_u[j]);
                }
                sd.step(i, eps_c.data(), v2, x.data(), old_den, n);  // eps_c: guided epsilon (1.5) or v (2.1)
            }
        };
        denoise(sched, run_steps);
        // Optional refine pass ("restart" sampling): put part of the noise back into the finished latent
        // and denoise it again, which cleans leftover artifacts and sharpens fine detail for ~25% more time.
        // Several passes (up to 20) each start from a lower noise level, from sigma 1.2 down to 0.6, so that the
        // later ones only polish what the first ones fixed instead of redrawing the picture again and again.
        if (refine_steps > 0 && img.error.empty()) {
            const int passes = std::max(1, std::min(refine_passes, 20));
            for (int pass = 0; pass < passes && img.error.empty(); ++pass) {
                const double hi = passes <= 1 ? 1.2 : 1.2 - 0.6 * pass / (passes - 1);
                const Dpm again(refine_steps, hi);
                old_den.clear();
                for (auto & v : x) v += normal(rng) * again.init_sigma;
                denoise(again, refine_steps);
            }
        }
        const double t_unet = now_ms();

        // 3. Decode (the model divides by the 0.18215 scaling factor itself).
        latas_progress::set(latas_progress::DECODING);
        if (img.error.empty()) {
            std::vector<uint16_t> lat_v(n);
            v_in->quantize(x.data(), lat_v.data());
            std::vector<uint16_t> pix_q(v_out->elements);
            img.error = rt.execute(vae, {lat_v.data()}, {pix_q.data()});
            if (img.error.empty()) {
                img.height = (int) v_out->dims[1];
                img.width = (int) v_out->dims[2];
                img.rgb.resize(v_out->elements);
                std::vector<float> pix(v_out->elements);
                v_out->dequantize(pix_q.data(), pix.data());
                for (size_t j = 0; j < pix.size(); ++j) {
                    img.rgb[j] = (uint8_t) std::lround(std::min(1.0f, std::max(0.0f, pix[j])) * 255.0f);
                }
            }
        }
        const double t_end = now_ms();
        LOGI("NPU timing (SD %s): load %.1fs, text %.2fs, %d steps %.1fs (%.2fs/step), decode %.2fs, total %.1fs",
             v2 ? "2.1" : "1.5", (t_loaded - t_start) / 1000.0, (t_text - t_loaded) / 1000.0, run_steps, (t_unet - t_text) / 1000.0,
             (t_unet - t_text) / 1000.0 / run_steps, (t_end - t_unet) / 1000.0, (t_end - t_start) / 1000.0);
    }

    rt.free_graph(te);
    rt.free_graph(unet);
    rt.free_graph(vae);

    // 4. Optional Real-ESRGAN upscale on the NPU: x4 (2048 px), or x2 (1024 px) averaged down from it.
    // A failure here keeps the original picture; it is only logged.
    if (img.error.empty() && !upscaler_model.empty() && upscale_to > img.width) {
        latas_progress::set(latas_progress::UPSCALING);
        const double t0 = now_ms();
        Graph up;
        std::string uerr = rt.load(upscaler_model, up);
        if (uerr.empty()) {
            int w = img.width, h = img.height;
            std::vector<uint8_t> big = img.rgb;
            uerr = upscale4x(rt, up, big, w, h);
            if (uerr.empty()) {
                if (upscale_to <= w / 2) halve(big, w, h);
                img.rgb.swap(big);
                img.width = w;
                img.height = h;
                LOGI("NPU upscale to %dx%d in %.2fs", w, h, (now_ms() - t0) / 1000.0);
            }
        }
        if (!uerr.empty()) LOGW("upscale skipped: %s", uerr.c_str());
        rt.free_graph(up);
    }
    if (!img.error.empty()) LOGE("%s", img.error.c_str());
    return img;
}

}  // namespace latas_npu

#endif  // LATAS_HAS_QNN
