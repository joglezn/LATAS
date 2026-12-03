// SPDX-License-Identifier: AGPL-3.0-only
// Copyright (C) 2026 Jorge González Núñez (https://github.com/joglezn) - LATAS, see NOTICE and LICENSE

#include "npu_engine.h"
#include "../latas_lang.h"

#include <android/log.h>

#define LOG_TAG "LATAS_NPU"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#if !defined(LATAS_HAS_QNN)

namespace latas_npu {
bool compiled_in() { return false; }
void set_face_keep_mask(const std::vector<float> &, float) {}
std::string upscale_image(const std::string &, const std::string &, std::vector<uint8_t> &, int &, int &, int, float) {
    return lt("this build does not include NPU support", "esta compilación no incluye el soporte de NPU");
}
Image generate(const std::string &, const std::string &, const std::string &, const std::string &,
               int, float, uint64_t, int, const std::string &, int, int, int, const std::string &,
               const std::vector<uint8_t> &, float, bool, int) {
    Image img;
    img.error = lt("this build does not include NPU support (the QAIRT SDK was missing when it was built)", "esta compilación no incluye el soporte de NPU (falta el SDK QAIRT al compilar)");
    return img;
}
void release_session() {}
std::vector<Image> generate_many(const std::string &, const std::string &, const std::string &, const std::string &,
                                 int, float, uint64_t, const std::string &, int, int, int, int, int) {
    Image img;
    img.error = lt("this build does not include NPU support (the QAIRT SDK was missing when it was built)", "esta compilación no incluye el soporte de NPU (falta el SDK QAIRT al compilar)");
    return {img};
}
}  // namespace latas_npu

#else  // LATAS_HAS_QNN

#include "progress.h"
#include "npu_sampler.h"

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
#include <fstream>
#include <cstdlib>
#include <map>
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
        if (!htp_lib_) return lt("could not load libQnnHtp.so: ", "no se pudo cargar libQnnHtp.so: ") + dlerror();
        sys_lib_ = dlopen((lib_dir + "/libQnnSystem.so").c_str(), RTLD_NOW | RTLD_LOCAL);
        if (!sys_lib_) sys_lib_ = dlopen("libQnnSystem.so", RTLD_NOW | RTLD_LOCAL);
        if (!sys_lib_) return lt("could not load libQnnSystem.so: ", "no se pudo cargar libQnnSystem.so: ") + dlerror();

        using GetProviders = Qnn_ErrorHandle_t (*)(const QnnInterface_t ***, uint32_t *);
        auto get_providers = (GetProviders) dlsym(htp_lib_, "QnnInterface_getProviders");
        const QnnInterface_t ** providers = nullptr;
        uint32_t n = 0;
        if (!get_providers || get_providers(&providers, &n) != QNN_SUCCESS || n == 0) {
            return lt("libQnnHtp.so exposes no QNN provider", "libQnnHtp.so no expone ningún proveedor QNN");
        }
        for (uint32_t i = 0; i < n; ++i) {
            if (providers[i]->apiVersion.coreApiVersion.major == QNN_API_VERSION_MAJOR) {
                qnn_ = providers[i]->QNN_INTERFACE_VER_NAME;
                have_qnn_ = true;
                break;
            }
        }
        if (!have_qnn_) return lt("incompatible QNN API version", "versión de la API QNN incompatible");

        using GetSysProviders = Qnn_ErrorHandle_t (*)(const QnnSystemInterface_t ***, uint32_t *);
        auto get_sys = (GetSysProviders) dlsym(sys_lib_, "QnnSystemInterface_getProviders");
        const QnnSystemInterface_t ** sys_providers = nullptr;
        n = 0;
        if (!get_sys || get_sys(&sys_providers, &n) != QNN_SUCCESS || n == 0) {
            return lt("libQnnSystem.so exposes no provider", "libQnnSystem.so no expone ningún proveedor");
        }
        for (uint32_t i = 0; i < n; ++i) {
            if (sys_providers[i]->systemApiVersion.major == QNN_SYSTEM_API_VERSION_MAJOR) {
                sys_ = sys_providers[i]->QNN_SYSTEM_INTERFACE_VER_NAME;
                have_sys_ = true;
                break;
            }
        }
        if (!have_sys_) return lt("incompatible QNN System API version", "versión de la API QNN System incompatible");

        if (qnn_.logCreate) qnn_.logCreate(qnn_log, QNN_LOG_LEVEL_WARN, &log_);
        if (qnn_.backendCreate(log_, nullptr, &backend_) != QNN_SUCCESS) {
            return lt("the HTP backend could not be created (unsupported NPU?)", "no se pudo crear el backend HTP (¿NPU no compatible?)");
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
        if (fd < 0) return lt("does not exist: ", "no existe ") + path;
        struct stat st {};
        fstat(fd, &st);
        const size_t size = (size_t) st.st_size;
        // Private writable mapping: the parser takes a non-const pointer.
        void * buf = mmap(nullptr, size, PROT_READ | PROT_WRITE, MAP_PRIVATE, fd, 0);
        close(fd);
        if (buf == MAP_FAILED) return lt("could not read ", "no se pudo leer ") + path;

        std::string err = read_info(buf, size, g);
        if (err.empty() &&
            qnn_.contextCreateFromBinary(backend_, device_, nullptr, buf, size, &g.context, nullptr) != QNN_SUCCESS) {
            err = lt("the NPU rejected ", "el NPU rechazó ") + path + lt(" (model for another chip or QNN version?)", " (¿modelo para otro chip o versión de QNN?)");
        }
        munmap(buf, size);
        if (!err.empty()) return err;
        if (qnn_.graphRetrieve(g.context, g.graph_name.c_str(), &g.handle) != QNN_SUCCESS) {
            return lt("graph not found: ", "no se encontró el grafo ") + g.graph_name + lt(" in ", " en ") + path;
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
        if (rc != QNN_SUCCESS) return lt("failed to run ", "fallo al ejecutar ") + g.graph_name + lt(" (code ", " (código ") + std::to_string((unsigned long) rc) + ")";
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
        if (sys_.systemContextCreate(&sys_ctx) != QNN_SUCCESS) return lt("systemContextCreate failed", "systemContextCreate falló");
        const QnnSystemContext_BinaryInfo_t * info = nullptr;
        Qnn_ContextBinarySize_t info_size = 0;
        std::string err;
        if (sys_.systemContextGetBinaryInfo(sys_ctx, buf, size, &info, &info_size) != QNN_SUCCESS || !info) {
            err = lt("could not read the header of ", "no se pudo leer la cabecera de ") + g.file;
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
                err = lt("the file contains no graph: ", "el archivo no contiene ningún grafo: ") + g.file;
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
                    err = lt("unknown graph version in ", "versión de grafo desconocida en ") + g.file;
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
        return lt("the upscaler model does not have the expected shape (128x128 float32 -> x4)", "el modelo del ampliador no tiene la forma esperada (128x128 float32 -> x4)");
    }
    if (w < T || h < T) return lt("image too small to upscale", "imagen demasiado pequeña para ampliar");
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

// Real-ESRGAN General smooths skin and fabric: pores, freckles' edges and grain disappear and the picture looks retouched. This puts the original's own
// fine detail back on top of the upscaled picture: big += k * (orig_up - blur(orig_up)), where orig_up is the original (bilinear) at the final size and
// the blur has sigma = the enlargement (2 px for x2). The upscaler keeps its sharper edges (lashes, brows); only the texture comes from the original.
void add_detail(std::vector<uint8_t> & big, int w, int h, const std::vector<uint8_t> & orig, int ow, int oh, float k) {
    if (k <= 0.0f || ow <= 0 || oh <= 0 || big.size() != (size_t) w * h * 3 || orig.size() != (size_t) ow * oh * 3) return;
    std::vector<uint8_t> up((size_t) w * h * 3);
    for (int y = 0; y < h; ++y) {
        const float fy = std::min((float) (oh - 1), std::max(0.0f, (y + 0.5f) * oh / h - 0.5f));
        const int y0 = (int) fy, y1 = std::min(oh - 1, y0 + 1);
        const float ty = fy - y0;
        for (int x = 0; x < w; ++x) {
            const float fx = std::min((float) (ow - 1), std::max(0.0f, (x + 0.5f) * ow / w - 0.5f));
            const int x0 = (int) fx, x1 = std::min(ow - 1, x0 + 1);
            const float tx = fx - x0;
            for (int c = 0; c < 3; ++c) {
                const float a = orig[((size_t) y0 * ow + x0) * 3 + c] * (1 - tx) + orig[((size_t) y0 * ow + x1) * 3 + c] * tx;
                const float b = orig[((size_t) y1 * ow + x0) * 3 + c] * (1 - tx) + orig[((size_t) y1 * ow + x1) * 3 + c] * tx;
                up[((size_t) y * w + x) * 3 + c] = (uint8_t) std::lround(a * (1 - ty) + b * ty);
            }
        }
    }
    const float sigma = std::max(1.0f, (float) w / ow);
    const int R = (int) std::ceil(3.0f * sigma);
    std::vector<float> ker(2 * R + 1);
    float ksum = 0.0f;
    for (int i = -R; i <= R; ++i) { ker[i + R] = std::exp(-0.5f * i * i / (sigma * sigma)); ksum += ker[i + R]; }
    for (float & v : ker) v /= ksum;
    std::vector<float> tmp((size_t) w * h);
    for (int c = 0; c < 3; ++c) {
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                float s = 0.0f;
                for (int i = -R; i <= R; ++i) s += ker[i + R] * up[((size_t) y * w + std::min(w - 1, std::max(0, x + i))) * 3 + c];
                tmp[(size_t) y * w + x] = s;
            }
        }
        for (int y = 0; y < h; ++y) {
            for (int x = 0; x < w; ++x) {
                float s = 0.0f;
                for (int i = -R; i <= R; ++i) s += ker[i + R] * tmp[(size_t) std::min(h - 1, std::max(0, y + i)) * w + x];
                const size_t o = ((size_t) y * w + x) * 3 + c;
                const float v = big[o] + k * (up[o] - s);
                big[o] = (uint8_t) std::lround(std::min(255.0f, std::max(0.0f, v)));
            }
        }
    }
}

