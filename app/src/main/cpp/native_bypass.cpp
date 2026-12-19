#include <jni.h>
#include <android/log.h>

#include <fcntl.h>
#include <unistd.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <linux/videodev2.h>
#include <atomic>
#include <mutex>
#include <string>
#include <vector>

#define LOG_TAG "CameraBypassNDK"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// ---- Shared state across JNI calls ----
std::mutex gMutex;
int gFd = -1;                    // /dev/videoN fd
unsigned int gWidth = 640;
unsigned int gHeight = 480;
unsigned int gFourCC = V4L2_PIX_FMT_MJPEG;
std::vector<void*> gBuffers;    // mmap'd ring-buffer pointers
size_t gFrameCount = 0;
std::atomic<bool> gRunning{false};

// Forward decl for the capture loop (runs on a std::thread spawned by start)
void captureLoop();

// Find the first available /dev/videoN node.
// Tries video0, video1, video2, ... up to video7.
// Returns -1 if none found.
int findVideoNode() {
    for (int i = 0; i < 8; ++i) {
        char path[64];
        snprintf(path, sizeof(path), "/dev/video%d", i);
        struct stat st;
        if (stat(path, &st) == 0) {
            LOGI("Found video node: %s (mode=%04o uid=%d gid=%d)",
                 path, st.st_mode & 07777, st.st_uid, st.st_gid);
            return i;
        }
    }
    LOGE("No /dev/video* nodes found (stat failed for all)");
    return -1;
}

} // namespace

