#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <unistd.h>
#include <poll.h>
#include <sys/ioctl.h>
#include <linux/usbdevice_fs.h>
#include <android/log.h>

#define LOG_TAG "FilTarUvcIso"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define NUM_URBS 8
#define PACKETS_PER_URB 32
#define MAX_FRAME_BYTES (4 * 1024 * 1024)

typedef struct {
    volatile int stopFlag;
    int fd;
} UvcStreamHandle;

static void emit_frame(JNIEnv *env, jobject callback, jmethodID onFrameMethod,
                       const uint8_t *buf, size_t len) {
    if (len < 16) return;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (!arr) {
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
        return;
    }
    (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)buf);
    (*env)->CallVoidMethod(env, callback, onFrameMethod, arr);
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    (*env)->DeleteLocalRef(env, arr);
}

JNIEXPORT jlong JNICALL
Java_com_flatcam_app_sony_UvcIsoNative_nativeCreateHandle(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    UvcStreamHandle *h = (UvcStreamHandle *)calloc(1, sizeof(UvcStreamHandle));
    return (jlong)(intptr_t)h;
}

JNIEXPORT void JNICALL
Java_com_flatcam_app_sony_UvcIsoNative_nativeStopHandle(JNIEnv *env, jclass clazz, jlong handlePtr) {
    (void)env;
    (void)clazz;
    UvcStreamHandle *h = (UvcStreamHandle *)(intptr_t)handlePtr;
    if (h) h->stopFlag = 1;
}

JNIEXPORT void JNICALL
Java_com_flatcam_app_sony_UvcIsoNative_nativeDestroyHandle(JNIEnv *env, jclass clazz, jlong handlePtr) {
    (void)env;
    (void)clazz;
    UvcStreamHandle *h = (UvcStreamHandle *)(intptr_t)handlePtr;
    if (h) free(h);
}

JNIEXPORT jint JNICALL
Java_com_flatcam_app_sony_UvcIsoNative_nativeSetInterface(
    JNIEnv *env, jclass clazz, jint fd, jint interfaceNum, jint altSetting) {
    (void)env;
    (void)clazz;
    struct usbdevfs_setinterface si;
    si.interface = (unsigned int)interfaceNum;
    si.altsetting = (unsigned int)altSetting;
    int rc = ioctl(fd, USBDEVFS_SETINTERFACE, &si);
    return (rc == 0) ? 0 : -errno;
}

/**
 * Runs a high-throughput Linux usbdevfs Isochronous UVC capture loop on the Android
 * UsbDeviceConnection file descriptor, reassembling UVC 1.0/1.1/1.5 payload frames in C
 * and delivering complete frames (MJPEG or YUY2) to Kotlin via callback.onFrame(byte[]).
 */
