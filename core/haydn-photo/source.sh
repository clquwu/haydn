# What libhaydn_photo.so is built from. core/scripts/build_android_photo.sh gets it and checks it.
# To take a newer version, change the commits, run the script, and look at what changed before you put its new hash here.
JPEGLI=c7d342c25d3587ac0110c915989ad94f414b6c8d
HIGHWAY=271a9a0ed9de1232d9117f1572c3fe28f8542ec1
LIBJPEG=8ecba3647edb6dd940463fedf38ca33a8e2a73d1 # only two of its headers, for the names of types
NDK=27.1.12297006
# Everything that the compiler can see, sorted by name.
SOURCE_FOLDERS="jpegli/lib/base jpegli/lib/jpegli highway/hwy libjpeg/jpeglib.h libjpeg/jmorecfg.h"
SOURCE_SHA256=cf92aa3f5f3c05231edc6215b64c7b863fe4cb4d95e34b58a82e2b1acdec9674
# Without decode*, idct, upsample, render, color_quantize and source_manager, which read JPEGs.
JPEGLI_PARTS="adaptive_quantization bit_writer bitstream color_transform common downsample encode encode_finish encode_streaming entropy_coding error huffman input memory_manager quant simd"
HIGHWAY_PARTS="abort aligned_allocator per_target targets"
