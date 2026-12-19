#include <jni.h>
#include <android/log.h>
#include <camera/NdkCameraManager.h>
#include <camera/NdkCameraMetadata.h>

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/xattr.h>
#include <unistd.h>

#include <algorithm>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <set>
#include <sstream>
#include <string>
#include <vector>

#define LOG_TAG "KernelSecurityLab"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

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

std::string readSingleLineFile(const std::string& path) {
    std::ifstream in(path);
    if (!in.is_open()) {
        return std::string("<unreadable: ") + std::strerror(errno) + ">";
    }
    std::string line;
    std::getline(in, line);
    // Strip trailing null bytes sometimes returned by /proc/self/attr/current
    while (!line.empty() && (line.back() == '\0' || line.back() == '\n' || line.back() == '\r')) {
        line.pop_back();
    }
    return line.empty() ? "<empty>" : line;
}

std::string formatOctalMode(mode_t mode) {
    char buf[16];
    std::snprintf(buf, sizeof(buf), "%04o", mode & 07777);
    return std::string(buf);
}

std::string readSelinuxLabel(const std::string& path) {
    char buf[256];
    std::memset(buf, 0, sizeof(buf));
    ssize_t len = getxattr(path.c_str(), "security.selinux", buf, sizeof(buf) - 1);
    if (len > 0) {
        std::string s(buf, static_cast<size_t>(len));
        while (!s.empty() && s.back() == '\0') s.pop_back();
        return s;
    }
    return std::string("<blocked/unavailable: ") + std::strerror(errno) + ">";
}

void appendDeviceNodeProbe(std::ostringstream& out, const std::string& path) {
    struct stat st{};
    if (stat(path.c_str(), &st) != 0) {
        int e = errno;
        out << "  " << path << "\n";
        out << "    stat(): ERROR " << e << " (" << std::strerror(e) << ")\n";
        if (e == ENOENT) {
            out << "    verdict: NOT PRESENT on this device/emulator.\n";
        } else {
            out << "    verdict: BLOCKED before open() (likely SELinux/DAC dir rules).\n";
        }
        return;
    }

    std::string selinux = readSelinuxLabel(path);
    int fd = open(path.c_str(), O_RDONLY | O_NONBLOCK);
    std::string openResult;
    std::string verdict;
    if (fd >= 0) {
        close(fd);
        openResult = "OPEN_OK (closed immediately, read-only probe)";
        verdict = (path.find("/dev/video") == 0)
                ? "EXPOSED - verify DAC/SELinux hardening on this build!"
                : "EXPECTED_ACCESS (IPC/system interface available to app domain)";
    } else {
        int e = errno;
        openResult = "BLOCKED errno=" + std::to_string(e) + " (" + std::strerror(e) + ")";
        verdict = (e == EACCES || e == EPERM)
                ? "HARDENED - blocked by Linux DAC and/or SELinux MAC."
                : "NOT OPENABLE (" + std::string(std::strerror(e)) + ")";
    }

    out << "  " << path << "\n";
    out << "    mode: " << formatOctalMode(st.st_mode)
        << " | uid=" << st.st_uid << " gid=" << st.st_gid << "\n";
    out << "    selinux: " << selinux << "\n";
    out << "    open(O_RDONLY|O_NONBLOCK): " << openResult << "\n";
    out << "    verdict: " << verdict << "\n";
}

std::string buildDeviceAccessAudit() {
    std::ostringstream out;
    out << "========================================\n";
    out << "1. DIRECT DEVICE FILE ACCESS (/dev Probe)\n";
    out << "========================================\n";
    out << "Purpose: Empirical read-only check of Linux DAC & SELinux\n";
    out << "enforcement on camera and kernel device nodes.\n\n";

    std::set<std::string> targets = {
        "/dev/video0",
        "/dev/video1",
        "/dev/binder",
        "/dev/hwbinder",
        "/dev/vndbinder",
        "/dev/ashmem",
        "/dev/kmsg",
        "/dev/mem",
        "/dev/uinput"
    };

    // Dynamically discover any extra /dev/video* nodes visible in this namespace
    DIR* dir = opendir("/dev");
    if (dir != nullptr) {
        struct dirent* entry;
        while ((entry = readdir(dir)) != nullptr) {
            if (std::strncmp(entry->d_name, "video", 5) == 0) {
                targets.insert(std::string("/dev/") + entry->d_name);
            }
        }
        closedir(dir);
    } else {
        out << "  opendir(\"/dev\") blocked: errno=" << errno
            << " (" << std::strerror(errno) << ")\n\n";
    }

    for (const auto& path : targets) {
        appendDeviceNodeProbe(out, path);
    }

    out << "\nDefensive Takeaway:\n";
    out << "- Standard apps run without the `camera` group and under\n";
    out << "  `untrusted_app`, so direct V4L2 `/dev/video*` access is blocked\n";
    out << "  below Java/Kotlin by Linux DAC + SELinux.\n";
    out << "- Legitimate non-root USB UVC access uses UsbManager to grant\n";
    out << "  an authorized file descriptor after explicit user consent.\n";
    return out.str();
}