JNIEXPORT jint JNICALL
Java_com_flatcam_app_sony_UvcIsoNative_nativeRunIsoLoop(
    JNIEnv *env, jclass clazz, jlong handlePtr, jint fd,
    jint endpointAddr, jint packetSize, jint maxFrameBytes, jobject callback) {
    (void)clazz;
    UvcStreamHandle *handle = (UvcStreamHandle *)(intptr_t)handlePtr;
    if (!handle || fd < 0 || packetSize <= 0 || packetSize > 16384 || !callback) {
        return -EINVAL;
    }
    handle->fd = fd;
    handle->stopFlag = 0;

    jclass cbClass = (*env)->GetObjectClass(env, callback);
    jmethodID onFrameMethod = (*env)->GetMethodID(env, cbClass, "onFrame", "([B)V");
    if (!onFrameMethod) {
        LOGE("Callback missing onFrame([B)V");
        return -EINVAL;
    }

    size_t cap = (size_t)(maxFrameBytes > 65536 ? maxFrameBytes : MAX_FRAME_BYTES);
    if (cap > MAX_FRAME_BYTES) cap = MAX_FRAME_BYTES;
    uint8_t *frameBuf = (uint8_t *)malloc(cap);
    if (!frameBuf) return -ENOMEM;

    size_t urbStructSize = sizeof(struct usbdevfs_urb) +
                           (PACKETS_PER_URB * sizeof(struct usbdevfs_iso_packet_desc));
    size_t urbBufSize = (size_t)packetSize * PACKETS_PER_URB;

    struct usbdevfs_urb *urbs[NUM_URBS];
    uint8_t *urbBufs[NUM_URBS];
    int submitted[NUM_URBS];
    memset(urbs, 0, sizeof(urbs));
    memset(urbBufs, 0, sizeof(urbBufs));
    memset(submitted, 0, sizeof(submitted));

    int result = 0;
    int activeUrbs = 0;

    for (int i = 0; i < NUM_URBS; i++) {
        urbs[i] = (struct usbdevfs_urb *)calloc(1, urbStructSize);
        urbBufs[i] = (uint8_t *)malloc(urbBufSize);
        if (!urbs[i] || !urbBufs[i]) {
            result = -ENOMEM;
            goto cleanup;
        }
        urbs[i]->type = USBDEVFS_URB_TYPE_ISO;
        urbs[i]->endpoint = (unsigned char)(endpointAddr & 0xFF);
        urbs[i]->flags = USBDEVFS_URB_ISO_ASAP;
        urbs[i]->buffer = urbBufs[i];
        urbs[i]->buffer_length = (int)urbBufSize;
        urbs[i]->number_of_packets = PACKETS_PER_URB;
        urbs[i]->usercontext = (void *)(intptr_t)i;
        for (int p = 0; p < PACKETS_PER_URB; p++) {
            urbs[i]->iso_frame_desc[p].length = (unsigned int)packetSize;
        }
        if (ioctl(fd, USBDEVFS_SUBMITURB, urbs[i]) == 0) {
            submitted[i] = 1;
            activeUrbs++;
        } else {
            result = -errno;
            LOGE("Initial SUBMITURB[%d] failed: errno=%d (ep=0x%02x pkt=%d)",
                 i, errno, endpointAddr & 0xFF, packetSize);
            if (activeUrbs == 0) goto cleanup;
            break;
        }
    }

    LOGI("UVC ISO loop active: ep=0x%02x pkt=%d urbs=%d", endpointAddr & 0xFF, packetSize, activeUrbs);

    size_t frameLen = 0;
    int curFid = -1;
    int dropFrame = 0;
    int consecutiveErrors = 0;

    while (!handle->stopFlag && activeUrbs > 0) {
        struct pollfd pfd;
        pfd.fd = fd;
        pfd.events = POLLOUT;
        pfd.revents = 0;

        int pr = poll(&pfd, 1, 200);
        if (pr < 0) {
            if (errno == EINTR) continue;
            result = -errno;
            break;
        }
        if (pr == 0) continue; // timeout -> re-check stopFlag

        if (pfd.revents & (POLLERR | POLLHUP | POLLNVAL)) {
            result = -ENODEV;
            break;
        }

        while (!handle->stopFlag) {
            struct usbdevfs_urb *reaped = NULL;
            if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) < 0) {
                if (errno == EAGAIN) break;
                result = -errno;
                goto cleanup;
            }
            if (!reaped) break;

            int idx = (int)(intptr_t)reaped->usercontext;
            if (idx >= 0 && idx < NUM_URBS) {
                submitted[idx] = 0;
                activeUrbs--;
            }

            const uint8_t *base = (const uint8_t *)reaped->buffer;
            for (int p = 0; p < reaped->number_of_packets; p++) {
                struct usbdevfs_iso_packet_desc *desc = &reaped->iso_frame_desc[p];
                if (desc->status != 0 || desc->actual_length < 2) continue;

                const uint8_t *pkt = base + ((size_t)p * (size_t)packetSize);
                uint32_t act = desc->actual_length;
                uint8_t hlen = pkt[0];
                uint8_t bfh = pkt[1];

                if (hlen < 2 || hlen > act) continue;

                int fid = bfh & 0x01;
                int eof = (bfh & 0x02) != 0;
                int err = (bfh & 0x40) != 0;

                if (err) {
                    dropFrame = 1;
                    frameLen = 0;
                    continue;
                }

                if (curFid != -1 && fid != curFid) {
                    if (!dropFrame && frameLen > 0) {
                        emit_frame(env, callback, onFrameMethod, frameBuf, frameLen);
                    }
                    frameLen = 0;
                    dropFrame = 0;
                }
                curFid = fid;

                uint32_t payloadLen = act - hlen;
                if (payloadLen > 0 && !dropFrame) {
                    if (frameLen + payloadLen <= cap) {
                        memcpy(frameBuf + frameLen, pkt + hlen, payloadLen);
                        frameLen += payloadLen;
                    } else {
                        dropFrame = 1;
                        frameLen = 0;
                    }
                }

                if (eof) {
                    if (!dropFrame && frameLen > 0) {
                        emit_frame(env, callback, onFrameMethod, frameBuf, frameLen);
                    }
                    frameLen = 0;
                    dropFrame = 0;
                    curFid = -1;
                }
            }

            if (!handle->stopFlag && idx >= 0 && idx < NUM_URBS) {
                for (int p = 0; p < PACKETS_PER_URB; p++) {
                    reaped->iso_frame_desc[p].length = (unsigned int)packetSize;
                    reaped->iso_frame_desc[p].actual_length = 0;
                    reaped->iso_frame_desc[p].status = 0;
                }
                if (ioctl(fd, USBDEVFS_SUBMITURB, reaped) == 0) {
                    submitted[idx] = 1;
                    activeUrbs++;
                    consecutiveErrors = 0;
                } else {
                    consecutiveErrors++;
                    if (errno == ENODEV || consecutiveErrors > 8) {
                        result = -errno;
                        goto cleanup;
                    }
                }
            }
        }
    }

cleanup:
    for (int i = 0; i < NUM_URBS; i++) {
        if (submitted[i] && urbs[i]) {
            ioctl(fd, USBDEVFS_DISCARDURB, urbs[i]);
        }
    }
    // Reap discarded URBs briefly so kernel releases buffers cleanly before free().
    for (int tries = 0; tries < NUM_URBS * 2 && activeUrbs > 0; tries++) {
        struct usbdevfs_urb *reaped = NULL;
        if (ioctl(fd, USBDEVFS_REAPURBNDELAY, &reaped) == 0 && reaped) {
            int idx = (int)(intptr_t)reaped->usercontext;
            if (idx >= 0 && idx < NUM_URBS && submitted[idx]) {
                submitted[idx] = 0;
                activeUrbs--;
            }
        } else {
            usleep(5000);
        }
    }
    for (int i = 0; i < NUM_URBS; i++) {
        if (urbs[i]) free(urbs[i]);
        if (urbBufs[i]) free(urbBufs[i]);
    }
    free(frameBuf);
    return result;
}
