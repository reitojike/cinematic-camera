#include "w1_decode.h"
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <stdexcept>

namespace cinematic {
namespace {
[[noreturn]] void reject() { throw std::runtime_error("DNG_W1_METADATA"); }
bool finite(double value) { return std::isfinite(value); }

} // namespace

void validateW1Processing(const libraw_colordata_t& color, const std::array<float, 3>& wb) {
    // raw2image_start restores rawdata.color. With adjust_maximum_thr=0, exp_shift=1,
    // threshold=0 and no user black/saturation override, subtracting the sum below
    // is a conservative lower bound on the maximum reaching scale_colors().
    if (!color.maximum || color.maximum > 65535 || color.as_shot_wb_applied) reject();
    const auto& black = color.cblack;
    const uint64_t gridSize = static_cast<uint64_t>(black[4]) * black[5];
    if ((black[4] == 0) != (black[5] == 0) || gridSize > LIBRAW_CBLACK_SIZE - 6) reject();
    uint64_t gridMax = 0;
    for (uint64_t i = 0; i < gridSize; ++i) gridMax = std::max<uint64_t>(gridMax, black[6 + i]);
    const uint64_t totalBlack = static_cast<uint64_t>(color.black) +
        *std::max_element(black, black + 4) + gridMax;
    if (totalBlack >= color.maximum) reject();
    const auto [minimum, maximum] = std::minmax_element(wb.begin(), wb.end());
    const double ratio = static_cast<double>(*maximum) / *minimum;
    // At most 65535 in absolute value before scale, including negative black subtraction.
    // Half of INT_MAX leaves ample room for Float32 division/multiplication rounding.
    constexpr double safeInt = 1073741823.5;
    if (!finite(ratio) || 65535. * 65535. * ratio / (color.maximum - totalBlack) > safeInt) reject();
    for (const auto& row : color.rgb_cam) {
        double magnitude = 0;
        for (int c = 0; c < 3; ++c) {
            if (!std::isfinite(row[c])) reject();
            magnitude += std::abs(static_cast<double>(row[c]));
        }
        // output_color=1 uses the identity sRGB output matrix; RGB conversion has no offset.
        if (magnitude * 65535. > safeInt) reject();
    }
}

} // namespace cinematic
