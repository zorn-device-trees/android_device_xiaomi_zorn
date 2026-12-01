// SPDX-License-Identifier: Apache-2.0

#pragma once

#include <android-base/logging.h>
#include <display/drm/mi_disp.h>
#include <unistd.h>

#include <cstdint>
#include <optional>

namespace xiaomi {

// Each fd subscribes to one event type. The zorn display driver sends a
// 32-bit value for both power and FOD events and supports split reads.
inline std::optional<uint32_t> readDisplayEvent(int fd, uint32_t expectedType) {
    disp_event header;
    const ssize_t headerSize = TEMP_FAILURE_RETRY(read(fd, &header, sizeof(header)));
    if (headerSize != static_cast<ssize_t>(sizeof(header))) {
        LOG(ERROR) << "Failed to read display event header";
        return std::nullopt;
    }

    uint32_t value;
    if (header.type != expectedType || header.length != sizeof(header) + sizeof(value)) {
        LOG(ERROR) << "Unexpected display event type " << header.type << ", length "
                   << header.length;
        return std::nullopt;
    }
    const ssize_t payloadSize = TEMP_FAILURE_RETRY(read(fd, &value, sizeof(value)));
    if (payloadSize != static_cast<ssize_t>(sizeof(value))) {
        LOG(ERROR) << "Failed to read display event payload";
        return std::nullopt;
    }
    return value;
}

}  // namespace xiaomi
