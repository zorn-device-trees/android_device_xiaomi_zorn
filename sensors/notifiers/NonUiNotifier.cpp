/*
 * Copyright (C) 2024 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

#define LOG_TAG "NonUiNotifier"

#include "NonUiNotifier.h"

#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <linux/xiaomi_touch.h>
#include <fcntl.h>
#include <poll.h>
#include <sys/ioctl.h>

#include "SensorNotifierUtils.h"

static const std::string kTouchDevice = "/dev/xiaomi-touch";

using android::hardware::Return;
using android::hardware::Void;
using android::hardware::sensors::V1_0::Event;

namespace {

class NonUiSensorCallback : public IEventQueueCallback {
  public:
    NonUiSensorCallback() {
        touch_fd_ = android::base::unique_fd(open(kTouchDevice.c_str(), O_RDWR));
        if (touch_fd_.get() == -1) {
            LOG(ERROR) << "failed to open " << kTouchDevice;
        }
    }

    Return<void> onEvent(const Event& e) {
        struct touch_mode_request request = {
            .mode = TOUCH_MODE_NONUI_MODE,
            .value = static_cast<int>(e.u.scalar),
        };
        ioctl(touch_fd_.get(), TOUCH_IOC_SET_CUR_VALUE, &request);

        return Void();
    }

  private:
    android::base::unique_fd touch_fd_;
};

}  // namespace

NonUiNotifier::NonUiNotifier(sp<ISensorManager> manager) : SensorNotifier(manager) {
    initializeSensorQueue("xiaomi.sensor.nonui", true, new NonUiSensorCallback());
}

NonUiNotifier::~NonUiNotifier() {
    deactivate();
}

void NonUiNotifier::notify() {
    // Enable states of touchscreen sensors
    const std::vector<const char*> paths = {
            "/sys/class/touch/touch_dev/fod_longpress_gesture_enabled",
            "/sys/class/touch/touch_dev/gesture_single_tap_enabled",
            "/sys/class/touch/touch_dev/gesture_double_tap_enabled"};

    std::vector<pollfd> pollfds;
    for (const char* path : paths) {
        int fd = open(path, O_RDONLY);
        if (fd < 0) {
            LOG(WARNING) << "path not available: " << path << " , err: " << fd;
            continue;
        }

        pollfds.push_back({
                .fd = fd,
                .events = POLLPRI,
                .revents = 0,
        });
    }

    if (pollfds.empty()) {
        LOG(ERROR) << "no touch gesture nodes found";
        return;
    }

    // A newly created event queue has no enabled sensors.
    bool sensorEnabled = false;
    const size_t gestureCount = pollfds.size();
    pollfds.push_back({mStopFd.get(), POLLIN, 0});
    while (true) {
        // Read once before polling to pick up gestures enabled before startup.
        bool enabled = false;
        for (size_t i = 0; i < gestureCount; ++i) {
            // Reading acknowledges POLLPRI, even if another gesture is already enabled.
            if (readBool(pollfds[i].fd)) {
                enabled = true;
            }
        }
        if (enabled != sensorEnabled) {
            Return<Result> res = enabled
                    ? mQueue->enableSensor(mSensorHandle, 20000 /* sample period */, 0 /* latency */)
                    : mQueue->disableSensor(mSensorHandle);
            if (!res.isOk()) {
                LOG(ERROR) << "sensor event queue died: " << res.description();
                break;
            }
            if (res == Result::OK) {
                sensorEnabled = enabled;
            } else {
                LOG(ERROR) << "failed to " << (enabled ? "enable" : "disable") << " sensor";
            }
        }
        if (!waitForEvent(pollfds)) break;
    }

    for (size_t i = 0; i < gestureCount; ++i) {
        close(pollfds[i].fd);
    }
}
