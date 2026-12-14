#include <jni.h>
#include <android/log.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <poll.h>
#include <errno.h>
#include <cstdio>
#include <cstring>
#include <cstdint>
#include <cstdlib>
#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <thread>
#include <vector>

#define LOG_TAG "SmartPrintUVC"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::atomic<bool> g_running{false};
static std::atomic<uint64_t> g_stream_epoch{0};

// Standard MJPEG Huffman Table (ISO/IEC 10918-1 Annex K) injected when UVC camera omits DHT
static const uint8_t kMjpegDht[] = {
    0xFF, 0xC4, 0x01, 0xA2,
    0x00, 0x00, 0x01, 0x05, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
    0x01, 0x00, 0x03, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00,
    0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B,
    0x10, 0x00, 0x02, 0x01, 0x03, 0x03, 0x02, 0x04, 0x03, 0x05, 0x05, 0x04, 0x04, 0x00, 0x00, 0x01, 0x7D,
    0x01, 0x02, 0x03, 0x00, 0x04, 0x11, 0x05, 0x12, 0x21, 0x31, 0x41, 0x06, 0x13, 0x51, 0x61, 0x07,
    0x22, 0x71, 0x14, 0x32, 0x81, 0x91, 0xA1, 0x08, 0x23, 0x42, 0xB1, 0xC1, 0x15, 0x52, 0xD1, 0xF0,
    0x24, 0x33, 0x62, 0x72, 0x82, 0x09, 0x0A, 0x16, 0x17, 0x18, 0x19, 0x1A, 0x25, 0x26, 0x27, 0x28,
    0x29, 0x2A, 0x34, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48, 0x49,
    0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68, 0x69,
    0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x83, 0x84, 0x85, 0x86, 0x87, 0x88, 0x89,
    0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5, 0xA6, 0xA7,
    0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3, 0xC4, 0xC5,
    0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA, 0xE1, 0xE2,
    0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF1, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
    0xF9, 0xFA,
    0x11, 0x00, 0x02, 0x01, 0x02, 0x04, 0x04, 0x03, 0x04, 0x07, 0x05, 0x04, 0x04, 0x00, 0x01, 0x02, 0x77,
    0x00, 0x01, 0x02, 0x03, 0x11, 0x04, 0x05, 0x21, 0x31, 0x06, 0x12, 0x41, 0x51, 0x07, 0x61, 0x71,
    0x13, 0x22, 0x32, 0x81, 0x08, 0x14, 0x42, 0x91, 0xA1, 0xB1, 0xC1, 0x09, 0x23, 0x33, 0x52, 0xF0,
    0x15, 0x62, 0x72, 0xD1, 0x0A, 0x16, 0x24, 0x34, 0xE1, 0x25, 0xF1, 0x17, 0x18, 0x19, 0x1A, 0x26,
    0x27, 0x28, 0x29, 0x2A, 0x35, 0x36, 0x37, 0x38, 0x39, 0x3A, 0x43, 0x44, 0x45, 0x46, 0x47, 0x48,
    0x49, 0x4A, 0x53, 0x54, 0x55, 0x56, 0x57, 0x58, 0x59, 0x5A, 0x63, 0x64, 0x65, 0x66, 0x67, 0x68,
    0x69, 0x6A, 0x73, 0x74, 0x75, 0x76, 0x77, 0x78, 0x79, 0x7A, 0x82, 0x83, 0x84, 0x85, 0x86, 0x87,
    0x88, 0x89, 0x8A, 0x92, 0x93, 0x94, 0x95, 0x96, 0x97, 0x98, 0x99, 0x9A, 0xA2, 0xA3, 0xA4, 0xA5,
    0xA6, 0xA7, 0xA8, 0xA9, 0xAA, 0xB2, 0xB3, 0xB4, 0xB5, 0xB6, 0xB7, 0xB8, 0xB9, 0xBA, 0xC2, 0xC3,
    0xC4, 0xC5, 0xC6, 0xC7, 0xC8, 0xC9, 0xCA, 0xD2, 0xD3, 0xD4, 0xD5, 0xD6, 0xD7, 0xD8, 0xD9, 0xDA,
    0xE2, 0xE3, 0xE4, 0xE5, 0xE6, 0xE7, 0xE8, 0xE9, 0xEA, 0xF2, 0xF3, 0xF4, 0xF5, 0xF6, 0xF7, 0xF8,
    0xF9, 0xFA
};

