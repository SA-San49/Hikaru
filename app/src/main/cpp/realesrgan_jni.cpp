#include <jni.h>
#include <android/asset_manager_jni.h>
#include <android/bitmap.h>
#include <android/log.h>

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "gpu.h"
#include "mat.h"
#include "net.h"
#include "option.h"
#include "pipelinecache.h"

#define LOG_TAG "HikaruRealESRGAN"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr const char* kParamX2 = "models/realesrgan/realesr-animevideov3-x2.param";
constexpr const char* kParamX4 = "models/realesrgan/realesr-animevideov3-x4.param";
constexpr const char* kModelBin = "models/realesrgan/realesr-animevideov3.bin";

constexpr int kLowEndGpuScoreThreshold = 30;
constexpr int kTileSizeLowEnd = 384;
constexpr int kTileSizeStandard = 512;
constexpr int kTileSizeFallback = 192;
constexpr int kTileOverlap = 12;
constexpr int kWarmupInputSize = 16;

std::mutex g_init_mutex;
std::mutex g_infer_mutex;
std::mutex g_error_mutex;

bool g_initialized = false;
bool g_vulkan_ready = false;
int g_gpu_rough_score = 0;
std::string g_gpu_name;
std::string g_last_error;

ncnn::VulkanDevice* g_vkdev = nullptr;
ncnn::PipelineCache* g_pipeline_cache = nullptr;
ncnn::Net* g_net_x2 = nullptr;
ncnn::Net* g_net_x4 = nullptr;

void setLastError(const std::string& msg) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = msg;
}

std::string getLastError() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

struct BitmapLockGuard {
    JNIEnv* env = nullptr;
    jobject bitmap = nullptr;
    void* pixels = nullptr;
    bool locked = false;

    bool lock(JNIEnv* jniEnv, jobject bmp, AndroidBitmapInfo* outInfo) {
        env = jniEnv;
        bitmap = bmp;
        if (AndroidBitmap_getInfo(env, bitmap, outInfo) != ANDROID_BITMAP_RESULT_SUCCESS) {
            setLastError("AndroidBitmap_getInfo failed");
            return false;
        }
        if (outInfo->format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
            setLastError("Bitmap format is not RGBA_8888");
            return false;
        }
        if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || pixels == nullptr) {
            pixels = nullptr;
            setLastError("AndroidBitmap_lockPixels failed");
            return false;
        }
        locked = true;
        return true;
    }

    ~BitmapLockGuard() {
        if (locked && env != nullptr && bitmap != nullptr) {
            AndroidBitmap_unlockPixels(env, bitmap);
        }
    }
};

struct VkAllocatorGuard {
    const ncnn::VulkanDevice* vkdev = nullptr;
    ncnn::VkAllocator* blob = nullptr;
    ncnn::VkAllocator* staging = nullptr;

    explicit VkAllocatorGuard(const ncnn::VulkanDevice* device) : vkdev(device) {
        if (vkdev != nullptr) {
            blob = vkdev->acquire_blob_allocator();
            staging = vkdev->acquire_staging_allocator();
        }
    }

    ~VkAllocatorGuard() {
        if (vkdev != nullptr) {
            if (staging != nullptr) {
                vkdev->reclaim_staging_allocator(staging);
            }
            if (blob != nullptr) {
                vkdev->reclaim_blob_allocator(blob);
            }
        }
    }
};

ncnn::Net* loadNetwork(
    AAssetManager* mgr,
    const char* paramPath,
    const char* binPath,
    const ncnn::Option& opt,
    ncnn::VulkanDevice* vkdev
) {
    ncnn::Net* net = new ncnn::Net();
    net->opt = opt;
    net->set_vulkan_device(vkdev);

    const int paramRc = net->load_param(mgr, paramPath);
    if (paramRc != 0) {
        LOGE("Failed to load param %s (rc=%d)", paramPath, paramRc);
        setLastError(std::string("load_param failed: ") + paramPath);
        delete net;
        return nullptr;
    }
    const int binRc = net->load_model(mgr, binPath);
    if (binRc != 0) {
        LOGE("Failed to load model bin %s (rc=%d)", binPath, binRc);
        setLastError(std::string("load_model failed: ") + binPath);
        delete net;
        return nullptr;
    }
    return net;
}

