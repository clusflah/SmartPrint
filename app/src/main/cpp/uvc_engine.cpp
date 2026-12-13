#include <jni.h>
#include <android/log.h>
#include <linux/usbdevice_fs.h>
#include <sys/ioctl.h>
#include <poll.h>
#include <errno.h>
#include <cstring>
#include <cstdint>
#include <cstdlib>
#include <atomic>
#include <vector>

#define LOG_TAG "SmartPrintUVC"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static std::atomic<bool> g_running{false};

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

static void emitCompleteMjpeg(
    JNIEnv* env,
    jobject callbackObj,
    jmethodID onFrameMethod,
    const std::vector<uint8_t>& rawFrame
) {
    if (rawFrame.size() < 256) return;
    // Validate JPEG SOI marker (FF D8)
    if (rawFrame[0] != 0xFF || rawFrame[1] != 0xD8) return;

    // Check if DHT (FF C4) already exists; if not, inject kMjpegDht before SOS (FF DA)
    bool hasDht = false;
    size_t sosOffset = 0;
    for (size_t i = 2; i + 1 < rawFrame.size(); ++i) {
        if (rawFrame[i] == 0xFF) {
            uint8_t marker = rawFrame[i + 1];
            if (marker == 0xC4) {
                hasDht = true;
                break;
            }
            if (marker == 0xDA) {
                sosOffset = i;
                break;
            }
        }
    }

    jbyteArray jFrame = nullptr;
    if (!hasDht && sosOffset > 2) {
        size_t totalSize = rawFrame.size() + sizeof(kMjpegDht);
        jFrame = env->NewByteArray(static_cast<jsize>(totalSize));
        if (!jFrame) return;
        env->SetByteArrayRegion(jFrame, 0, static_cast<jsize>(sosOffset), reinterpret_cast<const jbyte*>(rawFrame.data()));
        env->SetByteArrayRegion(jFrame, static_cast<jsize>(sosOffset), sizeof(kMjpegDht), reinterpret_cast<const jbyte*>(kMjpegDht));
        env->SetByteArrayRegion(
            jFrame,
            static_cast<jsize>(sosOffset + sizeof(kMjpegDht)),
            static_cast<jsize>(rawFrame.size() - sosOffset),
            reinterpret_cast<const jbyte*>(rawFrame.data() + sosOffset)
        );
    } else {
        jFrame = env->NewByteArray(static_cast<jsize>(rawFrame.size()));
        if (!jFrame) return;
        env->SetByteArrayRegion(jFrame, 0, static_cast<jsize>(rawFrame.size()), reinterpret_cast<const jbyte*>(rawFrame.data()));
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

    jclass cbClass = env->GetObjectClass(callbackObj);
    jmethodID onFrameMethod = env->GetMethodID(cbClass, "onMjpegFrame", "([B)V");
    if (!onFrameMethod) {
        LOGE("Missing onMjpegFrame([B)V callback method");
        return -EINVAL;
    }

    // Select active Isochronous alternate setting
    struct usbdevfs_setinterface setintf{};
    setintf.interface = static_cast<unsigned int>(interfaceNumber);
    setintf.altsetting = static_cast<unsigned int>(altSetting);
    if (ioctl(fd, USBDEVFS_SETINTERFACE, &setintf) < 0) {
        int err = errno;
        LOGE("Failed to set altSetting=%d on intf=%d: errno=%d", altSetting, interfaceNumber, err);
        return -err;
    }

    constexpr int kNumUrbs = 8;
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

    g_running.store(true);

    // Submit initial URB ring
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

    if (submitted == 0) {
        g_running.store(false);
        for (auto& s : slots) {
            std::free(s.buffer);
            std::free(s.urb);
        }
        return -EIO;
    }

    std::vector<uint8_t> frameBuf;
    frameBuf.reserve(512 * 1024);
    int lastFid = -1;
    bool frameError = false;
    constexpr size_t kMaxFrameBytes = 6 * 1024 * 1024;

    struct pollfd pfd{};
    pfd.fd = fd;
    pfd.events = POLLOUT; // usbdevfs signals completed URBs via POLLOUT

    while (g_running.load()) {
        int pr = poll(&pfd, 1, 200);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) continue;

        while (g_running.load()) {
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
                if (desc.status != 0 || desc.actual_length < 2) continue;

                const uint8_t* pkt = base + static_cast<size_t>(p) * maxPacketSize;
                uint8_t hdrLen = pkt[0];
                uint8_t hdrFlags = pkt[1];
                if (hdrLen < 2 || hdrLen > desc.actual_length) continue;

                int fid = hdrFlags & 0x01;
                bool eof = (hdrFlags & 0x02) != 0;
                bool err = (hdrFlags & 0x40) != 0;

                if (lastFid != -1 && fid != lastFid) {
                    // Frame ID toggled -> flush previous frame if valid
                    if (!frameError && !frameBuf.empty()) {
                        emitCompleteMjpeg(env, callbackObj, onFrameMethod, frameBuf);
                    }
                    frameBuf.clear();
                    frameError = false;
                }
                lastFid = fid;

                if (err) {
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
                        emitCompleteMjpeg(env, callbackObj, onFrameMethod, frameBuf);
                    }
                    frameBuf.clear();
                    frameError = false;
                }
            }

            // Re-submit URB if still streaming
            if (g_running.load()) {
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

    return 0;
}
