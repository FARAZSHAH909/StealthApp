#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <camera/NdkCameraManager.h>
#include <camera/NdkCameraDevice.h>
#include <camera/NdkCameraCaptureSession.h>
#include <camera/NdkCameraMetadata.h>
#include <camera/NdkCaptureRequest.h>

#include <atomic>
#include <mutex>
#include <string>

#define LOG_TAG "KernelCameraNDK"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex gMutex;
ACameraManager* gCameraManager = nullptr;
ACameraDevice* gCameraDevice = nullptr;
ACameraCaptureSession* gCaptureSession = nullptr;
ACaptureRequest* gCaptureRequest = nullptr;
ACameraOutputTarget* gOutputTarget = nullptr;
ACaptureSessionOutput* gSessionOutput = nullptr;
ACaptureSessionOutputContainer* gOutputContainer = nullptr;
ANativeWindow* gPreviewWindow = nullptr;

std::string gActiveCameraId;
std::string gActiveLensName = "Unknown";
std::atomic<bool> gIsStreaming{false};

// Detect CPU ABI at compile time so the UI can display exact native architecture
const char* detectAbiName() {
#if defined(__aarch64__)
    return "arm64-v8a";
#elif defined(__arm__)
    return "armeabi-v7a";
#elif defined(__x86_64__)
    return "x86_64";
#elif defined(__i386__)
    return "x86";
#else
    return "unknown";
#endif
}

// Forward declarations for C++ Camera HAL callbacks
void onDeviceDisconnected(void* /*context*/, ACameraDevice* device) {
    LOGI("Camera HAL device disconnected: %p", device);
    gIsStreaming = false;
}

void onDeviceError(void* /*context*/, ACameraDevice* /*device*/, int error) {
    LOGE("Camera HAL device error code: %d", error);
    gIsStreaming = false;
}

void onSessionClosed(void* /*context*/, ACameraCaptureSession* /*session*/) {
    LOGI("Camera HAL capture session closed");
}

void onSessionReady(void* /*context*/, ACameraCaptureSession* /*session*/) {
    LOGI("Camera HAL capture session ready");
}

void onSessionActive(void* /*context*/, ACameraCaptureSession* /*session*/) {
    LOGI("Camera HAL capture session active (frames streaming)");
}

ACameraDevice_StateCallbacks gDeviceCallbacks = {
    .context = nullptr,
    .onDisconnected = onDeviceDisconnected,
    .onError = onDeviceError,
};

ACameraCaptureSession_stateCallbacks gSessionCallbacks = {
    .context = nullptr,
    .onClosed = onSessionClosed,
    .onReady = onSessionReady,
    .onActive = onSessionActive,
};

void releaseCameraLocked() {
    gIsStreaming = false;

    if (gCaptureSession != nullptr) {
        ACameraCaptureSession_stopRepeating(gCaptureSession);
        ACameraCaptureSession_close(gCaptureSession);
        gCaptureSession = nullptr;
    }
    if (gCaptureRequest != nullptr) {
        ACaptureRequest_free(gCaptureRequest);
        gCaptureRequest = nullptr;
    }
    if (gOutputContainer != nullptr) {
        if (gSessionOutput != nullptr) {
            ACaptureSessionOutputContainer_remove(gOutputContainer, gSessionOutput);
        }
        ACaptureSessionOutputContainer_free(gOutputContainer);
        gOutputContainer = nullptr;
    }
    if (gOutputTarget != nullptr) {
        ACameraOutputTarget_free(gOutputTarget);
        gOutputTarget = nullptr;
    }
    if (gSessionOutput != nullptr) {
        ACaptureSessionOutput_free(gSessionOutput);
        gSessionOutput = nullptr;
    }
    if (gCameraDevice != nullptr) {
        ACameraDevice_close(gCameraDevice);
        gCameraDevice = nullptr;
    }
    if (gCameraManager != nullptr) {
        ACameraManager_delete(gCameraManager);
        gCameraManager = nullptr;
    }
    if (gPreviewWindow != nullptr) {
        ANativeWindow_release(gPreviewWindow);
        gPreviewWindow = nullptr;
    }
}

