/*
 * Copyright (C) 2022-2025 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

#define LOG_TAG "UdfpsHandler.xiaomi_sm8650"

#include <aidl/android/hardware/biometrics/fingerprint/BnFingerprint.h>
#include <android-base/logging.h>
#include <android-base/properties.h>
#include <android-base/unique_fd.h>

#include <fcntl.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <sys/ioctl.h>
#include <atomic>
#include <bitset>
#include <chrono>
#include <thread>

#include "DisplayEvent.h"
#include <linux/xiaomi_touch.h>

#include "UdfpsHandler.h"

#define COMMAND_NIT 10
#define TARGET_BRIGHTNESS_OFF 0
#define TARGET_BRIGHTNESS_1000NIT 1
#define TARGET_BRIGHTNESS_110NIT 6

#define LOW_BRIGHTNESS_THRESHHOLD 100

#define COMMAND_FOD_PRESS_STATUS 1
#define COMMAND_FOD_PRESS_X 2
#define COMMAND_FOD_PRESS_Y 3
#define PARAM_FOD_PRESSED 1
#define PARAM_FOD_RELEASED 0

#define DISP_FEATURE_PATH "/dev/mi_display/disp_feature"
#define TOUCH_DEV_PATH "/dev/xiaomi-touch"

using ::aidl::android::hardware::biometrics::fingerprint::AcquiredInfo;

namespace {

struct disp_base displayBasePrimary = {
        .flag = 0,
        .disp_id = MI_DISP_PRIMARY,
};

}  // anonymous namespace

class XiaomiSM8650UdfpsHandler : public UdfpsHandler {
  public:
    ~XiaomiSM8650UdfpsHandler() override {
        if (!mEventThread.joinable()) return;
        if (TEMP_FAILURE_RETRY(eventfd_write(mStopFd.get(), 1)) < 0) {
            PLOG(ERROR) << "Failed to signal FOD event listener";
        }
        mEventThread.join();
    }

    void init(fingerprint_device_t* device) {
        mDevice = device;
        disp_fd_ = android::base::unique_fd(open(DISP_FEATURE_PATH, O_RDWR));
        touch_fd_ = android::base::unique_fd(open(TOUCH_DEV_PATH, O_RDWR));

        mStopFd.reset(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK));
        if (mStopFd.get() < 0) {
            PLOG(ERROR) << "Failed to create FOD listener stop fd";
            return;
        }

        mEventThread = std::thread([this]() {
            android::base::unique_fd fd(open(DISP_FEATURE_PATH, O_RDWR | O_CLOEXEC | O_NONBLOCK));
            if (fd < 0) {
                PLOG(ERROR) << "Failed to open " << DISP_FEATURE_PATH;
                return;
            }

            // Register for FOD events
            struct disp_event_req displayEventRequest = {
                    .base = displayBasePrimary,
                    .type = MI_DISP_EVENT_FOD,
            };
            if (ioctl(fd.get(), MI_DISP_IOCTL_REGISTER_EVENT, &displayEventRequest) < 0) {
                LOG(ERROR) << "failed to register FOD event";
                return;
            }

            struct pollfd fds[] = {
                    {fd.get(), POLLIN, 0},
                    {mStopFd.get(), POLLIN, 0},
            };

            while (true) {
                if (TEMP_FAILURE_RETRY(poll(fds, 2, -1)) < 0) {
                    PLOG(ERROR) << "Failed to poll " << DISP_FEATURE_PATH;
                    return;
                }
                if (fds[1].revents) return;

                if (!(fds[0].revents & POLLIN)) {
                    LOG(ERROR) << "Display event fd unavailable: " << fds[0].revents;
                    return;
                }
                auto value = xiaomi::readDisplayEvent(fd.get(), MI_DISP_EVENT_FOD);
                if (!value) return;
                LOG(DEBUG) << "received data: " << std::bitset<8>(*value);

                bool localHbmUiReady = *value & LOCAL_HBM_UI_READY;
                bool requestLowBrightnessCapture = *value & FOD_LOW_BRIGHTNESS_CAPTURE;

                mDevice->extCmd(mDevice, COMMAND_NIT,
                                localHbmUiReady
                                        ? (requestLowBrightnessCapture ? TARGET_BRIGHTNESS_110NIT
                                                                       : TARGET_BRIGHTNESS_1000NIT)
                                        : TARGET_BRIGHTNESS_OFF);
            }
        });
    }

    void onFingerDown(uint32_t x, uint32_t y, float /*minor*/, float /*major*/) {
        if (std::chrono::steady_clock::now() < mIgnoreFingerDownUntil.load()) return;
        LOG(DEBUG) << __func__ << "x: " << x << ", y: " << y;

        mDevice->extCmd(mDevice, COMMAND_FOD_PRESS_X, x);
        mDevice->extCmd(mDevice, COMMAND_FOD_PRESS_Y, y);
        mDevice->extCmd(mDevice, COMMAND_FOD_PRESS_STATUS, PARAM_FOD_PRESSED);

        // Update fod_finger_state node in case hwmodule polls it
        struct touch_mode_request touchRequest = {
                .mode = TOUCH_MODE_FOD_FINGER_STATE,
                .value = 1,
        };
        ioctl(touch_fd_.get(), TOUCH_IOC_SET_CUR_VALUE, &touchRequest);

        // Request HBM
        struct disp_local_hbm_req displayLhbmRequest = {
                .base = displayBasePrimary,
                .local_hbm_value = LHBM_TARGET_BRIGHTNESS_WHITE_1000NIT,
        };
        ioctl(disp_fd_.get(), MI_DISP_IOCTL_SET_LOCAL_HBM, &displayLhbmRequest);
    }

    void onFingerUp() {
        LOG(DEBUG) << __func__;

        mDevice->extCmd(mDevice, COMMAND_FOD_PRESS_X, 0);
        mDevice->extCmd(mDevice, COMMAND_FOD_PRESS_Y, 0);
        mDevice->extCmd(mDevice, COMMAND_FOD_PRESS_STATUS, PARAM_FOD_RELEASED);

        // Disable HBM
        struct disp_local_hbm_req displayLhbmRequest = {
                .base = displayBasePrimary,
                .local_hbm_value = LHBM_TARGET_BRIGHTNESS_OFF_FINGER_UP,
        };
        ioctl(disp_fd_.get(), MI_DISP_IOCTL_SET_LOCAL_HBM, &displayLhbmRequest);

        // Update fod_finger_state node in case hwmodule polls it
        struct touch_mode_request touchRequest = {
                .mode = TOUCH_MODE_FOD_FINGER_STATE,
                .value = 0,
        };
        ioctl(touch_fd_.get(), TOUCH_IOC_SET_CUR_VALUE, &touchRequest);
    }

    void onAcquired(int32_t result, int32_t vendorCode) {
        LOG(DEBUG) << __func__ << " result: " << result << " vendorCode: " << vendorCode;
        switch (static_cast<AcquiredInfo>(result)) {
            case AcquiredInfo::GOOD:
            case AcquiredInfo::PARTIAL:
            case AcquiredInfo::INSUFFICIENT:
            case AcquiredInfo::SENSOR_DIRTY:
            case AcquiredInfo::TOO_SLOW:
            case AcquiredInfo::TOO_FAST:
            case AcquiredInfo::TOO_DARK:
            case AcquiredInfo::TOO_BRIGHT:
            case AcquiredInfo::IMMOBILE:
            case AcquiredInfo::LIFT_TOO_SOON:
                onFingerUp();
                break;
            default:
                break;
        }
    }

    void onAuthenticationSucceeded() {
        mIgnoreFingerDownUntil.store(std::chrono::steady_clock::now() +
                                     std::chrono::milliseconds(500));
        onFingerUp();
    }

    void onAuthenticationFailed() { onFingerUp(); }

  private:
    fingerprint_device_t* mDevice;
    android::base::unique_fd disp_fd_;
    android::base::unique_fd touch_fd_;
    android::base::unique_fd mStopFd;
    std::thread mEventThread;
    std::atomic<std::chrono::steady_clock::time_point> mIgnoreFingerDownUntil{
            std::chrono::steady_clock::time_point::min()};
};

static UdfpsHandler* create() {
    return new XiaomiSM8650UdfpsHandler();
}

static void destroy(UdfpsHandler* handler) {
    delete handler;
}

extern "C" UdfpsHandlerFactory UDFPS_HANDLER_FACTORY = {
        .create = create,
        .destroy = destroy,
};