// Verify JPEG SOI (FF D8) and EOI (FF D9), tolerating up to 512 trailing vendor/padding bytes
static bool isCompleteJpegFrame(const std::vector<uint8_t>& buf, size_t& trimmedSizeOut) {
    if (buf.size() < 256) return false;
    if (buf[0] != 0xFF || buf[1] != 0xD8) return false;

    const size_t minSearchPos = (buf.size() > 514) ? (buf.size() - 514) : 2;
    for (size_t pos = buf.size() - 1; pos > minSearchPos; --pos) {
        if (buf[pos] == 0xD9 && buf[pos - 1] == 0xFF) {
            trimmedSizeOut = pos + 1;
            return true;
        }
    }
    return false;
}

static bool isBenignEmptyIsoStatus(int status, unsigned int actualLength) {
    if (actualLength > 0) return false;
    return status == -EXDEV || status == -ENOENT || status == -EREMOTEIO;
}

// Parse JPEG marker segments cleanly by segment length to locate DHT (FF C4) and SOS (FF DA)
static void scanJpegHeaders(
    const uint8_t* data,
    size_t len,
    bool& hasDhtOut,
    size_t& sosOffsetOut
) {
    hasDhtOut = false;
    sosOffsetOut = 0;
    size_t i = 2;
    while (i + 1 < len) {
        if (data[i] != 0xFF) {
            ++i;
            continue;
        }
        while (i + 1 < len && data[i + 1] == 0xFF) {
            ++i;
        }
        if (i + 1 >= len) break;

        uint8_t marker = data[i + 1];
        if (marker == 0x00) {
            i += 2;
            continue;
        }
        if (marker == 0xC4) {
            hasDhtOut = true;
            break;
        }
        if (marker == 0xDA) {
            sosOffsetOut = i;
            break;
        }
        if (marker == 0xD8 || marker == 0xD9 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
            i += 2;
            continue;
        }
        if (i + 3 >= len) break;
        uint16_t segLen = (static_cast<uint16_t>(data[i + 2]) << 8) | data[i + 3];
        if (segLen < 2 || i + 2 + segLen > len) break;
        i += 2 + segLen;
    }
}

static void emitCompleteMjpeg(
    JNIEnv* env,
    jobject callbackObj,
    jmethodID onFrameMethod,
    const std::vector<uint8_t>& rawFrame,
    size_t validLen
) {
    bool hasDht = false;
    size_t sosOffset = 0;
    scanJpegHeaders(rawFrame.data(), validLen, hasDht, sosOffset);

    jbyteArray jFrame = nullptr;
    if (!hasDht && sosOffset > 2) {
        size_t totalSize = validLen + sizeof(kMjpegDht);
        jFrame = env->NewByteArray(static_cast<jsize>(totalSize));
        if (!jFrame) return;
        env->SetByteArrayRegion(jFrame, 0, static_cast<jsize>(sosOffset), reinterpret_cast<const jbyte*>(rawFrame.data()));
        env->SetByteArrayRegion(jFrame, static_cast<jsize>(sosOffset), sizeof(kMjpegDht), reinterpret_cast<const jbyte*>(kMjpegDht));
        env->SetByteArrayRegion(
            jFrame,
            static_cast<jsize>(sosOffset + sizeof(kMjpegDht)),
            static_cast<jsize>(validLen - sosOffset),
            reinterpret_cast<const jbyte*>(rawFrame.data() + sosOffset)
        );
    } else {
        jFrame = env->NewByteArray(static_cast<jsize>(validLen));
        if (!jFrame) return;
        env->SetByteArrayRegion(jFrame, 0, static_cast<jsize>(validLen), reinterpret_cast<const jbyte*>(rawFrame.data()));
    }

    env->CallVoidMethod(callbackObj, onFrameMethod, jFrame);
    env->DeleteLocalRef(jFrame);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
}