// texture.txt in a model folder (written by the app for the photographic NPU XL models): the strength for add_detail (default 1.0 when the file is empty).
float texture_strength(const std::string & model_dir) {
    std::ifstream f(model_dir + "/texture.txt");
    if (!f.good()) return 0.0f;
    float k = 0.0f;
    return (f >> k) && k > 0.0f ? std::min(k, 3.0f) : 1.0f;
}

}  // namespace

std::string upscale_image(const std::string & lib_dir, const std::string & upscaler_model,
                          std::vector<uint8_t> & rgb, int & width, int & height, int upscale_to, float texture) {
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
            if (texture > 0.0f) add_detail(big, w, h, rgb, width, height, texture);
            rgb.swap(big);
            width = w;
            height = h;
            LOGI("NPU upscale to %dx%d in %.2fs (texture %.2f)", w, h, (now_ms() - t0) / 1000.0, texture);
        }
    }
    rt.free_graph(up);
    return err;
}

// ------------------------------------------------------------------ SDXL (DreamShaper XL Turbo), 768 px
//
// Six context binaries in one folder (tools/npu_finetune, docs/npu-sdxl.md): text_encoder.bin (CLIP-L),
// text_encoder_2.bin (OpenCLIP bigG), unet_1.bin / unet_2.bin / unet_3.bin (the SDXL UNet cut into three graphs at
// block boundaries, so each is the size of an SD 1.5 UNet) and vae.bin. Tensors that cross a cut have fixed names
// (emb, h1, r0..r8, h2) and are passed from one graph to the next by name, requantized when the encodings differ.
// Memory: the text encoders are freed before the UNet parts are loaded, and those before the VAE.
namespace xl {

// The picture size is not fixed here: it is read from the compiled UNet (latent LAT x LAT x 4, picture RES = 8 * LAT): 768 px
// (96) and 1024 px (128) builds exist.
constexpr int TOKENS = 77, EMB_L = 768, EMB_G = 1280, EMB = EMB_L + EMB_G;

const TensorSpec * by_name(const std::vector<std::unique_ptr<TensorSpec>> & v, const std::string & name) {
    for (const auto & t : v) if (t->name == name) return t.get();
    return nullptr;
}

bool sixteen_bit(const TensorSpec * t) {
    return t && t->quantized && type_size(base(t->desc).dataType) == 2;
}

// A quantized tensor and the encoding it was quantized with.
struct QTensor {
    std::shared_ptr<std::vector<uint16_t>> q;
    const TensorSpec * spec = nullptr;
};
using Tensors = std::map<std::string, QTensor>;

// Runs `g` with each input taken from `t` by name (requantized to the graph's own encoding when the producer's
// differs: dequantize with the producer's scale/offset, quantize with ours) and stores every output in `t`.
std::string run_named(Runtime & rt, Graph & g, Tensors & t) {
    std::vector<std::vector<uint16_t>> converted;
    converted.reserve(g.inputs.size());
    std::vector<void *> in;
    for (const auto & s : g.inputs) {
        auto it = t.find(s->name);
        if (it == t.end()) return lt("missing tensor '", "falta el tensor '") + s->name + lt("' for ", "' para ") + g.file;
        const QTensor & src = it->second;
        if (src.q->size() != s->elements) return lt("unexpected size of tensor '", "tamaño inesperado del tensor '") + s->name + lt("' for ", "' para ") + g.file;
        if (src.spec == s.get() || (src.spec->scale == s->scale && src.spec->offset == s->offset)) {
            in.push_back((void *) src.q->data());
        } else {
            std::vector<float> f(s->elements);
            src.spec->dequantize(src.q->data(), f.data());
            converted.emplace_back(s->elements);
            s->quantize(f.data(), converted.back().data());
            in.push_back(converted.back().data());
        }
    }
    std::vector<std::shared_ptr<std::vector<uint16_t>>> out_bufs;
    std::vector<void *> out;
    for (const auto & s : g.outputs) {
        out_bufs.push_back(std::make_shared<std::vector<uint16_t>>(s->elements));
        out.push_back(out_bufs.back()->data());
    }
    std::string err = rt.execute(g, in, out);
    if (!err.empty()) return err;
    for (size_t i = 0; i < g.outputs.size(); ++i) t[g.outputs[i]->name] = {out_bufs[i], g.outputs[i].get()};
    return "";
}

std::shared_ptr<std::vector<uint16_t>> quantized(const TensorSpec * s, const std::vector<float> & f) {
    auto q = std::make_shared<std::vector<uint16_t>>(s->elements);
    s->quantize(f.data(), q->data());
    return q;
}

}  // namespace xl