bool runInferenceOnTile(
    const ncnn::Net* net,
    ncnn::VkAllocator* blobAlloc,
    ncnn::VkAllocator* stagingAlloc,
    const ncnn::Mat& inTile,
    ncnn::Mat& outTile
) {
    const float normVals[3] = {1.0f / 255.0f, 1.0f / 255.0f, 1.0f / 255.0f};
    const float denormVals[3] = {255.0f, 255.0f, 255.0f};

    ncnn::Mat normalized = inTile;
    normalized.substract_mean_normalize(nullptr, normVals);

    ncnn::Extractor ex = net->create_extractor();
    ex.set_blob_vkallocator(blobAlloc);
    ex.set_workspace_vkallocator(blobAlloc);
    ex.set_staging_vkallocator(stagingAlloc);

    const int inRc = ex.input("data", normalized);
    if (inRc != 0) {
        setLastError("ncnn ex.input(data) failed (" + std::to_string(inRc) + ")");
        return false;
    }
    const int outRc = ex.extract("output", outTile);
    if (outRc != 0) {
        setLastError("ncnn ex.extract(output) failed (" + std::to_string(outRc) + ")");
        return false;
    }
    if (outTile.empty() || outTile.c != 3) {
        setLastError("ncnn output blob invalid shape");
        return false;
    }
    outTile.substract_mean_normalize(nullptr, denormVals);
    return true;
}

bool hasTransparentPixels(const unsigned char* srcRgba, int w, int h, uint32_t stride) {
    for (int y = 0; y < h; ++y) {
        const unsigned char* row = srcRgba + static_cast<size_t>(y) * stride;
        for (int x = 0; x < w; ++x) {
            if (row[x * 4 + 3] != 255) {
                return true;
            }
        }
    }
    return false;
}

void resizeAlphaBilinear(
    const unsigned char* srcRgba,
    int srcW,
    int srcH,
    uint32_t srcStride,
    unsigned char* dstRgba,
    int dstW,
    int dstH,
    uint32_t dstStride
) {
    const float scaleX = static_cast<float>(srcW) / static_cast<float>(dstW);
    const float scaleY = static_cast<float>(srcH) / static_cast<float>(dstH);

    for (int dy = 0; dy < dstH; ++dy) {
        const float sy = std::clamp((dy + 0.5f) * scaleY - 0.5f, 0.0f, static_cast<float>(srcH - 1));
        const int y0 = static_cast<int>(std::floor(sy));
        const int y1 = std::min(y0 + 1, srcH - 1);
        const float wy = sy - static_cast<float>(y0);

        const unsigned char* row0 = srcRgba + static_cast<size_t>(y0) * srcStride;
        const unsigned char* row1 = srcRgba + static_cast<size_t>(y1) * srcStride;
        unsigned char* dstRow = dstRgba + static_cast<size_t>(dy) * dstStride;

        for (int dx = 0; dx < dstW; ++dx) {
            const float sx = std::clamp((dx + 0.5f) * scaleX - 0.5f, 0.0f, static_cast<float>(srcW - 1));
            const int x0 = static_cast<int>(std::floor(sx));
            const int x1 = std::min(x0 + 1, srcW - 1);
            const float wx = sx - static_cast<float>(x0);

            const float a00 = static_cast<float>(row0[x0 * 4 + 3]);
            const float a10 = static_cast<float>(row0[x1 * 4 + 3]);
            const float a01 = static_cast<float>(row1[x0 * 4 + 3]);
            const float a11 = static_cast<float>(row1[x1 * 4 + 3]);

            const float top = a00 + (a10 - a00) * wx;
            const float bot = a01 + (a11 - a01) * wx;
            const int alpha = static_cast<int>(std::lround(top + (bot - top) * wy));
            dstRow[dx * 4 + 3] = static_cast<unsigned char>(std::clamp(alpha, 0, 255));
        }
    }
}

void warmupSingleNet(const ncnn::Net* net) {
    if (net == nullptr || g_vkdev == nullptr) {
        return;
    }
    VkAllocatorGuard allocGuard(g_vkdev);
    if (allocGuard.blob == nullptr || allocGuard.staging == nullptr) {
        return;
    }
    ncnn::Mat dummy(kWarmupInputSize, kWarmupInputSize, 3);
    dummy.fill(0.5f);

    ncnn::Extractor ex = net->create_extractor();
    ex.set_blob_vkallocator(allocGuard.blob);
    ex.set_workspace_vkallocator(allocGuard.blob);
    ex.set_staging_vkallocator(allocGuard.staging);
    if (ex.input("data", dummy) == 0) {
        ncnn::Mat out;
        ex.extract("output", out);
    }
}