extern "C" JNIEXPORT jint JNICALL
Java_com_smartprint_app_scanner_UvcNativeBridge_nativeSetInterface(
    JNIEnv*,
    jobject,
    jint fd,
    jint interfaceNumber,
    jint altSetting
) {
    struct usbdevfs_setinterface setintf{};
    setintf.interface = static_cast<unsigned int>(interfaceNumber);
    setintf.altsetting = static_cast<unsigned int>(altSetting);
    int rc = ioctl(fd, USBDEVFS_SETINTERFACE, &setintf);
    if (rc < 0) {
        LOGW("USBDEVFS_SETINTERFACE(%d, %d) failed: errno=%d", interfaceNumber, altSetting, errno);
        return -errno;
    }
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_com_smartprint_app_scanner_UvcNativeBridge_nativeStopIsoStream(JNIEnv*, jobject) {
    g_running.store(false);
    g_stream_epoch.fetch_add(1);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_smartprint_app_scanner_UvcNativeBridge_nativeStartIsoStream(
    JNIEnv* env,
    jobject,
    jint fd,
    jint interfaceNumber,
    jint altSetting,
    jint endpointAddress,
    jint maxPacketSize,
    jobject callbackObj
) {
    if (fd < 0 || maxPacketSize <= 0 || callbackObj == nullptr) {
        return -EINVAL;
    }

    JavaVM* jvm = nullptr;
    if (env->GetJavaVM(&jvm) != JNI_OK || jvm == nullptr) {
        return -EINVAL;
    }

    jclass cbClass = env->GetObjectClass(callbackObj);
    jmethodID onFrameMethod = env->GetMethodID(cbClass, "onMjpegFrame", "([B)V");
    jmethodID onHealthMethod = env->GetMethodID(cbClass, "onStreamHealth", "(III)V");
    if (env->ExceptionCheck()) env->ExceptionClear();
    jmethodID onDiagMethod = env->GetMethodID(cbClass, "onStreamDiagnostics", "(Ljava/lang/String;)V");
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(cbClass);

    if (!onFrameMethod) {
        LOGE("Missing onMjpegFrame([B)V callback method");
        return -EINVAL;
    }

    jobject globalCb = env->NewGlobalRef(callbackObj);
    if (!globalCb) {
        return -ENOMEM;
    }

    // Select active Isochronous alternate setting
    struct usbdevfs_setinterface setintf{};
    setintf.interface = static_cast<unsigned int>(interfaceNumber);
    setintf.altsetting = static_cast<unsigned int>(altSetting);
    if (ioctl(fd, USBDEVFS_SETINTERFACE, &setintf) < 0) {
        int err = errno;
        LOGE("Failed to set altSetting=%d on intf=%d: errno=%d", altSetting, interfaceNumber, err);
        env->DeleteGlobalRef(globalCb);
        return -err;
    }

    constexpr int kNumUrbs = 16;
    constexpr int kPacketsPerUrb = 32;
    const size_t urbBufSize = static_cast<size_t>(maxPacketSize) * kPacketsPerUrb;

    struct UrbSlot {
        struct usbdevfs_urb* urb = nullptr;
        uint8_t* buffer = nullptr;
        bool active = false;
    };

    std::vector<UrbSlot> slots(kNumUrbs);
    const size_t urbStructSize = sizeof(struct usbdevfs_urb) +
        sizeof(struct usbdevfs_iso_packet_desc) * kPacketsPerUrb;

    for (int i = 0; i < kNumUrbs; ++i) {
        slots[i].urb = static_cast<struct usbdevfs_urb*>(std::calloc(1, urbStructSize));
        slots[i].buffer = static_cast<uint8_t*>(std::malloc(urbBufSize));
        if (!slots[i].urb || !slots[i].buffer) {
            LOGE("OOM allocating UVC ISO URBs");
            for (auto& s : slots) {
                std::free(s.buffer);
                std::free(s.urb);
            }
            env->DeleteGlobalRef(globalCb);
            return -ENOMEM;
        }
        auto* u = slots[i].urb;
        u->type = USBDEVFS_URB_TYPE_ISO;
        u->endpoint = static_cast<unsigned char>(endpointAddress);
        u->flags = USBDEVFS_URB_ISO_ASAP;
        u->buffer = slots[i].buffer;
        u->buffer_length = static_cast<int>(urbBufSize);
        u->number_of_packets = kPacketsPerUrb;
        u->usercontext = reinterpret_cast<void*>(static_cast<uintptr_t>(i));
        for (int p = 0; p < kPacketsPerUrb; ++p) {
            u->iso_frame_desc[p].length = static_cast<unsigned int>(maxPacketSize);
        }
    }

    const uint64_t myEpoch = g_stream_epoch.fetch_add(1) + 1;
    g_running.store(true);

    // Submit initial URB ring (16 * 32 microframes = 64 ms kernel buffer)
    int submitted = 0;
    for (int i = 0; i < kNumUrbs; ++i) {
        if (ioctl(fd, USBDEVFS_SUBMITURB, slots[i].urb) == 0) {
            slots[i].active = true;
            submitted++;
        } else {
            LOGW("Initial USBDEVFS_SUBMITURB %d failed: errno=%d", i, errno);
            break;
        }
    }
    LOGI("UVC ISO ring initialized: submitted=%d/%d pktsPerUrb=%d maxPkt=%d urbBuf=%zu",
         submitted, kNumUrbs, kPacketsPerUrb, maxPacketSize, urbBufSize);

    if (submitted == 0) {
        g_running.store(false);
        for (auto& s : slots) {
            std::free(s.buffer);
            std::free(s.urb);
        }
        env->DeleteGlobalRef(globalCb);
        return -EIO;
    }

    // Single-slot overwrite queue for zero-backpressure JNI delivery
    std::mutex queueMutex;
    std::condition_variable queueCv;
    std::vector<uint8_t> pendingFrame;
    size_t pendingValidLen = 0;
    bool hasPendingFrame = false;
    bool dispatchStop = false;

    std::thread dispatchThread([&]() {
        JNIEnv* tEnv = nullptr;
        if (jvm->AttachCurrentThread(&tEnv, nullptr) != JNI_OK || tEnv == nullptr) {
            LOGE("Failed to AttachCurrentThread for UVC dispatch");
            return;
        }
        std::vector<uint8_t> localFrame;
        while (true) {
            size_t localValidLen = 0;
            {
                std::unique_lock<std::mutex> lock(queueMutex);
                queueCv.wait(lock, [&]() { return hasPendingFrame || dispatchStop; });
                if (dispatchStop && !hasPendingFrame) break;
                localFrame.swap(pendingFrame);
                localValidLen = pendingValidLen;
                hasPendingFrame = false;
            }
            if (localValidLen > 0) {
                emitCompleteMjpeg(tEnv, globalCb, onFrameMethod, localFrame, localValidLen);
            }
        }
        jvm->DetachCurrentThread();
    });

    bool fallbackAllowMissingEoi = false;
    uint64_t totalCompleteEver = 0;
    size_t lastRawBytes = 0;

    auto enqueueFrame = [&](std::vector<uint8_t>& buf, bool fromEof, uint64_t& completeCnt, uint64_t& incompleteCnt) {
        if (buf.size() >= 64) {
            lastRawBytes = buf.size();
        }
        size_t validLen = 0;
        bool ok = isCompleteJpegFrame(buf, validLen);
        if (!ok && fallbackAllowMissingEoi && (fromEof || buf.size() >= 16384) &&
            buf.size() >= 10240 && buf[0] == 0xFF && buf[1] == 0xD8) {
            buf.push_back(0xFF);
            buf.push_back(0xD9);
            validLen = buf.size();
            ok = true;
        }
        if (!ok) {
            if (buf.size() >= 64) {
                incompleteCnt++;
            }
            return;
        }
        completeCnt++;
        totalCompleteEver++;
        {
            std::lock_guard<std::mutex> lock(queueMutex);
            pendingFrame.swap(buf);
            pendingValidLen = validLen;
            hasPendingFrame = true;
        }
        queueCv.notify_one();
    };

    std::vector<uint8_t> frameBuf;
    frameBuf.reserve(512 * 1024);
    int lastFid = -1;
    bool frameError = false;
    constexpr size_t kMaxFrameBytes = 6 * 1024 * 1024;

    uint64_t rxPkts = 0;
    uint64_t completeFrames = 0;
    uint64_t incompleteFrames = 0;
    uint64_t dropPkts = 0;
    uint64_t errPkts = 0;
    int lastDropStatus = 0;
    auto streamStartTime = std::chrono::steady_clock::now();
    auto lastStatTime = streamStartTime;

    struct pollfd pfd{};
    pfd.fd = fd;
    pfd.events = POLLOUT; // usbdevfs signals completed URBs via POLLOUT

    while (g_running.load() && g_stream_epoch.load() == myEpoch) {
        int pr = poll(&pfd, 1, 200);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr > 0) {
            while (g_running.load() && g_stream_epoch.load() == myEpoch) {
                struct usbdevfs_urb* reaped = nullptr;
                if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
                    if (errno == EAGAIN) break;
                    if (errno == ENODEV || errno == ESHUTDOWN) {
                        g_running.store(false);
                        break;
                    }
                    break;
                }
                if (!reaped) break;

                auto slotIdx = static_cast<int>(reinterpret_cast<uintptr_t>(reaped->usercontext));
                if (slotIdx < 0 || slotIdx >= kNumUrbs) continue;
                slots[slotIdx].active = false;

                const uint8_t* base = slots[slotIdx].buffer;
                for (int p = 0; p < reaped->number_of_packets; ++p) {
                    const auto& desc = reaped->iso_frame_desc[p];
                    if (desc.status != 0) {
                        lastDropStatus = desc.status;
                        if (isBenignEmptyIsoStatus(desc.status, desc.actual_length)) {
                            continue;
                        }
                        dropPkts++;
                        frameError = true;
                        continue;
                    }
                    if (desc.actual_length < 2) continue;
                    rxPkts++;

                    const uint8_t* pkt = base + static_cast<size_t>(p) * maxPacketSize;
                    uint8_t hdrLen = pkt[0];
                    uint8_t hdrFlags = pkt[1];
                    if (hdrLen < 2 || hdrLen > desc.actual_length) {
                        errPkts++;
                        continue;
                    }

                    int fid = hdrFlags & 0x01;
                    bool eof = (hdrFlags & 0x02) != 0;
                    bool err = (hdrFlags & 0x40) != 0;

                    if (lastFid != -1 && fid != lastFid) {
                        if (!frameError && !frameBuf.empty()) {
                            enqueueFrame(frameBuf, false, completeFrames, incompleteFrames);
                        } else if (frameError && !frameBuf.empty()) {
                            incompleteFrames++;
                        }
                        frameBuf.clear();
                        frameBuf.reserve(512 * 1024);
                        frameError = false;
                    }
                    lastFid = fid;

                    if (err) {
                        errPkts++;
                        frameError = true;
                        continue;
                    }

                    uint32_t payloadLen = desc.actual_length - hdrLen;
                    if (!frameError && payloadLen > 0) {
                        if (frameBuf.size() + payloadLen <= kMaxFrameBytes) {
                            frameBuf.insert(frameBuf.end(), pkt + hdrLen, pkt + hdrLen + payloadLen);
                        } else {
                            frameError = true;
                        }
                    }

                    if (eof) {
                        if (!frameError && !frameBuf.empty()) {
                            enqueueFrame(frameBuf, true, completeFrames, incompleteFrames);
                        } else if (frameError && !frameBuf.empty()) {
                            incompleteFrames++;
                        }
                        frameBuf.clear();
                        frameBuf.reserve(512 * 1024);
                        frameError = false;
                    }
                }

                // Re-submit URB immediately to prevent ring starvation
                if (g_running.load() && g_stream_epoch.load() == myEpoch) {
                    for (int p = 0; p < kPacketsPerUrb; ++p) {
                        reaped->iso_frame_desc[p].length = static_cast<unsigned int>(maxPacketSize);
                        reaped->iso_frame_desc[p].actual_length = 0;
                        reaped->iso_frame_desc[p].status = 0;
                    }
                    if (ioctl(fd, USBDEVFS_SUBMITURB, reaped) == 0) {
                        slots[slotIdx].active = true;
                    }
                }
            }
        }

        auto now = std::chrono::steady_clock::now();
        if (std::chrono::duration_cast<std::chrono::milliseconds>(now - lastStatTime).count() >= 1800) {
            auto elapsedMs = std::chrono::duration_cast<std::chrono::milliseconds>(now - streamStartTime).count();
            if (!fallbackAllowMissingEoi && elapsedMs >= 2000 && totalCompleteEver == 0 && incompleteFrames > 0) {
                fallbackAllowMissingEoi = true;
                LOGW("Enabling ISO missing-EOI fallback after 2s with 0 complete frames");
            }

            char diagBuf[220];
            std::snprintf(
                diagBuf,
                sizeof(diagBuf),
                "ISO alt=%d ep=0x%02x maxPkt=%d urbs=%d | pkts=%llu ok=%llu inc=%llu drop=%llu st=%d last=%zuB%s",
                altSetting,
                endpointAddress & 0xFF,
                maxPacketSize,
                submitted,
                static_cast<unsigned long long>(rxPkts),
                static_cast<unsigned long long>(completeFrames),
                static_cast<unsigned long long>(incompleteFrames),
                static_cast<unsigned long long>(dropPkts),
                lastDropStatus,
                lastRawBytes,
                fallbackAllowMissingEoi ? " fb=1" : ""
            );
            LOGI("UVC diag: %s", diagBuf);

            if (onDiagMethod) {
                jstring jDiag = env->NewStringUTF(diagBuf);
                if (jDiag) {
                    env->CallVoidMethod(globalCb, onDiagMethod, jDiag);
                    env->DeleteLocalRef(jDiag);
                    if (env->ExceptionCheck()) env->ExceptionClear();
                }
            }

            if (onHealthMethod) {
                env->CallVoidMethod(
                    globalCb,
                    onHealthMethod,
                    static_cast<jint>(completeFrames),
                    static_cast<jint>(incompleteFrames),
                    static_cast<jint>(dropPkts)
                );
                if (env->ExceptionCheck()) env->ExceptionClear();
            }

            rxPkts = 0;
            completeFrames = 0;
            incompleteFrames = 0;
            dropPkts = 0;
            errPkts = 0;
            lastDropStatus = 0;
            lastStatTime = now;
        }
    }

    {
        std::lock_guard<std::mutex> lock(queueMutex);
        dispatchStop = true;
    }
    queueCv.notify_one();
    if (dispatchThread.joinable()) {
        dispatchThread.join();
    }

    // Discard & reap remaining active URBs cleanly
    for (auto& s : slots) {
        if (s.active) {
            ioctl(fd, USBDEVFS_DISCARDURB, s.urb);
        }
    }
    for (int i = 0; i < kNumUrbs * 2; ++i) {
        struct usbdevfs_urb* reaped = nullptr;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) break;
    }

    // Reset streaming interface back to zero-bandwidth Alt 0
    setintf.altsetting = 0;
    ioctl(fd, USBDEVFS_SETINTERFACE, &setintf);

    for (auto& s : slots) {
        std::free(s.buffer);
        std::free(s.urb);
    }

    env->DeleteGlobalRef(globalCb);
    return 0;
}