// Kept between the pictures of one request (keep_loaded): for SD 1.x / 2.x the runtime, the three networks and the prompt's
// embeddings; for SDXL only the embeddings (its six networks do not fit together). Never freed by a destructor at exit
// (allocated once and left), only by reset() / release_session().
struct SdSession {
    std::unique_ptr<Runtime> rt;
    Graph te, unet, vae;
    std::string key;                 // model_dir | lib_dir | sd_version
    bool loaded = false;             // te / unet / vae are loaded
    std::string prompt, negative;    // the text the embeddings below were made from
    std::vector<uint16_t> emb_q[2];
    bool has_emb = false;

    /** Frees the networks and the embeddings but keeps the runtime (the upscaler still needs it). */
    void reset_graphs() {
        if (rt) { rt->free_graph(te); rt->free_graph(unet); rt->free_graph(vae); }
        // free_graph() keeps a Graph's input/output lists and load() appends to them: start the next load from empty ones.
        te = Graph();
        unet = Graph();
        vae = Graph();
        loaded = false;
        has_emb = false;
        prompt.clear();
        negative.clear();
        emb_q[0].clear();
        emb_q[1].clear();
    }
    void reset() {
        reset_graphs();
        rt.reset();
        key.clear();
    }
};
struct XlCache {
    std::string key, prompt, negative;
    bool cfg = false, has = false;
    std::vector<float> text_f[2], pooled_f[2];
};
static SdSession & g_sd_session = *new SdSession;
static XlCache & g_xl_cache = *new XlCache;

void release_session() {
    g_sd_session.reset();
    g_xl_cache = XlCache();
}

// Face keeping for image to image (set by sd_engine from the app's mask file, cleared after the picture): one weight per latent
// position (latent side squared, row-major), 1 = keep the photo there, 0 = free. After every sampler step the masked part of the
// latent is put back to the photo's latent plus the noise of the step's sigma (the one initial noise draw), so the face does not
// drift while the rest of the picture is redrawn; at the last step it is exactly the photo's latent.
// `frac` < 1 pins only the first part of the steps of each sampling loop (the face keeps its identity and composition, then the model may
// adapt its details to the prompt: "the same person, a bit different"); 1 = pinned to the end, exactly the photo's face.
static std::vector<float> g_face_keep;
static float g_face_keep_frac = 1.0f;
void set_face_keep_mask(const std::vector<float> & mask, float frac) { g_face_keep = mask; g_face_keep_frac = frac; }
static int face_pin_steps(int steps) {
    if (g_face_keep_frac >= 1.0f) return steps;
    return std::max(1, std::min(steps, (int) std::lround(g_face_keep_frac * steps)));
}

