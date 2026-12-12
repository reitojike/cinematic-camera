#include <jni.h>
#include <libraw/libraw.h>
#include <omp.h>
#include <sys/stat.h>
#include <unistd.h>
#include <algorithm>
#include <cerrno>
#include <cmath>
#include <cstdint>
#include <memory>
#include <new>
#include <stdexcept>
#include "w1_decode.h"
#include "as_shot_xy.h"
#include "original_raster_sink.h"
#include <fcntl.h>

namespace {
constexpr uint64_t kMaxFileBytes = 64ULL * 1024 * 1024;
// Fix LibRaw's OpenMP decode thread count at 4 based on benchmark results.
constexpr int kDecodeThreads = 4;

void applyDecodeOpenMpSettings() {
    omp_set_dynamic(0);
    omp_set_num_threads(kDecodeThreads);
    kmp_set_blocktime(0);
}

struct Cancellation {
    JNIEnv* env;
    jobject signal;
    jmethodID isCancelled;
    bool cancelled() const {
        return env->ExceptionCheck() || env->CallBooleanMethod(signal, isCancelled);
    }
};

int progress(void* state, LibRaw_progress, int, int) {
    return static_cast<Cancellation*>(state)->cancelled() ? 1 : 0;
}

void throwIOException(JNIEnv* env, const char* message) {
    if (env->ExceptionCheck()) return;
    jclass exceptionClass = env->FindClass("java/io/IOException");
    if (!exceptionClass) return;
    env->ThrowNew(exceptionClass, message);
    env->DeleteLocalRef(exceptionClass);
}

void fail(const char* code) { throw std::runtime_error(code); }
void check(int result) {
    if (result == LIBRAW_SUCCESS) return;
    if (result == LIBRAW_CANCELLED_BY_CALLBACK) fail("DNG_CANCELLED");
    if (result == LIBRAW_UNSUFFICIENT_MEMORY || result == LIBRAW_MEMPOOL_OVERFLOW) fail("DNG_MEMORY");
    if (result == LIBRAW_TOO_BIG) fail("DNG_LIMIT");
    fail("DNG_UNSUPPORTED");
}

void decodeDng(JNIEnv* env, jint fd, jobject signal, cinematic::OriginalRasterSink& original,
               bool geometryOnly = false) {
    if (fd < 0 || !signal) fail("DNG_UNSUPPORTED");
    Cancellation cancel{env, signal, env->GetMethodID(env->GetObjectClass(signal), "isCanceled", "()Z")};
    if (!cancel.isCancelled || cancel.cancelled()) fail("DNG_CANCELLED");
    struct stat file{};
    if (fstat(fd, &file) || !S_ISREG(file.st_mode) || file.st_size <= 0) fail("DNG_SOURCE");
    if (static_cast<uint64_t>(file.st_size) > kMaxFileBytes) fail("DNG_LIMIT");
    // A bounded in-memory snapshot avoids SIGBUS if an external provider truncates the file.
    // pread also preserves the provider's descriptor offset; no persistent DNG copy is made.
    constexpr size_t kReadChunkBytes = 2 * 1024 * 1024;
    const auto encodedSize = static_cast<size_t>(file.st_size);
    // Every byte is filled by pread before either parser or LibRaw sees the snapshot.
    std::unique_ptr<unsigned char[]> encoded(new unsigned char[encodedSize]);
    for (size_t offset = 0; offset < encodedSize;) {
        if (cancel.cancelled()) fail("DNG_CANCELLED");
        ssize_t read;
        do {
            read = pread(fd, encoded.get() + offset, std::min(kReadChunkBytes, encodedSize - offset), offset);
        } while (read == -1 && errno == EINTR);
        if (read <= 0) fail("DNG_SOURCE");
        offset += static_cast<size_t>(read);
    }

    // Construct after encoded: LibRaw releases all references before the snapshot is destroyed.
    cinematic::AsShotXyMetadata asShotMetadata(encodedSize);
    LibRaw raw(LIBRAW_OPTIONS_NO_DATAERR_CALLBACK);
    raw.set_exifparser_handler(cinematic::AsShotXyMetadata::capture, &asShotMetadata);
    raw.imgdata.rawparams.max_raw_memory_mb = 512;
    raw.set_progress_handler(progress, &cancel);
    const int opened = raw.open_buffer(encoded.get(), encodedSize);
    check(opened); // Preserve LibRaw cancellation/memory/source failures over partial metadata errors.
    original.parse({reinterpret_cast<const char*>(encoded.get()), encodedSize}, raw);
    std::array<float, 3> requestedWb{};
    bool whiteXyCompat = false;
    if (cancel.cancelled()) fail("DNG_CANCELLED");
    const auto& identity = raw.imgdata.idata;
    const auto& sizes = raw.imgdata.sizes;
    const uint64_t count = static_cast<uint64_t>(sizes.raw_width) * sizes.raw_height;
    if (!count || count > 32'000'000) fail("DNG_LIMIT");
    // DefaultScale can otherwise amplify an accepted RAW during LibRaw's stretch().
    // First preview route supports square pixels and no Fuji diagonal-layout expansion.
    if (!std::isfinite(sizes.pixel_aspect) || sizes.pixel_aspect != 1.0 || raw.is_fuji_rotated() ||
        !sizes.width || !sizes.height || sizes.width > sizes.raw_width || sizes.height > sizes.raw_height)
        fail("DNG_UNSUPPORTED");
    // First route is single-frame three-colour Bayer DNG; no thumbnails or arbitrary RAW formats.
    if (!identity.dng_version || identity.raw_count != 1 || identity.colors != 3 ||
        identity.filters == 0 || identity.filters == 9 || identity.is_foveon) fail("DNG_UNSUPPORTED");
    if (geometryOnly) {
        // Reuse the exact original TIFF/LibRaw geometry gates; no unpack, processing or image allocation.
        // applyCrop and actual image dimensions remain mandatory later in the full decode path.
        if (cancel.cancelled()) fail("DNG_CANCELLED");
        return;
    }
    // Missing camera WB may trigger LibRaw's automatic fallback even with use_auto_wb=0.
    for (int c = 0; c < 3; ++c)
        if (!std::isfinite(raw.imgdata.color.cam_mul[c]) || raw.imgdata.color.cam_mul[c] <= .00001f)
            whiteXyCompat = true;
    if (whiteXyCompat) requestedWb = asShotMetadata.requestedWb(raw.imgdata.color);

    auto& params = raw.imgdata.params;
    params.half_size = original.isHalfPreview() ? 1 : 0;
    params.use_fuji_rotate = 0; // No geometry expansion; EXIF orientation is applied by make_mem_image.
    params.output_color = 1; // LibRaw linear sRGB/D65, not camera RGB or R7 base.
    params.output_bps = 16;
    params.gamm[0] = params.gamm[1] = 1.0;
    params.use_camera_wb = !whiteXyCompat ? 1 : 0;
    params.use_auto_wb = 0;
    if (whiteXyCompat) {
        params.user_mul[0] = requestedWb[0];
        params.user_mul[1] = 1.f;
        params.user_mul[2] = requestedWb[2];
        params.user_mul[3] = 1.f;
    }
    params.no_auto_bright = 1;
    params.no_auto_scale = 0;
    params.bright = 1.f;
    params.exp_shift = 1.f;
    params.exp_preser = 0.f;
    params.adjust_maximum_thr = 0.f;
    params.highlight = 0;
    params.fbdd_noiserd = 0;
    params.threshold = 0.f;
    params.med_passes = 0;
    check(raw.unpack());
    if (raw.error_count()) fail("DNG_UNSUPPORTED");
    original.applyCrop(raw);
    if (whiteXyCompat) {
        // raw2image_start restores this exact colour state; attest the matrix that will be used.
        asShotMetadata.requestedWb(raw.imgdata.rawdata.color);
        try { cinematic::validateW1Processing(raw.imgdata.rawdata.color, requestedWb); }
        catch (const std::runtime_error&) { fail("DNG_UNSUPPORTED"); }
    }
    applyDecodeOpenMpSettings();
    check(raw.dcraw_process());
    if (!original.isHalfPreview()) original.setDecodeThreads(kDecodeThreads);
    if (raw.error_count()) fail("DNG_UNSUPPORTED");
    original.validateProcessedGeometry(raw);
    int error = 0;
    std::unique_ptr<libraw_processed_image_t, decltype(&LibRaw::dcraw_clear_mem)> image(
        raw.dcraw_make_mem_image(&error), LibRaw::dcraw_clear_mem);
    check(error);
    if (!image || image->type != LIBRAW_IMAGE_BITMAP || image->bits != 16 || image->colors != 3 ||
        !image->width || !image->height ||
        image->data_size != static_cast<uint64_t>(image->width) * image->height * 6) fail("DNG_UNSUPPORTED");
    // File output keeps full RGB outside Java. Free RAW/snapshot before row writes.
    raw.recycle();
    encoded.reset();
    original.write(*image, [&] { if (cancel.cancelled()) fail("DNG_CANCELLED"); });
}
} // namespace