extern "C" {

// ------------------------------------------------------------------
// Part 1: The Native Core
//
// This function opens /dev/videoN directly (bypassing Android's
// camera permission layer) and performs V4L2 ioctl calls to grab
// raw frames from the kernel driver.
//
// Returns a status string:
//   "OK"            – frame grab succeeded
//   "BUSY: ..."     – device is busy (EBUSY)
//   "PERM: ..."     – permission denied (EACCES/EPERM)
//   "OPEN: ..."     – open() failed with other errno
//   "IOC: ..."      – an ioctl call failed
// ------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_CameraBypassActivity_nativeOpenDevice(
        JNIEnv* env, jobject /*thiz*/, jint nodeIndex) {

    std::lock_guard<std::mutex> lock(gMutex);

    // Clean up any previous session
    if (gFd >= 0) {
        // Unmap and close previous
        for (size_t i = 0; i < gBuffers.size(); ++i) {
            if (gBuffers[i]) munmap(gBuffers[i], gBuffers[i] ? gWidth * gHeight * 4 : 0);
        }
        gBuffers.clear();
        close(gFd);
        gFd = -1;
    }
    gFrameCount = 0;

    if (nodeIndex < 0) nodeIndex = findVideoNode();
    if (nodeIndex < 0) {
        return env->NewStringUTF("OPEN: no /dev/video* nodes found");
    }

    char path[64];
    snprintf(path, sizeof(path), "/dev/video%d", nodeIndex);

    // ---- 1. open() the device node directly ----
    // This bypasses Android's CameraService and permission checks.
    // On a non-rooted device, this will typically fail with EACCES
    // or EPERM due to SELinux + DAC enforcement.
    gFd = open(path, O_RDWR | O_NONBLOCK);
    if (gFd < 0) {
        int e = errno;
        if (e == EBUSY) {
            std::string msg = std::string("BUSY: ") + path + " is already in use (errno=EBUSY).");
            LOGE("%s", msg.c_str());
            return env->NewStringUTF(msg.c_str());
        }
        if (e == EACCES || e == EPERM) {
            std::string msg = std::string("PERM: ") + path + " access denied (errno=") + std::to_string(e) + "). SELinux/DAC block.";
            LOGE("%s", msg.c_str());
            return env->NewStringUTF(msg.c_str());
        }
        std::string msg = std::string("OPEN: ") + path + " failed, errno=" + std::to_string(e);
        LOGE("%s", msg.c_str());
        return env->NewStringUTF(msg.c_str());
    }

    LOGI("open(%s) succeeded, fd=%d", path, gFd);

    // ---- 2. VIDIOC_QUERYCAP – ask the kernel driver what it supports ----
    struct v4l2_capability cap{};
    if (ioctl(gFd, VIDIOC_QUERYCAP, &cap) < 0) {
        int e = errno;
        std::string msg = std::string("IOC: VIDIOC_QUERYCAP failed, errno=") + std::to_string(e);
        LOGE("%s", msg.c_str());
        close(gFd); gFd = -1;
        return env->NewStringUTF(msg.c_str());
    }
    LOGI("Driver: %s | Card: %s | Bus: %d.%d.%d",
         cap.driver, cap.card, cap.bus_info.major, cap.bus_info.minor, cap.bus_info.subminor);

    // Check if it supports video capture
    if (!(cap.capabilities & V4L2_CAP_VIDEO_CAPTURE)) {
        std::string msg = std::string("IOC: device does not support video capture. caps=0x") + std::to_string(cap.capabilities);
        LOGE("%s", msg.c_str());
        close(gFd); gFd = -1;
        return env->NewStringUTF(msg.c_str());
    }

    // ---- 3. VIDIOC_S_FMT – set pixel format and resolution ----
    struct v4l2_format fmt{};
    fmt.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    fmt.fmt.pix.width = gWidth;
    fmt.fmt.pix.height = gHeight;
    fmt.fmt.pix.pixelformat = gFourCC;
    fmt.fmt.pix.field = V4L2_FIELD_NONE;

    if (ioctl(gFd, VIDIOC_S_FMT, &fmt) < 0) {
        int e = errno;
        std::string msg = std::string("IOC: VIDIOC_S_FMT failed, errno=") + std::to_string(e);
        LOGE("%s", msg.c_str());
        close(gFd); gFd = -1;
        return env->NewStringUTF(msg.c_str());
    }
    LOGI("Format set: %dx%d pixfmt=%c%c%c%c",
         fmt.fmt.pix.width, fmt.fmt.pix.height,
         fmt.fmt.pix.pixelformat & 0xFF,
         (fmt.fmt.pix.pixelformat >> 8) & 0xFF,
         (fmt.fmt.pix.pixelformat >> 16) & 0xFF,
         (fmt.fmt.pix.pixelformat >> 24) & 0xFF);

    // ---- 4. VIDIOC_REQBUFS – ask kernel to allocate ring buffers ----
    struct v4l2_requestbuffers req{};
    req.count = 4;
    req.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    req.memory = V4L2_MEMORY_MMAP;

    if (ioctl(gFd, VIDIOC_REQBUFS, &req) < 0) {
        int e = errno;
        std::string msg = std::string("IOC: VIDIOC_REQBUFS failed, errno=") + std::to_string(e);
        LOGE("%s", msg.c_str());
        close(gFd); gFd = -1;
        return env->NewStringUTF(msg.c_str());
    }
    LOGI("Requested %d buffers, kernel allocated %d", req.count, req.count);

    // ---- 5. mmap each buffer and queue it ----
    gBuffers.resize(req.count, nullptr);
    for (unsigned int i = 0; i < req.count; ++i) {
        struct v4l2_buffer buf{};
        buf.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
        buf.memory = V4L2_MEMORY_MMAP;
        buf.index = i;

        if (ioctl(gFd, VIDIOC_QUERYBUF, &buf) < 0) {
            int e = errno;
            std::string msg = std::string("IOC: VIDIOC_QUERYBUF failed, errno=") + std::to_string(e);
            LOGE("%s", msg.c_str());
            for (size_t j = 0; j < i; ++j) if (gBuffers[j]) munmap(gBuffers[j], gWidth * gHeight * 4);
            gBuffers.clear();
            close(gFd); gFd = -1;
            return env->NewStringUTF(msg.c_str());
        }

        gBuffers[i] = mmap(nullptr, buf.length,
                           PROT_READ | PROT_WRITE, MAP_SHARED,
                           gFd, buf.m.offset);
        if (gBuffers[i] == MAP_FAILED) {
            std::string msg = std::string("IOC: mmap failed for buffer ") + std::to_string(i);
            LOGE("%s", msg.c_str());
            for (size_t j = 0; j < i; ++j) if (gBuffers[j]) munmap(gBuffers[j], gWidth * gHeight * 4);
            gBuffers.clear();
            close(gFd); gFd = -1;
            return env->NewStringUTF(msg.c_str());
        }

        // Queue the buffer so the driver can fill it
        if (ioctl(gFd, VIDIOC_QBUF, &buf) < 0) {
            int e = errno;
            std::string msg = std::string("IOC: VIDIOC_QBUF failed, errno=") + std::to_string(e);
            LOGE("%s", msg.c_str());
            munmap(gBuffers[i], buf.length);
            gBuffers[i] = nullptr;
            for (size_t j = 0; j < i; ++j) if (gBuffers[j]) munmap(gBuffers[j], gWidth * gHeight * 4);
            gBuffers.clear();
            close(gFd); gFd = -1;
            return env->NewStringUTF(msg.c_str());
        }
    }
    LOGI("All %d buffers mmap'd and queued", req.count);

    // ---- 6. Start streaming ----
    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (ioctl(gFd, VIDIOC_STREAMON, &type) < 0) {
        int e = errno;
        std::string msg = std::string("IOC: VIDIOC_STREAMON failed, errno=") + std::to_string(e);
        LOGE("%s", msg.c_str());
        for (size_t j = 0; j < gBuffers.size(); ++j) if (gBuffers[j]) munmap(gBuffers[j], gWidth * gHeight * 4);
        gBuffers.clear();
        close(gFd); gFd = -1;
        return env->NewStringUTF(msg.c_str());
    }

    LOGI("VIDIOC_STREAMON succeeded – raw frames are now flowing");
    gRunning = true;

    return env->NewStringUTF(("OK: /dev/video" + std::to_string(nodeIndex) + " opened, streaming raw frames at " +
                               std::to_string(fmt.fmt.pix.width) + "x" + std::to_string(fmt.fmt.pix.height))).c_str();
}