// count pictures (seeds seed, seed+1, ...) from one load of the networks and one encoding of the prompt: the UNet runs for all of them,
// is freed, and the VAE decodes all of them (the memory sequence of a single picture).
std::vector<Image> generate_xl_many(const std::string & model_dir, const std::string & lib_dir, const std::string & prompt,
                  const std::string & negative_prompt, int steps, float guidance, uint64_t seed, bool keep_loaded,
                  int refine_steps, int refine_passes, int schedule, int count,
                  const std::string & init_encoder_model = std::string(), const std::vector<uint8_t> * init_rgb = nullptr,
                  float strength = 0.6f) {
    using namespace xl;
    Image img;
    int LAT = 96, RES = 768;   // set from the UNet's latent input below
    const double t_start = now_ms();
    steps = std::max(1, std::min(steps, 20));
    // A DMD2 / LCM distilled model (marker file lcm.txt in its folder) runs with CFG 1, evenly spaced timesteps and the LCM sampler.
    const bool lcm = std::ifstream(model_dir + "/lcm.txt").good();
    // euler.txt: SDXL-Lightning (distilled too, but plain Euler steps: x = x0 + sigma_next * eps, no fresh noise), CFG 1, evenly spaced timesteps.
    const bool euler = std::ifstream(model_dir + "/euler.txt").good();
    const bool cfg = guidance > 1.0f && !lcm && !euler;

    Runtime rt;
    std::string err = rt.init(lib_dir);
    if (!err.empty()) { img.error = err; return {img}; }

    // ---- 1. Text (both encoders, prompt and negative prompt), then free them.
    // text_emb = concat(hidden_states[-2] of CLIP-L, of bigG) per token [77, 2048]; text_embeds = bigG's pooled
    // output at the first EOS token [1280]. The tokenizers pad differently: CLIP-L with 49407, bigG with 0.
    std::vector<float> text_f[2], pooled_f[2];
    const std::string xl_key = model_dir + "|" + lib_dir;
    const bool xl_cached = g_xl_cache.has && g_xl_cache.key == xl_key && g_xl_cache.prompt == prompt &&
                           g_xl_cache.negative == negative_prompt && g_xl_cache.cfg == cfg;
    if (xl_cached) {
        for (int k = 0; k < 2; ++k) { text_f[k] = g_xl_cache.text_f[k]; pooled_f[k] = g_xl_cache.pooled_f[k]; }
        LOGI("SDXL: the prompt's embeddings are kept from the previous picture (text encoders not loaded)");
    }
    if (!xl_cached) {
        Graph te1, te2;
        err = rt.load(model_dir + "/text_encoder.bin", te1);
        if (err.empty()) err = rt.load(model_dir + "/text_encoder_2.bin", te2);
        const TensorSpec * o1 = te1.outputs.size() == 1 ? te1.outputs[0].get() : nullptr;
        const TensorSpec * o2 = by_name(te2.outputs, "text_embedding");
        const TensorSpec * op = by_name(te2.outputs, "pooled_all");
        if (err.empty() && !(o1 && o2 && op && te1.inputs.size() == 1 && te2.inputs.size() == 1 &&
                             te1.inputs[0]->elements == TOKENS && te2.inputs[0]->elements == TOKENS &&
                             o1->elements == (size_t) TOKENS * EMB_L && o2->elements == (size_t) TOKENS * EMB_G &&
                             op->elements == (size_t) TOKENS * EMB_G && sixteen_bit(o1) && sixteen_bit(o2) && sixteen_bit(op) &&
                             base(te1.inputs[0]->desc).dataType == QNN_DATATYPE_INT_32 &&
                             base(te2.inputs[0]->desc).dataType == QNN_DATATYPE_INT_32)) {
            err = lt("the NPU text models do not have the expected shape (SDXL: 77x768 and 77x1280); check the LATAS_NPU log", "los modelos de texto NPU no tienen la forma esperada (SDXL: 77x768 y 77x1280); revisa el log LATAS_NPU");
        }
        if (err.empty()) {
            CLIPTokenizer tok;
            const std::string texts[2] = {prompt, negative_prompt};
            std::vector<uint16_t> b1((size_t) TOKENS * EMB_L), b2((size_t) TOKENS * EMB_G), bp((size_t) TOKENS * EMB_G);
            std::vector<float> f1(b1.size()), f2(b2.size()), fp(bp.size());
            for (int k = 0; k < (cfg ? 2 : 1) && err.empty(); ++k) {
                std::vector<int32_t> ids1 = clip_tokens(tok, texts[k], 49407), ids2 = clip_tokens(tok, texts[k], 0);
                err = rt.execute(te1, {ids1.data()}, {b1.data()});
                if (!err.empty()) break;
                // te2's outputs come back in the graph's own order: map them by name.
                std::vector<void *> outs(te2.outputs.size());
                for (size_t i = 0; i < outs.size(); ++i) outs[i] = te2.outputs[i].get() == o2 ? (void *) b2.data() : (void *) bp.data();
                err = rt.execute(te2, {ids2.data()}, outs);
                if (!err.empty()) break;
                o1->dequantize(b1.data(), f1.data());
                o2->dequantize(b2.data(), f2.data());
                op->dequantize(bp.data(), fp.data());
                text_f[k].resize((size_t) TOKENS * EMB);
                for (int t = 0; t < TOKENS; ++t) {
                    std::copy(&f1[(size_t) t * EMB_L], &f1[(size_t) (t + 1) * EMB_L], &text_f[k][(size_t) t * EMB]);
                    std::copy(&f2[(size_t) t * EMB_G], &f2[(size_t) (t + 1) * EMB_G], &text_f[k][(size_t) t * EMB + EMB_L]);
                }
                int eos = 0;
                while (eos < TOKENS - 1 && ids2[eos] != 49407) ++eos;      // first EOS = where the prompt ends
                pooled_f[k].assign(&fp[(size_t) eos * EMB_G], &fp[(size_t) (eos + 1) * EMB_G]);
            }
        }
        rt.free_graph(te1);
        rt.free_graph(te2);
    }
    if (!err.empty()) { img.error = err; LOGE("%s", err.c_str()); g_xl_cache = XlCache(); return {img}; }
    if (keep_loaded && !xl_cached) {
        g_xl_cache.key = xl_key; g_xl_cache.prompt = prompt; g_xl_cache.negative = negative_prompt; g_xl_cache.cfg = cfg;
        for (int k = 0; k < 2; ++k) { g_xl_cache.text_f[k] = text_f[k]; g_xl_cache.pooled_f[k] = pooled_f[k]; }
        g_xl_cache.has = true;
    } else if (!keep_loaded) {
        g_xl_cache = XlCache();
    }
    const double t_text = now_ms();
    LOGI("SDXL: models for text loaded and run in %.1fs", (t_text - t_start) / 1000.0);

    // ---- 1b. Image-to-image: the photo (a square RGB file, 768 or 1024 px, written by the app) goes through the SDXL VAE encoder, which
    // is loaded only now and freed right away, like the text encoders. Its output is already in the UNet's latent scale (x 0.13025).
    std::vector<float> init_latent;
    int photo_side = 0;
    if (init_rgb && !init_rgb->empty() && !init_encoder_model.empty()) {
        photo_side = (int) std::lround(std::sqrt(init_rgb->size() / 3.0));
        Graph enc;
        err = rt.load(init_encoder_model, enc);
        if (err.empty()) {
            const TensorSpec * e_in = enc.inputs.size() == 1 ? enc.inputs[0].get() : nullptr;
            const TensorSpec * e_out = enc.outputs.size() == 1 ? enc.outputs[0].get() : nullptr;
            const size_t px_n = (size_t) photo_side * photo_side * 3, lat_side = photo_side / 8;
            if ((size_t) photo_side * photo_side * 3 != init_rgb->size() || !e_in || !e_out || e_in->elements != px_n ||
                e_out->elements != lat_side * lat_side * 4 || !sixteen_bit(e_in) || !sixteen_bit(e_out)) {
                err = lt("the NPU image encoder for NPU XL does not have the expected shape (768 or 1024 px photo -> latent); check the LATAS_NPU log",
                         "el codificador de imagen del NPU XL no tiene la forma esperada (foto de 768 o 1024 px -> latente); revisa el log LATAS_NPU");
            } else {
                std::vector<float> px(px_n);
                for (size_t j = 0; j < px_n; ++j) px[j] = (*init_rgb)[j] / 255.0f;
                std::vector<uint16_t> in_q(e_in->elements), out_q(e_out->elements);
                e_in->quantize(px.data(), in_q.data());
                err = rt.execute(enc, {in_q.data()}, {out_q.data()});
                if (err.empty()) {
                    init_latent.resize(e_out->elements);
                    e_out->dequantize(out_q.data(), init_latent.data());
                }
            }
        }
        rt.free_graph(enc);
        if (!err.empty()) { img.error = err; LOGE("%s", err.c_str()); return {img}; }
        LOGI("SDXL: photo encoded in %.1fs", (now_ms() - t_text) / 1000.0);
    }

    // ---- 2. UNet in three graphs, the denoising loop.
    std::vector<std::vector<float>> xs;
    Graph u[3];
    {
        const char * files[3] = {"/unet_1.bin", "/unet_2.bin", "/unet_3.bin"};
        for (int p = 0; p < 3 && err.empty(); ++p) err = rt.load(model_dir + files[p], u[p]);
        // Shapes and encodings this path relies on. The size follows the compiled graphs (96x96 latent = 768 px, 128x128 = 1024 px).
        const TensorSpec * lat = by_name(u[0].inputs, "latent");
        if (lat) {
            const int side = (int) std::lround(std::sqrt((double) lat->elements / 4.0));
            if ((size_t) side * side * 4 == lat->elements && (side == 96 || side == 128)) { LAT = side; RES = side * 8; }
        }
        const size_t lat_n = (size_t) LAT * LAT * 4;
        if (err.empty() && !init_latent.empty() && init_latent.size() != lat_n) {
            err = lt("the photo encoder and the NPU XL model are for different sizes (768 / 1024 px)", "el codificador de foto y el modelo NPU XL son de tamaños distintos (768 / 1024 px)");
        }
        const TensorSpec * ts = by_name(u[0].inputs, "timestep");
        const TensorSpec * te_ = by_name(u[0].inputs, "text_emb");
        const TensorSpec * tx = by_name(u[0].inputs, "text_embeds");
        const TensorSpec * ti = by_name(u[0].inputs, "time_ids");
        const TensorSpec * eps = by_name(u[2].outputs, "noise_pred");
        if (err.empty() && !(lat && ts && te_ && tx && ti && eps && lat->elements == lat_n && ts->elements == 1 &&
                             te_->elements == (size_t) TOKENS * EMB && tx->elements == EMB_G && ti->elements == 6 &&
                             eps->elements == lat_n)) {
            err = lt("the NPU UNet models do not have the expected shape (SDXL 768 or 1024 px: latent 96x96x4 or 128x128x4); check the LATAS_NPU log", "los modelos UNet NPU no tienen la forma esperada (SDXL 768 o 1024 px: latent 96x96x4 o 128x128x4); revisa el log LATAS_NPU");
        }
        for (int p = 0; p < 3 && err.empty(); ++p) {
            for (const auto & t : u[p].inputs) if (!sixteen_bit(t.get())) err = lt("unsupported tensor types in ", "tipos de tensor no soportados en ") + u[p].file;
            for (const auto & t : u[p].outputs) if (!sixteen_bit(t.get())) err = lt("unsupported tensor types in ", "tipos de tensor no soportados en ") + u[p].file;
        }
        if (!err.empty()) {
            for (auto & g : u) rt.free_graph(g);
            img.error = err; LOGE("%s", err.c_str());
            return {img};
        }
        const double t_loaded = now_ms();
        LOGI("SDXL: UNet parts loaded in %.1fs", (t_loaded - t_text) / 1000.0);

        // text_emb is an input of all three graphs, each with its own encoding: quantize it once per graph.
        QTensor text_q[3][2];
        for (int p = 0; p < 3; ++p) {
            const TensorSpec * s = by_name(u[p].inputs, "text_emb");
            if (!s) { err = lt("text_emb is missing in ", "falta text_emb en ") + u[p].file; break; }
            for (int k = 0; k < (cfg ? 2 : 1); ++k) text_q[p][k] = {quantized(s, text_f[k]), s};
        }
        QTensor pooled_q[2];
        for (int k = 0; k < (cfg ? 2 : 1); ++k) pooled_q[k] = {quantized(tx, pooled_f[k]), tx};
        const std::vector<float> time_ids = {(float) RES, (float) RES, 0.0f, 0.0f, (float) RES, (float) RES};
        QTensor time_q = {quantized(ti, time_ids), ti};
        if (!err.empty()) {
            for (auto & g : u) rt.free_graph(g);
            img.error = err; LOGE("%s", err.c_str());
            return {img};
        }

        for (int b = 0; b < count && err.empty(); ++b) {
        latas_progress::set_batch(b, count);
        // Align Your Steps (NVIDIA, SDXL; timesteps 999, 587, 193, 13 for 4 steps, down to t = 13 for any count), not Karras: at few steps
        // Karras ends at sigma ~0.03 and the picture gets neon halos (docs/modelos.md section 6). Chosen over evenly spaced timesteps in a blind
        // comparison (AYS first choice in 4 of 5 sets, docs/modelos.md). The binaries were calibrated on evenly spaced timesteps (down to
        // t ~ 125); the NPU UNet error at t = 116 / 53 / 13 is 0.95 / 1.01 / 1.88 % (docs/npu-sdxl.md), a step's error is multiplied by sigma.
        // schedule: 0 / 1 = AYS (default), 2 = evenly spaced timesteps (what the binaries were calibrated on; the choice of `--sched uniform`).
        // From a photo only the last part of the schedule runs (strength 0.6 of 6 steps = 4 steps): evenly spaced timesteps from the sigma
        // of that strength down to 0 (the range the binaries were calibrated on), from the photo's latent plus that much noise.
        const bool from_photo = !init_latent.empty();
        const int main_steps = from_photo ? std::max(1, std::min(steps, (int) std::lround(steps * strength))) : steps;
        // A distilled model (LCM / Lightning) only knows its trained timestep grid: from a photo it runs the last k steps of that grid (t = 999 * k / steps down),
        // not evenly spaced timesteps from the sigma of an arbitrary strength.
        const double photo_sigma = from_photo ? ((lcm || euler) ? sigma_for_strength((float) main_steps / (float) std::max(1, steps)) : sigma_for_strength(strength)) : 0.0;
        latas_npu::SdeKarras sched(main_steps, /*uniform=*/from_photo || schedule == 2 || lcm || euler, photo_sigma, /*ays=*/!from_photo && schedule != 2 && !lcm && !euler);
        sched.lcm = lcm; sched.euler = euler;
        std::mt19937_64 rng(seed + (uint64_t) b);
        std::normal_distribution<float> normal(0.0f, 1.0f);
        std::vector<float> x(lat_n), noise0(lat_n);
        for (size_t j = 0; j < lat_n; ++j) { noise0[j] = normal(rng); x[j] = (from_photo ? init_latent[j] : 0.0f) + noise0[j] * sched.init_sigma(); }
        const bool keep_faces = from_photo && g_face_keep.size() * 4 == lat_n;
        if (keep_faces) LOGI("SDXL: faces kept (mask on %zu latent positions)", g_face_keep.size());
        std::vector<float> in_f(lat_n), eps_c(lat_n), eps_u(lat_n), noise(lat_n), tmp(lat_n);
        const double t_loop = now_ms();
        // Refine ("restart") passes after the main loop: noise put back into the finished latent up to sigma 1.0 (then lower for later
        // passes), denoised again in a few evenly spaced steps: cleans leftovers and sharpens fine detail. Counted in the progress.
        const int r_steps = refine_steps > 0 ? std::max(1, std::min(refine_steps, 6)) : 0;
        const int r_passes = refine_steps > 0 ? std::max(1, std::min(refine_passes, 4)) : 0;
        // A distilled model (LCM / Lightning) only knows the timesteps it was trained on (999, 874 ... 124 for 8 steps): a refine pass re-noises the picture to
        // the start of the TAIL of that grid and runs its last k steps (k = 4, 3, 2, 1 for successive passes), instead of the generic evenly spaced restart from
        // sigma 1.0 that left such a model over-sharp and over-saturated (4 passes at x5). Each pass is gentler than the one before.
        const bool distilled = lcm || euler;
        auto refine_k = [&](int pass) { return distilled ? std::max(1, std::min(r_steps, std::max(1, steps / 2)) - pass) : r_steps; };
        int refine_total = 0;
        for (int p = 0; p < r_passes; ++p) refine_total += refine_k(p);
        const int total_steps = main_steps + refine_total;
        int done_steps = 0;
        auto denoise = [&](const latas_npu::SdeKarras & sc, int n_steps) {
        latas_npu::SdeKarras::State state;
        for (int i = 0; i < n_steps && err.empty(); ++i, ++done_steps) {
            latas_progress::set(latas_progress::SAMPLING, done_steps, total_steps, done_steps > 0 ? (float) ((now_ms() - t_loop) / 1000.0 / done_steps) : 0.0f);
            const float sigma = sc.sigmas[i], c_in = 1.0f / std::sqrt(sigma * sigma + 1.0f);
            for (size_t j = 0; j < lat_n; ++j) in_f[j] = x[j] * c_in;
            QTensor lat_t = {quantized(lat, in_f), lat};
            const float t = sc.timesteps[i];
            QTensor ts_t = {quantized(ts, std::vector<float>{t}), ts};
            for (int k = 0; k < (cfg ? 2 : 1) && err.empty(); ++k) {
                Tensors tn;
                tn["latent"] = lat_t;
                tn["timestep"] = ts_t;
                tn["text_embeds"] = pooled_q[k];
                tn["time_ids"] = time_q;
                for (int p = 0; p < 3 && err.empty(); ++p) {
                    tn["text_emb"] = text_q[p][k];
                    err = run_named(rt, u[p], tn);
                }
                if (!err.empty()) break;
                const QTensor & e = tn["noise_pred"];
                e.spec->dequantize(e.q->data(), k == 0 ? eps_c.data() : eps_u.data());
            }
            if (!err.empty()) break;
            if (cfg) for (size_t j = 0; j < lat_n; ++j) eps_c[j] = eps_u[j] + guidance * (eps_c[j] - eps_u[j]);
            if (i + 1 < n_steps) for (auto & v : noise) v = normal(rng);
            sc.step(i, eps_c.data(), x.data(), state, noise.data(), lat_n);
            if (keep_faces && i < face_pin_steps(n_steps)) {
                const float sn = sc.sigmas[i + 1];
                for (size_t j = 0; j < lat_n; ++j) { const float m = g_face_keep[j / 4]; if (m > 0.0f) x[j] = x[j] * (1.0f - m) + m * (init_latent[j] + noise0[j] * sn); }
            }
        }
        };
        denoise(sched, main_steps);
        for (int pass = 0; pass < r_passes && err.empty(); ++pass) {
            const int k = refine_k(pass);
            const double hi = distilled ? sigma_for_strength((float) k / (float) std::max(1, steps))
                                        : (r_passes <= 1 ? 1.0 : 1.0 - 0.5 * pass / (r_passes - 1));
            latas_npu::SdeKarras again(k, /*uniform=*/true, hi);
            again.lcm = lcm; again.euler = euler;
            for (auto & v : x) v += normal(rng) * again.init_sigma();
            denoise(again, k);
        }
        LOGI("SDXL: %d steps%s (+ %d refine) in %.1fs", main_steps, from_photo ? " from the photo" : "", refine_total, (now_ms() - t_loop) / 1000.0);
        if (err.empty()) xs.push_back(std::move(x));
        }
        for (auto & g : u) rt.free_graph(g);
    }
    if (!err.empty()) { img.error = err; LOGE("%s", err.c_str()); return {img}; }
    const double t_unet = now_ms();

    std::vector<Image> imgs;
    // ---- 3. Decode (the graph divides by the 0.13025 scaling factor itself).
    latas_progress::set(latas_progress::DECODING);
    {
        Graph vae;
        err = rt.load(model_dir + "/vae.bin", vae);
        const TensorSpec * v_in = vae.inputs.size() == 1 ? vae.inputs[0].get() : nullptr;
        const TensorSpec * v_out = vae.outputs.size() == 1 ? vae.outputs[0].get() : nullptr;
        if (err.empty() && !(v_in && v_out && v_in->elements == (size_t) LAT * LAT * 4 && sixteen_bit(v_in) &&
                             sixteen_bit(v_out) && v_out->dims.size() == 4 && v_out->dims[1] == (uint32_t) RES &&
                             v_out->dims[2] == (uint32_t) RES && v_out->dims[3] == 3)) {
            err = lt("the NPU VAE does not have the expected shape (SDXL 768 px); check the LATAS_NPU log", "el VAE NPU no tiene la forma esperada (SDXL 768 px); revisa el log LATAS_NPU");
        }
        for (size_t bi = 0; bi < xs.size() && err.empty(); ++bi) {
            std::vector<uint16_t> lat_v(v_in->elements), pix_q(v_out->elements);
            v_in->quantize(xs[bi].data(), lat_v.data());
            err = rt.execute(vae, {lat_v.data()}, {pix_q.data()});
            if (err.empty()) {
                Image one;
                one.height = (int) v_out->dims[1];
                one.width = (int) v_out->dims[2];
                one.rgb.resize(v_out->elements);
                std::vector<float> pix(v_out->elements);
                v_out->dequantize(pix_q.data(), pix.data());
                for (size_t j = 0; j < pix.size(); ++j) {
                    one.rgb[j] = (uint8_t) std::lround(std::min(1.0f, std::max(0.0f, pix[j])) * 255.0f);
                }
                imgs.push_back(std::move(one));
            }
        }
        rt.free_graph(vae);
    }
    if (!err.empty()) { img.error = err; LOGE("%s", err.c_str()); return {img}; }
    const double t_end = now_ms();
    LOGI("NPU timing (SDXL): text %.1fs, %d steps %.1fs (%.2fs/step), decode %.1fs, total %.1fs",
         (t_text - t_start) / 1000.0, steps, (t_unet - t_text) / 1000.0, (t_unet - t_text) / 1000.0 / steps,
         (t_end - t_unet) / 1000.0, (t_end - t_start) / 1000.0);
    return imgs;
}