std::string buildBinderBoundaryAudit(bool hasCameraPermission) {
    std::ostringstream out;
    out << "========================================\n";
    out << "2. BINDER IPC IDENTITY & CAMERASERVICE\n";
    out << "========================================\n";
    out << "Purpose: Inspect kernel-verified caller identity sent over\n";
    out << "Binder IPC to CameraService (no hooking or bypass).\n\n";

    uid_t uid = getuid();
    uid_t euid = geteuid();
    gid_t gid = getgid();
    gid_t egid = getegid();
    pid_t pid = getpid();
    pid_t ppid = getppid();

    out << "  Kernel Process Identity:\n";
    out << "    pid=" << pid << " | ppid=" << ppid << "\n";
    out << "    uid=" << uid << " | euid=" << euid << "\n";
    out << "    gid=" << gid << " | egid=" << egid << "\n";

    // Supplementary groups
    gid_t groups[64];
    int ng = getgroups(64, groups);
    out << "    groups(" << (ng < 0 ? 0 : ng) << "): ";
    if (ng > 0) {
        for (int i = 0; i < ng; ++i) {
            if (i > 0) out << ", ";
            out << groups[i];
        }
        out << "\n";
    } else {
        out << "<none>\n";
    }

    out << "    CAMERA runtime permission (Framework): "
        << (hasCameraPermission ? "GRANTED" : "DENIED") << "\n\n";

    // Query CameraService via official Camera2 NDK API (uses Binder IPC under the hood)
    out << "  CameraService (ACameraManager via Binder):\n";
    ACameraManager* mgr = ACameraManager_create();
    if (mgr == nullptr) {
        out << "    ACameraManager_create() returned null.\n";
    } else {
        ACameraIdList* idList = nullptr;
        camera_status_t st = ACameraManager_getCameraIdList(mgr, &idList);
        if (st != ACAMERA_OK || idList == nullptr) {
            out << "    getCameraIdList() status=" << st << " (blocked or unavailable)\n";
        } else {
            out << "    visible camera IDs: " << idList->numCameras << "\n";
            for (int i = 0; i < idList->numCameras; ++i) {
                const char* id = idList->cameraIds[i];
                std::string facingStr = "Unknown";
                ACameraMetadata* meta = nullptr;
                if (ACameraManager_getCameraCharacteristics(mgr, id, &meta) == ACAMERA_OK && meta != nullptr) {
                    ACameraMetadata_const_entry entry{};
                    if (ACameraMetadata_getConstEntry(meta, ACAMERA_LENS_FACING, &entry) == ACAMERA_OK &&
                        entry.count > 0) {
                        uint8_t facing = entry.data.u8[0];
                        if (facing == ACAMERA_LENS_FACING_FRONT) facingStr = "FRONT";
                        else if (facing == ACAMERA_LENS_FACING_BACK) facingStr = "BACK";
                        else if (facing == ACAMERA_LENS_FACING_EXTERNAL) facingStr = "EXTERNAL";
                    }
                    ACameraMetadata_free(meta);
                }
                out << "      - camera[" << i << "] id=" << id << " facing=" << facingStr << "\n";
            }
            ACameraManager_deleteCameraIdList(idList);
        }
        ACameraManager_delete(mgr);
    }

    out << "\nDefensive Takeaway:\n";
    out << "- The kernel Binder driver stamps callingUid (" << uid << ") and\n";
    out << "  callingPid (" << pid << ") onto every IPC transaction.\n";
    out << "- Client-side hooking inside an app cannot forge these fields;\n";
    out << "  CameraService enforces CAMERA & AppOps checks server-side.\n";
    return out.str();
}

