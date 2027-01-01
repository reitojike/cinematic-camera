#pragma once
#include <libraw/libraw.h>
#include <string_view>
#include <string>
#include <functional>
#include <cstdint>
#include <array>

namespace cinematic {
/** Separate preliminary original-size entry. Never a completed/publishable result. */
class OriginalRasterSink {
public:
    enum class Output { Full, HalfPreview };
    explicit OriginalRasterSink(int output, Output mode = Output::Full) : outputFd(output), mode(mode) {}
    bool isHalfPreview() const { return mode == Output::HalfPreview; }
    void setDecodeThreads(int value) { decodeThreads = value; }
    void parse(std::string_view, const LibRaw&);
    void applyCrop(LibRaw&) const;
    void validateProcessedGeometry(const LibRaw&) const;
    void write(const libraw_processed_image_t&, const std::function<void()>&) const;
    std::string report() const;
    // Expected geometry from the existing parser, not processed-pixel observations.
    std::array<int, 14> preflightGeometry() const;
private:
    bool needsCropbox(const LibRaw&) const;
    int outputFd;
    const Output mode;
    int decodeThreads = 0;
    unsigned outputWidth() const;
    unsigned outputHeight() const;
    unsigned rawWidth = 0, rawHeight = 0, orientation = 1;
    std::array<int, 4> activeArea{};
    unsigned left = 0, top = 0, width = 0, height = 0;
};
}
