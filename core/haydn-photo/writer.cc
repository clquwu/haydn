// Writes a photo as a progressive JPEG with jpegli, from pixels that Android has already decoded. There is no code here
// that reads a JPEG, so a file from somebody else never gets here.
#include <android/bitmap.h>
#include <jni.h>
#include <setjmp.h>

#include <cstdint>
#include <cstdlib>

#include "lib/jpegli/encode.h"

namespace {

struct Problem {
  jpeg_error_mgr base;
  jmp_buf back;
};

[[noreturn]] void GoBack(j_common_ptr info) { longjmp(reinterpret_cast<Problem*>(info->err)->back, 1); }
void SayNothing(j_common_ptr) {}
void SayNothingAbout(j_common_ptr, int) {}

// Collects what was written. jpegli's own one doesn't notice when the memory runs out.
struct Written {
  jpeg_destination_mgr base;
  uint8_t* bytes;
  size_t size;
};

boolean MoreRoom(j_compress_ptr info) {
  auto* to = reinterpret_cast<Written*>(info->dest);
  const size_t larger = to->size ? to->size * 2 : 1 << 20;
  auto* bytes = static_cast<uint8_t*>(realloc(to->bytes, larger));
  if (!bytes) GoBack(reinterpret_cast<j_common_ptr>(info));
  to->base.next_output_byte = bytes + to->size;
  to->base.free_in_buffer = larger - to->size;
  to->bytes = bytes;
  to->size = larger;
  return TRUE;
}
void Begin(j_compress_ptr info) { MoreRoom(info); }
void End(j_compress_ptr) {}

// Nothing in here has a destructor, because an error jumps out of it.
bool Write(const uint8_t* pixels, const AndroidBitmapInfo& size, int quality, bool full_color, const uint8_t* profile, unsigned profile_size,
           Written* to) {
  jpeg_compress_struct info = {};
  Problem problem;
  info.err = jpegli_std_error(&problem.base);
  problem.base.error_exit = GoBack;
  problem.base.output_message = SayNothing;
  problem.base.emit_message = SayNothingAbout;
  if (setjmp(problem.back)) {
    jpegli_destroy_compress(&info);
    return false;
  }
  jpegli_create_compress(&info);
  to->base.init_destination = Begin;
  to->base.empty_output_buffer = MoreRoom;
  to->base.term_destination = End;
  info.dest = &to->base;
  info.image_width = size.width;
  info.image_height = size.height;
  info.input_components = 4;
  info.in_color_space = JCS_EXT_RGBX;
  jpegli_set_defaults(&info);
  jpegli_set_quality(&info, quality, TRUE);
  info.comp_info[0].h_samp_factor = info.comp_info[0].v_samp_factor = full_color ? 1 : 2;
  jpegli_simple_progression(&info);
  jpegli_start_compress(&info, TRUE);
  if (profile_size > 0) jpegli_write_icc_profile(&info, profile, profile_size);
  while (info.next_scanline < info.image_height) {
    JSAMPROW row = const_cast<uint8_t*>(pixels) + static_cast<size_t>(info.next_scanline) * size.stride;
    jpegli_write_scanlines(&info, &row, 1);
  }
  jpegli_finish_compress(&info);
  jpegli_destroy_compress(&info);
  return true;
}

}  // namespace

// Null if it doesn't work, for example with other than 8 bits for each color. The caller then writes the photo another way.
extern "C" JNIEXPORT jbyteArray JNICALL Java_chat_haydn_shared_PhotoWriter_write(JNIEnv* env, jobject, jobject bitmap, jint bytes, jint quality,
                                                                               jboolean full_color, jbyteArray profile) {
  AndroidBitmapInfo size;
  if (AndroidBitmap_getInfo(env, bitmap, &size) != ANDROID_BITMAP_RESULT_SUCCESS) return nullptr;
  if (size.format != ANDROID_BITMAP_FORMAT_RGBA_8888 || size.width == 0 || size.height == 0 || size.width > 16384 || size.height > 16384) return nullptr;
  if (size.stride < size.width * 4 || bytes <= 0 || static_cast<uint64_t>(size.stride) * size.height > static_cast<uint64_t>(bytes)) return nullptr;
  const jsize profile_size = profile ? env->GetArrayLength(profile) : 0;
  auto* colors = static_cast<uint8_t*>(malloc(profile_size + 1));
  if (!colors) return nullptr;
  if (profile_size > 0) env->GetByteArrayRegion(profile, 0, profile_size, reinterpret_cast<jbyte*>(colors));
  void* pixels = nullptr;
  jbyteArray photo = nullptr;
  if (AndroidBitmap_lockPixels(env, bitmap, &pixels) == ANDROID_BITMAP_RESULT_SUCCESS) {
    Written to = {};
    const bool written = Write(static_cast<const uint8_t*>(pixels), size, quality, full_color, colors, profile_size, &to);
    AndroidBitmap_unlockPixels(env, bitmap);
    const size_t out_size = to.size - to.base.free_in_buffer;
    if (written && out_size > 0 && out_size < 0x7fffffff) {
      photo = env->NewByteArray(static_cast<jsize>(out_size));
      if (photo) env->SetByteArrayRegion(photo, 0, static_cast<jsize>(out_size), reinterpret_cast<const jbyte*>(to.bytes));
    }
    free(to.bytes);
  }
  free(colors);
  return photo;
}