std::string buildSelinuxNamespaceAudit() {
    std::ostringstream out;
    out << "========================================\n";
    out << "3. SELINUX, SECCOMP & NAMESPACE ISOLATION\n";
    out << "========================================\n";
    out << "Purpose: Read-only self-inspection of this app's sandbox\n";
    out << "boundaries from /proc/self/*.\n\n";

    out << "  SELinux Process Context:\n";
    out << "    /proc/self/attr/current: "
        << readSingleLineFile("/proc/self/attr/current") << "\n\n";

    out << "  Capabilities & Seccomp (/proc/self/status):\n";
    std::ifstream statusFile("/proc/self/status");
    if (statusFile.is_open()) {
        const std::vector<std::string> wantedKeys = {
            "Name:", "State:", "Uid:", "Gid:", "Groups:",
            "CapInh:", "CapPrm:", "CapEff:", "CapBnd:",
            "NoNewPrivs:", "Seccomp:", "Seccomp_filters:"
        };
        std::string line;
        while (std::getline(statusFile, line)) {
            for (const auto& key : wantedKeys) {
                if (line.rfind(key, 0) == 0) {
                    out << "    " << line << "\n";
                    break;
                }
            }
        }
    } else {
        out << "    <unreadable: " << std::strerror(errno) << ">\n";
    }

    out << "\n  Kernel Namespaces (/proc/self/ns/):\n";
    const char* nsList[] = {"mnt", "pid", "net", "user", "ipc", "uts", "cgroup"};
    for (const char* ns : nsList) {
        std::string path = std::string("/proc/self/ns/") + ns;
        char target[128];
        std::memset(target, 0, sizeof(target));
        ssize_t n = readlink(path.c_str(), target, sizeof(target) - 1);
        if (n > 0) {
            out << "    " << ns << ": " << std::string(target, static_cast<size_t>(n)) << "\n";
        } else {
            out << "    " << ns << ": <unreadable: " << std::strerror(errno) << ">\n";
        }
    }

    out << "\n  Mount Namespace Summary (/proc/self/mountinfo):\n";
    std::ifstream mountFile("/proc/self/mountinfo");
    if (mountFile.is_open()) {
        int totalMounts = 0;
        int shown = 0;
        std::string line;
        while (std::getline(mountFile, line)) {
            ++totalMounts;
            if (shown < 10 &&
                (line.find(" /data ") != std::string::npos ||
                 line.find(" /data/user/") != std::string::npos ||
                 line.find(" /storage ") != std::string::npos ||
                 line.find(" /dev ") != std::string::npos ||
                 line.find(" /system ") != std::string::npos ||
                 line.find(" /vendor ") != std::string::npos)) {
                out << "    " << line.substr(0, std::min<size_t>(line.size(), 92)) << "\n";
                ++shown;
            }
        }
        out << "    total mounts visible in sandbox: " << totalMounts << "\n";
    } else {
        out << "    <unreadable: " << std::strerror(errno) << ">\n";
    }

    out << "\nDefensive Takeaway:\n";
    out << "- Seccomp=2 indicates strict syscall filtering is active.\n";
    out << "- CapEff=0000000000000000 confirms zero Linux root capabilities.\n";
    out << "- Even if a device runs SELinux Permissive (common on emulators),\n";
    out << "  production Android runs Enforcing, blocking unauthorized domains.\n";
    return out.str();
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_KernelSecurityLabActivity_nativeRunDeviceAccessAudit(
        JNIEnv* env,
        jobject /*thiz*/) {
    std::string report = buildDeviceAccessAudit();
    LOGI("Executed /dev access audit (%zu bytes)", report.size());
    return env->NewStringUTF(report.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_KernelSecurityLabActivity_nativeRunBinderBoundaryAudit(
        JNIEnv* env,
        jobject /*thiz*/,
        jboolean hasCameraPermission) {
    std::string report = buildBinderBoundaryAudit(hasCameraPermission == JNI_TRUE);
    LOGI("Executed Binder identity audit (%zu bytes)", report.size());
    return env->NewStringUTF(report.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_KernelSecurityLabActivity_nativeRunSelinuxNamespaceAudit(
        JNIEnv* env,
        jobject /*thiz*/) {
    std::string report = buildSelinuxNamespaceAudit();
    LOGI("Executed SELinux/namespace audit (%zu bytes)", report.size());
    return env->NewStringUTF(report.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_notrack_stealth_kernel_KernelSecurityLabActivity_nativeRunFullAudit(
        JNIEnv* env,
        jobject /*thiz*/,
        jboolean hasCameraPermission) {
    std::ostringstream out;
    out << "ANDROID NDK SECURITY & SANDBOX AUDIT REPORT\n";
    out << "Branch: new-kernel | ABI: " << detectAbiName() << "\n";
    out << "Mode: Read-only defensive diagnostics (no exploit/bypass)\n\n";
    out << buildDeviceAccessAudit() << "\n";
    out << buildBinderBoundaryAudit(hasCameraPermission == JNI_TRUE) << "\n";
    out << buildSelinuxNamespaceAudit() << "\n";
    std::string report = out.str();
    LOGI("Executed full security lab audit (%zu bytes)", report.size());
    return env->NewStringUTF(report.c_str());
}

} // extern "C"