Image generate_xl(const std::string & model_dir, const std::string & lib_dir, const std::string & prompt,
                  const std::string & negative_prompt, int steps, float guidance, uint64_t seed, bool keep_loaded,
                  int refine_steps, int refine_passes, int schedule,
                  const std::string & init_encoder_model, const std::vector<uint8_t> * init_rgb, float strength) {
    std::vector<Image> v = generate_xl_many(model_dir, lib_dir, prompt, negative_prompt, steps, guidance, seed, keep_loaded,
                                            refine_steps, refine_passes, schedule, 1, init_encoder_model, init_rgb, strength);
    if (v.empty()) { Image img; img.error = lt("the NPU returned no picture", "el NPU no devolvió ninguna imagen"); return img; }
    return std::move(v[0]);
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
               float strength,
               bool keep_loaded,
               int schedule) {
    Image img;
    if (sd_version == 3) {  // SDXL (DreamShaper XL Turbo, 768 px): six binaries, see generate_xl
        img = generate_xl(model_dir, lib_dir, prompt, negative_prompt, steps, guidance, seed, keep_loaded && init_rgb.empty(),
                          refine_steps, refine_passes, schedule, init_encoder_model, &init_rgb, strength);
        if (img.error.empty() && !upscaler_model.empty() && upscale_to > img.width) {
            latas_progress::set(latas_progress::UPSCALING);
            // x4 then one halving = x2 of the picture's own size: 768 -> 1536 px, 1024 -> 2048 px (the 1024 / 2048 targets of the
            // 512 px models do not fit).
            const std::string uerr = upscale_image(lib_dir, upscaler_model, img.rgb, img.width, img.height, img.width * 2, texture_strength(model_dir));
            if (!uerr.empty()) LOGW("upscale skipped: %s", uerr.c_str());
        }
        return img;
    }
    const bool v2 = sd_version == 2;  // SD 2.1: 1024-d text embeddings, DDIM with v-prediction
    const double t_start = now_ms();
    steps = std::max(1, std::min(steps, 50));

    // The runtime, the networks and the embeddings stay loaded between the pictures of a request (keep_loaded). Starting from a
    // photo loads the VAE encoder next to the networks, so it uses a private, throw-away session instead (and frees the kept one).
    const bool use_session = init_encoder_model.empty();
    SdSession local_session;
    if (!use_session) g_sd_session.reset();
    SdSession & S = use_session ? g_sd_session : local_session;
    const std::string session_key = model_dir + "|" + lib_dir + "|" + std::to_string(sd_version);
    if (S.loaded && S.key != session_key) S.reset();
    bool keep = false;   // set at the end of a good picture when more follow
    struct Finish { SdSession & s; bool & keep; ~Finish() { if (!keep) s.reset(); } } finish{S, keep};

    std::string err;
    if (!S.rt) {
        S.rt = std::make_unique<Runtime>();
        err = S.rt->init(lib_dir);
        if (!err.empty()) { img.error = err; return img; }
    }
    Runtime & rt = *S.rt;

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
                err = lt("the NPU image encoder does not have the expected shape (512x512 -> 64x64x4)", "el codificador de imagen del NPU no tiene la forma esperada (512x512 -> 64x64x4)");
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

    Graph & te = S.te;
    Graph & unet = S.unet;
    Graph & vae = S.vae;
    if (S.loaded) latas_progress::set(latas_progress::ENCODING);   // kept from the previous picture: nothing to load
    if (!S.loaded) {
        if ((err = rt.load(model_dir + "/text_encoder.bin", te)).empty() &&
            (err = rt.load(model_dir + "/unet.bin", unet)).empty()) {
            err = rt.load(model_dir + "/vae.bin", vae);
        }
        if (!err.empty()) {
            img.error = err;
            return img;   // `finish` frees whatever was loaded
        }
        S.loaded = true;
        S.key = session_key;
    }
    const double t_loaded = now_ms();
    LOGI("models %s in %.1fs", S.has_emb ? "kept from the previous picture" : "loaded", (t_loaded - t_start) / 1000.0);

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
        img.error = v2 ? lt("the downloaded model is not SD 2.1 (text embeddings of ", "el modelo descargado no es SD 2.1 (embeddings de texto de ") + std::to_string(dim) + ")"
                       : lt("the downloaded model is not SD 1.5 (text embeddings of ", "el modelo descargado no es SD 1.5 (embeddings de texto de ") + std::to_string(dim) + ")";
    } else if (te.inputs.size() != 1 || te.inputs[0]->elements != 77 || !te_out || te_out->elements != 77 * dim ||
        unet.inputs.size() != 3 || !u_lat || !u_t || !u_emb || !u_out || u_out->elements != 64 * 64 * 4 ||
        !v_in || v_in->elements != 64 * 64 * 4 || !v_out || v_out->dims.size() != 4 || v_out->dims[3] != 3) {
        img.error = lt("the NPU model does not have the expected shape (512x512); check the LATAS_NPU log", "el modelo NPU no tiene la forma esperada (512x512); revisa el log LATAS_NPU");
    } else if (base(te.inputs[0]->desc).dataType != QNN_DATATYPE_INT_32 ||
               !te_out->quantized || !u_lat->quantized || !u_t->quantized || !u_emb->quantized ||
               !u_out->quantized || !v_in->quantized || !v_out->quantized ||
               type_size(base(u_lat->desc).dataType) != 2 || type_size(base(v_out->desc).dataType) != 2) {
        img.error = lt("unsupported tensor types (w8a16 from Qualcomm AI Hub expected)", "tipos de tensor no soportados (se espera w8a16 de Qualcomm AI Hub)");
    }

    if (img.error.empty()) {
        // 1. Text: conditional and unconditional embeddings, requantized for the UNet input.
        CLIPTokenizer tok;
        std::vector<uint16_t> (&emb_q)[2] = S.emb_q;
        // The same prompt and negative prompt as the previous picture (--n): its embeddings are already there.
        const bool emb_cached = S.has_emb && S.prompt == prompt && S.negative == negative_prompt;
        const std::string texts[2] = {prompt, negative_prompt};
        std::vector<uint16_t> te_buf(77 * dim);
        std::vector<float> emb_f(77 * dim);
        for (int k = 0; k < 2 && !emb_cached && img.error.empty(); ++k) {
            std::vector<int32_t> ids = clip_tokens(tok, texts[k], v2 ? 0 : 49407);
            img.error = rt.execute(te, {ids.data()}, {te_buf.data()});
            if (!img.error.empty()) break;
            te_out->dequantize(te_buf.data(), emb_f.data());
            emb_q[k].resize(77 * dim);
            u_emb->quantize(emb_f.data(), emb_q[k].data());
        }
        if (!emb_cached && img.error.empty()) { S.has_emb = true; S.prompt = prompt; S.negative = negative_prompt; }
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
        std::vector<float> x(n), in_f(n), eps_c(n), eps_u(n), noise0(n);
        for (size_t j = 0; j < n; ++j) { noise0[j] = normal(rng); x[j] = (from_photo ? init_latent[j] : 0.0f) + noise0[j] * sched.init_sigma; }
        const bool keep_faces = from_photo && g_face_keep.size() * 4 == n;
        if (keep_faces) LOGI("faces kept (mask on %zu latent positions)", g_face_keep.size());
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
                if (keep_faces && i < face_pin_steps(count)) {
                    const float sn = sd.sigmas[i + 1];
                    for (size_t j = 0; j < n; ++j) { const float m = g_face_keep[j / 4]; if (m > 0.0f) x[j] = x[j] * (1.0f - m) + m * (init_latent[j] + noise0[j] * sn); }
                }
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

    // More pictures follow and this one went well: keep the networks (and the runtime) for them; otherwise free the
    // networks now (the upscaler below needs the NPU memory) and the runtime when this function returns (`finish`).
    keep = keep_loaded && use_session && img.error.empty();
    if (!keep) S.reset_graphs();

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

// SDXL (NPU XL): count pictures in one call (see generate_xl_many); every picture gets the Real-ESRGAN upscale when asked.
std::vector<Image> generate_many(const std::string & model_dir,
                                 const std::string & lib_dir,
                                 const std::string & prompt,
                                 const std::string & negative_prompt,
                                 int steps,
                                 float guidance,
                                 uint64_t seed,
                                 const std::string & upscaler_model,
                                 int upscale_to,
                                 int count,
                                 int refine_steps,
                                 int refine_passes,
                                 int schedule) {
    steps = std::max(1, std::min(steps, 20));
    std::vector<Image> out = generate_xl_many(model_dir, lib_dir, prompt, negative_prompt, steps, guidance, seed, false,
                                                refine_steps, refine_passes, schedule, std::max(1, count));
    for (Image & img : out) {
        if (img.error.empty() && !upscaler_model.empty() && upscale_to > img.width) {
            latas_progress::set(latas_progress::UPSCALING);
            const std::string uerr = upscale_image(lib_dir, upscaler_model, img.rgb, img.width, img.height, img.width * 2, texture_strength(model_dir));
            if (!uerr.empty()) LOGW("upscale skipped: %s", uerr.c_str());
        }
    }
    return out;
}

}  // namespace latas_npu

#endif  // LATAS_HAS_QNN
