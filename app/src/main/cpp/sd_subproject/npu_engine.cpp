#include "npu_engine.h"

#include <android/log.h>

#define LOG_TAG "LATAS_NPU"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#if !defined(LATAS_HAS_QNN)

namespace latas_npu {
bool compiled_in() { return false; }
Image generate(const std::string &, const std::string &, const std::string &, const std::string &,
               int, float, uint64_t, int) {
    Image img;
    img.error = "esta compilación no incluye el soporte de NPU (falta el SDK QAIRT al compilar)";
    return img;
}
}  // namespace latas_npu

#else  // LATAS_HAS_QNN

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

// diffusers EulerDiscreteScheduler as Qualcomm's pipeline builds it from the SD 1.5
// scheduler config: scaled_linear betas 0.00085..0.012 over 1000 steps, default
// "linspace" timestep spacing (fractional timesteps 999 -> 0), sigmas linearly
// interpolated, initial noise sigma = the largest sigma.
struct Euler {
    std::vector<float> timesteps;  // model timestep per step
    std::vector<float> sigmas;     // one more than timesteps, ending at 0
    float init_sigma = 1.0f;

    explicit Euler(int steps) {
        const int train = 1000;
        std::vector<double> full(train);
        const double b0 = std::sqrt(0.00085), b1 = std::sqrt(0.012);
        double prod = 1.0;
        for (int i = 0; i < train; ++i) {
            const double b = b0 + (b1 - b0) * i / (train - 1);
            prod *= 1.0 - b * b;
            full[i] = std::sqrt((1.0 - prod) / prod);
        }
        for (int i = 0; i < steps; ++i) {
            const double t = steps == 1 ? (train - 1) : (train - 1) * (1.0 - (double) i / (steps - 1));
            const int lo = (int) std::floor(t);
            const int hi = std::min(lo + 1, train - 1);
            const double w = t - lo;
            timesteps.push_back((float) t);
            sigmas.push_back((float) (full[lo] * (1.0 - w) + full[hi] * w));
        }
        sigmas.push_back(0.0f);
        init_sigma = sigmas[0];
    }
};

// diffusers DDIMScheduler as Qualcomm's SD 2.1 pipeline builds it from the model's scheduler
// config: scaled_linear betas 0.00085..0.012, "leading" timestep spacing with steps_offset 1,
// set_alpha_to_one false, eta 0, and **v-prediction** (SD 2.1 at 768 is a v-prediction model).
struct DdimV {
    std::vector<float> timesteps;   // model timestep per step
    std::vector<double> a_t, a_prev;  // alphas_cumprod at t and at the previous timestep

    explicit DdimV(int steps) {
        const int train = 1000;
        std::vector<double> ac(train);
        const double b0 = std::sqrt(0.00085), b1 = std::sqrt(0.012);
        double prod = 1.0;
        for (int i = 0; i < train; ++i) {
            const double b = b0 + (b1 - b0) * i / (train - 1);
            prod *= 1.0 - b * b;
            ac[i] = prod;
        }
        const int ratio = train / steps;
        for (int i = 0; i < steps; ++i) {
            const int t = (steps - 1 - i) * ratio + 1;  // (arange(steps) * ratio)[::-1] + steps_offset
            const int prev = t - ratio;
            timesteps.push_back((float) t);
            a_t.push_back(ac[t]);
            a_prev.push_back(prev >= 0 ? ac[prev] : ac[0]);  // final_alpha_cumprod = alphas_cumprod[0]
        }
    }

    // Replaces x (the sample at step i) by the previous sample, given the model's v prediction.
    void step(int i, const float * v, float * x, size_t n) const {
        const double sa = std::sqrt(a_t[i]), sb = std::sqrt(1.0 - a_t[i]);
        const double pa = std::sqrt(a_prev[i]), pb = std::sqrt(1.0 - a_prev[i]);
        for (size_t j = 0; j < n; ++j) {
            const double orig = sa * x[j] - sb * v[j];  // predicted x0
            const double eps = sa * v[j] + sb * x[j];   // predicted noise
            x[j] = (float) (pa * orig + pb * eps);
        }
    }
};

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

}  // namespace

Image generate(const std::string & model_dir,
               const std::string & lib_dir,
               const std::string & prompt,
               const std::string & negative_prompt,
               int steps,
               float guidance,
               uint64_t seed,
               int sd_version) {
    Image img;
    const bool v2 = sd_version == 2;  // SD 2.1: 1024-d text embeddings, DDIM with v-prediction
    const double t_start = now_ms();
    steps = std::max(1, std::min(steps, 50));

    Runtime rt;
    std::string err = rt.init(lib_dir);
    if (!err.empty()) { img.error = err; return img; }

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
        Euler sched(steps);
        DdimV ddim(steps);
        std::mt19937_64 rng(seed);
        std::normal_distribution<float> normal(0.0f, 1.0f);
        std::vector<float> x(n), in_f(n), eps_c(n), eps_u(n);
        const float init_sigma = v2 ? 1.0f : sched.init_sigma;
        for (auto & v : x) v = normal(rng) * init_sigma;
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

        for (int i = 0; i < steps && img.error.empty(); ++i) {
            const float sigma = v2 ? 0.0f : sched.sigmas[i];
            const float c_in = v2 ? 1.0f : 1.0f / std::sqrt(sigma * sigma + 1.0f);
            for (size_t j = 0; j < n; ++j) in_f[j] = x[j] * c_in;
            u_lat->quantize(in_f.data(), lat_q.data());
            const float t = v2 ? ddim.timesteps[i] : sched.timesteps[i];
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
            if (v2) {
                ddim.step(i, eps_c.data(), x.data(), n);  // eps_c holds the (guided) v prediction
            } else {
                // Euler step on the epsilon prediction: x += eps * (sigma_next - sigma).
                const float dt = sched.sigmas[i + 1] - sigma;
                for (size_t j = 0; j < n; ++j) x[j] += eps_c[j] * dt;
            }
        }
        const double t_unet = now_ms();

        // 3. Decode (the model divides by the 0.18215 scaling factor itself).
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
             v2 ? "2.1" : "1.5", (t_loaded - t_start) / 1000.0, (t_text - t_loaded) / 1000.0, steps, (t_unet - t_text) / 1000.0,
             (t_unet - t_text) / 1000.0 / steps, (t_end - t_unet) / 1000.0, (t_end - t_start) / 1000.0);
    }

    rt.free_graph(te);
    rt.free_graph(unet);
    rt.free_graph(vae);
    if (!img.error.empty()) LOGE("%s", img.error.c_str());
    return img;
}

}  // namespace latas_npu

#endif  // LATAS_HAS_QNN
