/*
 * Copyright (C) 2024 The LineageOS Project
 *
 * SPDX-License-Identifier: Apache-2.0
 */

#define LOG_TAG "SensorNotifier"

#include "SensorNotifier.h"

#include <android-base/logging.h>
#include <sys/eventfd.h>

#include <algorithm>

using android::hardware::sensors::V1_0::SensorFlagBits;
using android::hardware::sensors::V1_0::SensorInfo;

SensorNotifier::SensorNotifier(sp<ISensorManager> manager) : mManager(manager) {}

SensorNotifier::~SensorNotifier() {
    if (mQueue != nullptr) {
        /*
         * Free the event queue.
         * kernel calls decStrong() on server side implementation of IEventQueue,
         * hence resources (including the callback) are freed as well.
         */
        mQueue = nullptr;
    }
}

Result SensorNotifier::initializeSensorQueue(std::string typeAsString, bool wakeup,
                                             sp<IEventQueueCallback> callback) {
    Result res = Result::UNKNOWN_ERROR;
    std::vector<SensorInfo> sensorList;

    auto listStatus = mManager->getSensorList([&sensorList, &res](const auto& l, auto r) {
        sensorList = l;
        res = r;
    });
    if (!listStatus.isOk()) {
        LOG(ERROR) << "Failed to get sensors: " << listStatus.description();
        return Result::NO_INIT;
    }
    if (res != Result::OK) {
        LOG(ERROR) << "failed to get sensors list";
        return res;
    }
    auto it = std::find_if(sensorList.begin(), sensorList.end(),
                           [&typeAsString, &wakeup](const SensorInfo& sensor) {
                               return (sensor.typeAsString == typeAsString) &&
                                      ((sensor.flags & SensorFlagBits::WAKE_UP) == wakeup);
                           });

    if (it != sensorList.end()) {
        mSensorHandle = it->sensorHandle;
    } else {
        LOG(ERROR) << "failed to get " << typeAsString << " sensor with wake-up: " << wakeup;
        return Result::NOT_EXIST;
    }

    sp<IEventQueue> queue;
    auto queueStatus = mManager->createEventQueue(callback, [&queue, &res](const auto& q, auto r) {
        queue = q;
        res = r;
    });
    if (!queueStatus.isOk()) {
        LOG(ERROR) << "Failed to create event queue: " << queueStatus.description();
        return Result::NO_INIT;
    }
    if (res != Result::OK || queue == nullptr) {
        LOG(ERROR) << "Failed to create event queue for " << typeAsString;
        return res == Result::OK ? Result::NO_INIT : res;
    }

    mQueue = queue;
    return Result::OK;
}

void SensorNotifier::activate() {
    if (mQueue == nullptr || mThread.joinable()) return;
    mStopFd.reset(eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK));
    if (mStopFd.get() < 0) {
        PLOG(ERROR) << "Failed to create notifier stop fd";
        return;
    }
    mThread = std::thread([this]() {
        notify();
        auto status = mQueue->disableSensor(mSensorHandle);
        if (!status.isOk()) {
            LOG(ERROR) << "Failed to disable sensor: " << status.description();
        }
    });
}

bool SensorNotifier::waitForEvent(std::vector<pollfd>& fds) {
    if (TEMP_FAILURE_RETRY(poll(fds.data(), fds.size(), -1)) < 0) {
        PLOG(ERROR) << "Failed to poll sensor notifier fds";
        return false;
    }
    if (fds.back().revents) return false;

    for (const auto& fd : fds) {
        // sysfs reports POLLERR alongside POLLPRI when a value changes.
        if (fd.revents && !(fd.revents & fd.events)) {
            LOG(ERROR) << "Sensor notifier fd unavailable: " << fd.revents;
            return false;
        }
    }
    return true;
}

void SensorNotifier::deactivate() {
    if (!mThread.joinable()) return;
    if (TEMP_FAILURE_RETRY(eventfd_write(mStopFd.get(), 1)) < 0) {
        PLOG(ERROR) << "Failed to signal notifier stop";
    }
    mThread.join();
    mStopFd.reset();
}
