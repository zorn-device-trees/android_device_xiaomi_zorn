// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <android-base/logging.h>
#include <display/drm/mi_disp.h>
#include <unistd.h>

#include <cstdint>
#include <optional>

namespace xiaomi {

// Each fd subscribes to one event type. The zorn driver delivers a header
// followed by a 32-bit value for both power and FOD events.
inline std::optional<uint32_t> readDisplayEvent(int fd, uint32_t expectedType) {
    struct {
        disp_event header;
        uint32_t value;
    } event;
    static_assert(sizeof(event) == sizeof(disp_event) + sizeof(uint32_t));
    const ssize_t size = TEMP_FAILURE_RETRY(read(fd, &event, sizeof(event)));
    if (size < 0) {
        PLOG(ERROR) << "Failed to read display event";
        return std::nullopt;
    }
    if (size != static_cast<ssize_t>(sizeof(event))) {
        LOG(ERROR) << "Incomplete display event: " << size << " bytes";
        return std::nullopt;
    }
    if (event.header.type != expectedType || event.header.length != sizeof(event)) {
        LOG(ERROR) << "Unexpected display event type " << event.header.type << ", length "
                   << event.header.length;
        return std::nullopt;
    }
    return event.value;
}

}  // namespace xiaomi