extern "C" JNIEXPORT jintArray JNICALL
Java_dev_cinematic_p0_raw_original_NativeOriginalRaster_preflight24(JNIEnv* env, jobject, jint fd, jobject signal) {
    try {
        cinematic::OriginalRasterSink sink(-1); // Metadata-only: no output descriptor or raster owner.
        decodeDng(env, fd, signal, sink, true);
        if (env->ExceptionCheck()) return nullptr;
        const auto geometry = sink.preflightGeometry();
        jintArray result = env->NewIntArray(static_cast<jsize>(geometry.size()));
        if (!result) return nullptr;
        env->SetIntArrayRegion(result, 0, static_cast<jsize>(geometry.size()), geometry.data());
        return env->ExceptionCheck() ? nullptr : result;
    } catch (const std::bad_alloc&) {
        throwIOException(env, "DNG_MEMORY");
    } catch (const std::exception& error) {
        throwIOException(env, error.what());
    } catch (...) {
        throwIOException(env, "DNG_UNSUPPORTED");
    }
    return nullptr;
}

namespace {
jstring decodeRaster(JNIEnv* env, jint fd, jint outputFd, jobject signal, cinematic::OriginalRasterSink::Output mode) {
    try {
        struct stat source{}, target{};
        const int flags = fcntl(outputFd, F_GETFL);
        if (fd < 0 || outputFd < 0 || flags < 0 || (flags & O_ACCMODE) == O_RDONLY ||
            fstat(fd, &source) || fstat(outputFd, &target) || !S_ISREG(target.st_mode) || target.st_size != 0 ||
            (source.st_dev == target.st_dev && source.st_ino == target.st_ino)) fail("ORIGINAL_RASTER_TARGET");
        cinematic::OriginalRasterSink sink(outputFd, mode);
        decodeDng(env, fd, signal, sink);
        if (env->ExceptionCheck()) return nullptr;
        return env->NewStringUTF(sink.report().c_str());
    } catch (const std::bad_alloc&) {
        throwIOException(env, "DNG_MEMORY");
    } catch (const std::exception& error) {
        throwIOException(env, error.what());
    } catch (...) {
        throwIOException(env, "DNG_UNSUPPORTED");
    }
    return nullptr;
}
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cinematic_p0_raw_original_NativeOriginalRaster_decode24(JNIEnv* env, jobject, jint fd, jint outputFd, jobject signal) {
    return decodeRaster(env, fd, outputFd, signal, cinematic::OriginalRasterSink::Output::Full);
}

extern "C" JNIEXPORT jstring JNICALL
Java_dev_cinematic_p0_raw_original_NativeOriginalRaster_decodeHalfPreview(JNIEnv* env, jobject, jint fd, jint outputFd, jobject signal) {
    return decodeRaster(env, fd, outputFd, signal, cinematic::OriginalRasterSink::Output::HalfPreview);
}