int estimateGpuScore(const ncnn::GpuInfo& info) {
    int score = 0;
    if (info.type() == 0) {
        score += 30;
    }
    if (info.support_fp16_packed() && info.support_fp16_storage()) {
        score += 10;
    }
    if (info.support_fp16_arithmetic() && !info.bug_implicit_fp16_arithmetic()) {
        score += 20;
    }
    if (info.max_workgroup_invocations() >= 1024) {
        score += 10;
    }
    const char* name = info.device_name();
    if (name != nullptr) {
        const std::string devName(name);
        if (devName.find("610") != std::string::npos ||
            devName.find("612") != std::string::npos ||
            devName.find("616") != std::string::npos ||
            devName.find("618") != std::string::npos ||
            devName.find("Adreno (TM) 5") != std::string::npos ||
            devName.find("Mali-G5") != std::string::npos ||
            devName.find("PowerVR") != std::string::npos) {
            score = std::min(score, 20);
        }
    }
    return score;
}

bool executeUpscaleWithTileSize(
    const ncnn::Net* net,
    const unsigned char* srcRgba,
    int srcW,
    int srcH,
    uint32_t srcStride,
    unsigned char* dstRgba,
    int dstW,
    int dstH,
    uint32_t dstStride,
    int scale,
    int tileSize
) {
    VkAllocatorGuard allocGuard(g_vkdev);
    if (allocGuard.blob == nullptr || allocGuard.staging == nullptr) {
        setLastError("VkAllocator acquire failed");
        return false;
    }

    if (srcW <= tileSize && srcH <= tileSize) {
        ncnn::Mat inMat = ncnn::Mat::from_pixels(
            srcRgba,
            ncnn::Mat::PIXEL_RGBA2RGB,
            srcW,
            srcH,
            static_cast<int>(srcStride)
        );
        ncnn::Mat outMat;
        if (!runInferenceOnTile(net, allocGuard.blob, allocGuard.staging, inMat, outMat)) {
            return false;
        }
        if (outMat.w != dstW || outMat.h != dstH) {
            setLastError("Unexpected Real-ESRGAN output dimensions");
            return false;
        }
        outMat.to_pixels(dstRgba, ncnn::Mat::PIXEL_RGB2RGBA, static_cast<int>(dstStride));
        return true;
    }

    const int xTiles = (srcW + tileSize - 1) / tileSize;
    const int yTiles = (srcH + tileSize - 1) / tileSize;
    std::vector<unsigned char> tileRgba;

    for (int yi = 0; yi < yTiles; ++yi) {
        const int inY0 = yi * tileSize;
        const int inY1 = std::min(inY0 + tileSize, srcH);
        const int padY0 = std::max(inY0 - kTileOverlap, 0);
        const int padY1 = std::min(inY1 + kTileOverlap, srcH);
        const int padH = padY1 - padY0;

        for (int xi = 0; xi < xTiles; ++xi) {
            const int inX0 = xi * tileSize;
            const int inX1 = std::min(inX0 + tileSize, srcW);
            const int padX0 = std::max(inX0 - kTileOverlap, 0);
            const int padX1 = std::min(inX1 + kTileOverlap, srcW);
            const int padW = padX1 - padX0;

            ncnn::Mat inTile = ncnn::Mat::from_pixels_roi(
                srcRgba,
                ncnn::Mat::PIXEL_RGBA2RGB,
                srcW,
                srcH,
                static_cast<int>(srcStride),
                padX0,
                padY0,
                padW,
                padH
            );

            ncnn::Mat outTile;
            if (!runInferenceOnTile(net, allocGuard.blob, allocGuard.staging, inTile, outTile)) {
                return false;
            }

            const int outTileW = outTile.w;
            const int outTileH = outTile.h;
            tileRgba.resize(static_cast<size_t>(outTileW) * static_cast<size_t>(outTileH) * 4);
            outTile.to_pixels(tileRgba.data(), ncnn::Mat::PIXEL_RGB2RGBA);

            const int cropX0 = (inX0 - padX0) * scale;
            const int cropY0 = (inY0 - padY0) * scale;
            const int cropW = (inX1 - inX0) * scale;
            const int cropH = (inY1 - inY0) * scale;
            const int dstX0 = inX0 * scale;
            const int dstY0 = inY0 * scale;

            if (cropX0 + cropW > outTileW || cropY0 + cropH > outTileH) {
                setLastError("Tile crop out of bounds");
                return false;
            }

            const size_t copyBytes = static_cast<size_t>(cropW) * 4;
            for (int row = 0; row < cropH; ++row) {
                const unsigned char* srcRow =
                    tileRgba.data() + (static_cast<size_t>(cropY0 + row) * outTileW + cropX0) * 4;
                unsigned char* dstRow =
                    dstRgba + static_cast<size_t>(dstY0 + row) * dstStride + static_cast<size_t>(dstX0) * 4;
                std::memcpy(dstRow, srcRow, copyBytes);
            }
        }
    }
    return true;
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_eu_kanade_tachiyomi_data_coil_RealEsrganNative_nativeInit(
    JNIEnv* env,
    jobject /* thiz */,
    jobject assetManagerObj,
    jstring /* cacheDirPath */
) {
    std::lock_guard<std::mutex> lock(g_init_mutex);
    if (g_initialized) {
        return g_vulkan_ready ? JNI_TRUE : JNI_FALSE;
    }
    g_initialized = true;

    if (assetManagerObj == nullptr) {
        setLastError("AssetManager is null");
        return JNI_FALSE;
    }
    AAssetManager* mgr = AAssetManager_fromJava(env, assetManagerObj);
    if (mgr == nullptr) {
        setLastError("AAssetManager_fromJava returned null");
        return JNI_FALSE;
    }

    if (ncnn::create_gpu_instance() != 0) {
        LOGW("Failed to initialize Vulkan GPU instance");
        setLastError("Vulkan create_gpu_instance failed");
        return JNI_FALSE;
    }

    const int gpuCount = ncnn::get_gpu_count();
    if (gpuCount <= 0) {
        LOGW("No Vulkan GPUs found");
        setLastError("No Vulkan GPUs detected on device");
        ncnn::destroy_gpu_instance();
        return JNI_FALSE;
    }

    int selectedGpu = ncnn::get_default_gpu_index();
    if (selectedGpu < 0 || selectedGpu >= gpuCount) {
        selectedGpu = 0;
    }
    if (ncnn::get_gpu_info(selectedGpu).type() == 3) {
        int hardwareGpu = -1;
        for (int i = 0; i < gpuCount; ++i) {
            if (ncnn::get_gpu_info(i).type() != 3) {
                hardwareGpu = i;
                break;
            }
        }
        if (hardwareGpu < 0) {
            LOGW("Only software/CPU Vulkan driver present");
            setLastError("Only software Vulkan driver present (no hardware GPU)");
            ncnn::destroy_gpu_instance();
            return JNI_FALSE;
        }
        selectedGpu = hardwareGpu;
    }

    const ncnn::GpuInfo& info = ncnn::get_gpu_info(selectedGpu);
    g_vkdev = ncnn::get_gpu_device(selectedGpu);
    if (g_vkdev == nullptr) {
        setLastError("ncnn::get_gpu_device returned null");
        ncnn::destroy_gpu_instance();
        return JNI_FALSE;
    }

    g_gpu_rough_score = estimateGpuScore(info);
    g_gpu_name = info.device_name() != nullptr ? info.device_name() : "Vulkan GPU";

    if (!info.bug_corrupted_online_pipeline_cache()) {
        g_pipeline_cache = new ncnn::PipelineCache(g_vkdev);
    }

    // Match official xinntao/Real-ESRGAN-ncnn-vulkan precision flags:
    // fp16 packed/storage for 2x mobile bandwidth, fp32 arithmetic to preserve crisp residual detail.
    ncnn::Option opt;
    opt.lightmode = true;
    opt.use_vulkan_compute = true;
    opt.use_fp16_packed = info.support_fp16_packed();
    opt.use_fp16_storage = info.support_fp16_storage();
    opt.use_fp16_arithmetic = false;
    opt.use_shader_local_memory = false;
    opt.use_winograd_convolution = true;
    opt.use_sgemm_convolution = true;
    opt.pipeline_cache = g_pipeline_cache;

    g_net_x2 = loadNetwork(mgr, kParamX2, kModelBin, opt, g_vkdev);
    g_net_x4 = loadNetwork(mgr, kParamX4, kModelBin, opt, g_vkdev);

    if (g_net_x2 == nullptr || g_net_x4 == nullptr) {
        delete g_net_x2;
        delete g_net_x4;
        g_net_x2 = nullptr;
        g_net_x4 = nullptr;
        delete g_pipeline_cache;
        g_pipeline_cache = nullptr;
        g_vkdev = nullptr;
        ncnn::destroy_gpu_instance();
        return JNI_FALSE;
    }

    g_vulkan_ready = true;
    setLastError("");
    LOGI(
        "Initialized Real-ESRGAN Vulkan GPU: %s (score=%d, fp16=%d/%d/0)",
        g_gpu_name.c_str(),
        g_gpu_rough_score,
        opt.use_fp16_packed ? 1 : 0,
        opt.use_fp16_storage ? 1 : 0
    );
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_eu_kanade_tachiyomi_data_coil_RealEsrganNative_nativeIsVulkanAvailable(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return g_vulkan_ready ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_eu_kanade_tachiyomi_data_coil_RealEsrganNative_nativeGetGpuRoughScore(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    return static_cast<jint>(g_gpu_rough_score);
}

JNIEXPORT jstring JNICALL
Java_eu_kanade_tachiyomi_data_coil_RealEsrganNative_nativeGetGpuName(
    JNIEnv* env,
    jobject /* thiz */
) {
    return env->NewStringUTF(g_gpu_name.c_str());
}

JNIEXPORT jstring JNICALL
Java_eu_kanade_tachiyomi_data_coil_RealEsrganNative_nativeGetLastError(
    JNIEnv* env,
    jobject /* thiz */
) {
    return env->NewStringUTF(getLastError().c_str());
}

JNIEXPORT jboolean JNICALL
Java_eu_kanade_tachiyomi_data_coil_RealEsrganNative_nativeWarmup(
    JNIEnv* /* env */,
    jobject /* thiz */
) {
    std::lock_guard<std::mutex> lock(g_infer_mutex);
    if (!g_vulkan_ready) {
        return JNI_FALSE;
    }
    warmupSingleNet(g_net_x4);
    warmupSingleNet(g_net_x2);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_eu_kanade_tachiyomi_data_coil_RealEsrganNative_nativeUpscaleBitmap(
    JNIEnv* env,
    jobject /* thiz */,
    jobject srcBitmap,
    jobject dstBitmap,
    jint scale
) {
    if (!g_vulkan_ready || g_vkdev == nullptr || srcBitmap == nullptr || dstBitmap == nullptr) {
        setLastError("Vulkan GPU not initialized");
        return JNI_FALSE;
    }
    if (scale != 2 && scale != 4) {
        setLastError("Unsupported AI scale");
        return JNI_FALSE;
    }
    const ncnn::Net* net = (scale == 2) ? g_net_x2 : g_net_x4;
    if (net == nullptr) {
        setLastError("Real-ESRGAN network not loaded");
        return JNI_FALSE;
    }

    AndroidBitmapInfo srcInfo{};
    AndroidBitmapInfo dstInfo{};
    BitmapLockGuard srcGuard;
    BitmapLockGuard dstGuard;

    if (!srcGuard.lock(env, srcBitmap, &srcInfo) || !dstGuard.lock(env, dstBitmap, &dstInfo)) {
        return JNI_FALSE;
    }

    const int srcW = static_cast<int>(srcInfo.width);
    const int srcH = static_cast<int>(srcInfo.height);
    const int dstW = static_cast<int>(dstInfo.width);
    const int dstH = static_cast<int>(dstInfo.height);

    if (srcW <= 0 || srcH <= 0 || dstW != srcW * scale || dstH != srcH * scale) {
        setLastError("Bitmap dimensions mismatch");
        return JNI_FALSE;
    }

    const unsigned char* srcRgba = static_cast<const unsigned char*>(srcGuard.pixels);
    unsigned char* dstRgba = static_cast<unsigned char*>(dstGuard.pixels);

    const int primaryTileSize = (g_gpu_rough_score < kLowEndGpuScoreThreshold) ? kTileSizeLowEnd : kTileSizeStandard;

    std::lock_guard<std::mutex> inferLock(g_infer_mutex);
    bool ok = executeUpscaleWithTileSize(
        net,
        srcRgba,
        srcW,
        srcH,
        srcInfo.stride,
        dstRgba,
        dstW,
        dstH,
        dstInfo.stride,
        scale,
        primaryTileSize
    );

    if (!ok && (srcW > kTileSizeFallback || srcH > kTileSizeFallback)) {
        LOGW("Primary tile size %d failed (%s); retrying with %d", primaryTileSize, getLastError().c_str(), kTileSizeFallback);
        ok = executeUpscaleWithTileSize(
            net,
            srcRgba,
            srcW,
            srcH,
            srcInfo.stride,
            dstRgba,
            dstW,
            dstH,
            dstInfo.stride,
            scale,
            kTileSizeFallback
        );
    }

    if (!ok) {
        return JNI_FALSE;
    }

    if (hasTransparentPixels(srcRgba, srcW, srcH, srcInfo.stride)) {
        resizeAlphaBilinear(srcRgba, srcW, srcH, srcInfo.stride, dstRgba, dstW, dstH, dstInfo.stride);
    }

    setLastError("");
    return JNI_TRUE;
}

} // extern "C"