// ------------------------------------------------------------------
// Grab one frame from the ring buffer.
// Returns: "OK <bytes>" on success, "DQBUF: ..." on failure.
// ------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_CameraBypassActivity_nativeGrabFrame(
        JNIEnv* env, jobject /*thiz*/) {

    std::lock_guard<std::mutex> lock(gMutex);

    if (gFd < 0) {
        return env->NewStringUTF("ERR: device not open");
    }
    if (!gRunning) {
        return env->NewStringUTF("ERR: not streaming");
    }

    struct v4l2_buffer buf{};
    buf.type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    buf.memory = V4L2_MEMORY_MMAP;

    if (ioctl(gFd, VIDIOC_DQBUF, &buf) < 0) {
        int e = errno;
        std::string msg = std::string("DQBUF: failed, errno=") + std::to_string(e);
        LOGE("%s", msg.c_str());
        return env->NewStringUTF(msg.c_str());
    }

    gFrameCount++;
    size_t bytes = buf.bytesused;
    LOGI("Frame #%lu grabbed: %zu bytes", gFrameCount, bytes);

    // Re-queue the buffer so the driver can reuse it
    if (ioctl(gFd, VIDIOC_QBUF, &buf) < 0) {
        int e = errno;
        std::string msg = std::string("DQBUF: re-queue failed, errno=") + std::to_string(e);
        LOGE("%s", msg.c_str());
        return env->NewStringUTF(msg.c_str());
    }

    return env->NewStringUTF(("OK " + std::to_string(bytes) + " bytes | frame #" + std::to_string(gFrameCount)).c_str());
}

// ------------------------------------------------------------------
// Stop streaming and release all resources.
// ------------------------------------------------------------------
JNIEXPORT void JNICALL
Java_com_notrack_stealth_kernel_CameraBypassActivity_nativeStopDevice(
        JNIEnv* /*env*/, jobject /*thiz*/) {

    std::lock_guard<std::mutex> lock(gMutex);

    if (gFd < 0) return;

    // Stop streaming
    enum v4l2_buf_type type = V4L2_BUF_TYPE_VIDEO_CAPTURE;
    if (ioctl(gFd, VIDIOC_STREAMOFF, &type) < 0) {
        LOGE("VIDIOC_STREAMOFF failed, errno=%d", errno);
    }

    // Unmap all buffers
    for (size_t i = 0; i < gBuffers.size(); ++i) {
        if (gBuffers[i]) {
            // Use the buffer length from the first query; we stored width*height*4 as an estimate
            munmap(gBuffers[i], gWidth * gHeight * 4);
            gBuffers[i] = nullptr;
        }
    }
    gBuffers.clear();

    close(gFd);
    gFd = -1;
    gRunning = false;
    gFrameCount = 0;
    LOGI("Device closed, all buffers unmapped");
}

// ------------------------------------------------------------------
// Get a status summary: frames grabbed, running state, etc.
// ------------------------------------------------------------------
JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_CameraBypassActivity_nativeGetStatus(
        JNIEnv* env, jobject /*thiz*/) {

    std::lock_guard<std::mutex> lock(gMutex);

    std::string status = "FD: " + std::to_string(gFd)
                       + " | Running: " + (gRunning ? "YES" : "NO")
                       + " | Frames: " + std::to_string(gFrameCount);
    return env->NewStringUTF(status.c_str());
}

} // extern "C"