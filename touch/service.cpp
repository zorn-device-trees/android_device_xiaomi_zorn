// SPDX-License-Identifier: Apache-2.0

#include <aidl/vendor/lineage/touch/BnTouchscreenGesture.h>
#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/unique_fd.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <fcntl.h>
#include <linux/input-event-codes.h>

#include <cstdlib>
#include <string>
#include <vector>

namespace {

using aidl::vendor::lineage::touch::BnTouchscreenGesture;
using aidl::vendor::lineage::touch::Gesture;

constexpr int kSingleTapId = 0;
constexpr char kSingleTapEnablePath[] = "/sys/class/touch/touch_dev/gesture_single_tap_enabled";

class TouchscreenGesture final : public BnTouchscreenGesture {
  public:
    ndk::ScopedAStatus getSupportedGestures(std::vector<Gesture>* gestures) override {
        Gesture singleTap;
        singleTap.id = kSingleTapId;
        singleTap.name = "single_tap";
        singleTap.keycode = KEY_GOTO;
        *gestures = {singleTap};
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus setGestureEnabled(const Gesture& gesture, bool enabled) override {
        if (gesture.id != kSingleTapId) {
            return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_ARGUMENT);
        }

        android::base::unique_fd fd(open(kSingleTapEnablePath, O_WRONLY | O_CLOEXEC));
        if (fd.get() < 0 || !android::base::WriteStringToFd(enabled ? "1" : "0", fd)) {
            PLOG(ERROR) << "Failed to configure single tap";
            return ndk::ScopedAStatus::fromExceptionCode(EX_ILLEGAL_STATE);
        }

        return ndk::ScopedAStatus::ok();
    }
};

}  // namespace

int main() {
    ABinderProcess_setThreadPoolMaxThreadCount(0);
    auto service = ndk::SharedRefBase::make<TouchscreenGesture>();
    const std::string instance = std::string(TouchscreenGesture::descriptor) + "/default";
    CHECK_EQ(AServiceManager_addService(service->asBinder().get(), instance.c_str()), STATUS_OK);
    ABinderProcess_joinThreadPool();
    return EXIT_FAILURE;
}
