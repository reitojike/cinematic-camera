#pragma once

#include <libraw/libraw.h>
#include <array>

namespace cinematic {
// Reject arithmetic outside LibRaw's signed-int scale/RGB conversion range.
void validateW1Processing(const libraw_colordata_t&, const std::array<float, 3>&);
} // namespace cinematic