// Finds first Back or Front camera lens exposed by Android Camera HAL
std::string selectCameraId(ACameraManager* mgr, bool useFrontCamera, std::string& outLensName) {
    ACameraIdList* idList = nullptr;
    if (ACameraManager_getCameraIdList(mgr, &idList) != ACAMERA_OK || idList == nullptr) {
        return "";
    }

    int targetFacing = useFrontCamera ? ACAMERA_LENS_FACING_FRONT : ACAMERA_LENS_FACING_BACK;
    std::string fallbackId;
    std::string chosenId;

    for (int i = 0; i < idList->numCameras; ++i) {
        const char* id = idList->cameraIds[i];
        if (fallbackId.empty()) fallbackId = id;

        ACameraMetadata* meta = nullptr;
        if (ACameraManager_getCameraCharacteristics(mgr, id, &meta) != ACAMERA_OK || meta == nullptr) {
            continue;
        }

        ACameraMetadata_const_entry entry{};
        if (ACameraMetadata_getConstEntry(meta, ACAMERA_LENS_FACING, &entry) == ACAMERA_OK &&
            entry.count > 0) {
            int facing = entry.data.u8[0];
            if (facing == targetFacing) {
                chosenId = id;
                outLensName = (facing == ACAMERA_LENS_FACING_FRONT) ? "Front" : "Back";
                ACameraMetadata_free(meta);
                break;
            }
        }
        ACameraMetadata_free(meta);
    }

    ACameraManager_deleteCameraIdList(idList);

    if (chosenId.empty() && !fallbackId.empty()) {
        chosenId = fallbackId;
        outLensName = "Default";
    }
    return chosenId;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_KernelCameraActivity_nativeStartCamera(
        JNIEnv* env,
        jobject /*thiz*/,
        jobject surface,
        jboolean useFrontCamera) {
    std::lock_guard<std::mutex> lock(gMutex);
    releaseCameraLocked();

    if (surface == nullptr) {
        return env->NewStringUTF("ERROR: Preview Surface is null");
    }

    // 1. Acquire ANativeWindow handle straight from SurfaceView
    gPreviewWindow = ANativeWindow_fromSurface(env, surface);
    if (gPreviewWindow == nullptr) {
        return env->NewStringUTF("ERROR: ANativeWindow_fromSurface failed");
    }
    ANativeWindow_acquire(gPreviewWindow);

    // 2. Create Camera2 NDK Manager (talks to Android Camera Service / HAL)
    gCameraManager = ACameraManager_create();
    if (gCameraManager == nullptr) {
        releaseCameraLocked();
        return env->NewStringUTF("ERROR: ACameraManager_create failed");
    }

    // 3. Pick requested lens (Back / Front)
    gActiveLensName = "Unknown";
    gActiveCameraId = selectCameraId(gCameraManager, useFrontCamera == JNI_TRUE, gActiveLensName);
    if (gActiveCameraId.empty()) {
        releaseCameraLocked();
        return env->NewStringUTF("ERROR: No camera lens reported by HAL");
    }

    // 4. Open camera hardware device via HAL
    camera_status_t status = ACameraManager_openCamera(
            gCameraManager,
            gActiveCameraId.c_str(),
            &gDeviceCallbacks,
            &gCameraDevice);
    if (status != ACAMERA_OK || gCameraDevice == nullptr) {
        std::string msg = "ERROR: openCamera failed (code " + std::to_string(status) + ")";
        releaseCameraLocked();
        return env->NewStringUTF(msg.c_str());
    }

    // 5. Build native preview capture request
    status = ACameraDevice_createCaptureRequest(
            gCameraDevice,
            TEMPLATE_PREVIEW,
            &gCaptureRequest);
    if (status != ACAMERA_OK || gCaptureRequest == nullptr) {
        releaseCameraLocked();
        return env->NewStringUTF("ERROR: createCaptureRequest failed");
    }

    // 6. Bind ANativeWindow surface as capture target
    status = ACameraOutputTarget_create(gPreviewWindow, &gOutputTarget);
    if (status != ACAMERA_OK || gOutputTarget == nullptr) {
        releaseCameraLocked();
        return env->NewStringUTF("ERROR: ACameraOutputTarget_create failed");
    }
    ACaptureRequest_addTarget(gCaptureRequest, gOutputTarget);

    // 7. Create output container & HAL capture session
    status = ACaptureSessionOutputContainer_create(&gOutputContainer);
    if (status != ACAMERA_OK) {
        releaseCameraLocked();
        return env->NewStringUTF("ERROR: OutputContainer create failed");
    }
    status = ACaptureSessionOutput_create(gPreviewWindow, &gSessionOutput);
    if (status != ACAMERA_OK) {
        releaseCameraLocked();
        return env->NewStringUTF("ERROR: SessionOutput create failed");
    }
    ACaptureSessionOutputContainer_add(gOutputContainer, gSessionOutput);

    status = ACameraDevice_createCaptureSession(
            gCameraDevice,
            gOutputContainer,
            &gSessionCallbacks,
            &gCaptureSession);
    if (status != ACAMERA_OK || gCaptureSession == nullptr) {
        std::string msg = "ERROR: createCaptureSession failed (code " + std::to_string(status) + ")";
        releaseCameraLocked();
        return env->NewStringUTF(msg.c_str());
    }

    // 8. Start continuous hardware preview frames directly to ANativeWindow
    status = ACameraCaptureSession_setRepeatingRequest(
            gCaptureSession,
            nullptr,
            1,
            &gCaptureRequest,
            nullptr);
    if (status != ACAMERA_OK) {
        std::string msg = "ERROR: setRepeatingRequest failed (code " + std::to_string(status) + ")";
        releaseCameraLocked();
        return env->NewStringUTF(msg.c_str());
    }

    gIsStreaming = true;
    std::string okMsg = "LIVE | C++ NDK Camera2 | Lens: " + gActiveLensName +
            " (ID " + gActiveCameraId + ") | ABI: " + detectAbiName();
    LOGI("%s", okMsg.c_str());
    return env->NewStringUTF(okMsg.c_str());
}

JNIEXPORT void JNICALL
Java_com_notrack_stealth_kernel_KernelCameraActivity_nativeStopCamera(
        JNIEnv* /*env*/,
        jobject /*thiz*/) {
    std::lock_guard<std::mutex> lock(gMutex);
    releaseCameraLocked();
    LOGI("Camera HAL handles released cleanly");
}

JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_KernelCameraActivity_nativeGetHardwareInfo(
        JNIEnv* env,
        jobject /*thiz*/) {
    std::string info = std::string("ABI: ") + detectAbiName() +
            " | Active: " + (gIsStreaming ? "YES" : "NO") +
            " | Lens: " + gActiveLensName +
            (gActiveCameraId.empty() ? "" : " (ID " + gActiveCameraId + ")");
    return env->NewStringUTF(info.c_str());
}

} // extern "C"
