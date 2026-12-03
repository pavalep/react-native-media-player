#!/usr/bin/env bash
# build-ffmpeg-profiles.sh
#
# Builds curated playback-only FFmpeg n9.0 `libavcodec.so` and `libavfilter.so`
# for @simba-dev/react-native-media-player's `medium` and `light` native library
# profiles, while keeping upstream `mpv-android`'s `libmpv.so`, `libavformat.so`
# (mbedTLS 3.6.7 HTTPS + libxml2 DASH), `libavutil.so`, `libswscale.so`,
# `libswresample.so`, and `libavdevice.so` intact for 100% ABI & TLS parity.
#
# Usage:
#   ANDROID_NDK_HOME=/path/to/ndk TARGET_ABIS="arm64-v8a armeabi-v7a x86 x86_64" \
#     bash scripts/build-ffmpeg-profiles.sh <full_jnilibs_dir> <out_dir>
#
# Produces in <out_dir>:
#   - medium/android/src/main/jniLibs/<abi>/*.so
#   - light/android/src/main/jniLibs/<abi>/*.so

set -euo pipefail

FULL_JNILIBS_DIR="${1:?Usage: build-ffmpeg-profiles.sh <full_jnilibs_dir> <out_dir>}"
OUT_DIR="${2:?Usage: build-ffmpeg-profiles.sh <full_jnilibs_dir> <out_dir>}"

FFMPEG_TAG="${FFMPEG_TAG:-n9.0}"
FFMPEG_URL="https://github.com/FFmpeg/FFmpeg/archive/refs/tags/${FFMPEG_TAG}.tar.gz"
TARGET_ABIS="${TARGET_ABIS:-arm64-v8a armeabi-v7a x86 x86_64}"
ANDROID_API="${ANDROID_API:-24}"
HOST_TAG="linux-x86_64"
TOOLCHAIN="${ANDROID_NDK_HOME:?ANDROID_NDK_HOME must be set}/toolchains/llvm/prebuilt/${HOST_TAG}"
STRIP_BIN="${TOOLCHAIN}/bin/llvm-strip"
NM_BIN="${TOOLCHAIN}/bin/llvm-nm"
READELF_BIN="${TOOLCHAIN}/bin/llvm-readelf"
AR_BIN="${TOOLCHAIN}/bin/llvm-ar"
RANLIB_BIN="${TOOLCHAIN}/bin/llvm-ranlib"

WORK_DIR="$(pwd)/_ffmpeg_build"
SRC_DIR="${WORK_DIR}/FFmpeg-${FFMPEG_TAG}"

mkdir -p "${WORK_DIR}" "${OUT_DIR}"

# ── 1. Download FFmpeg n9.0 source once ─────────────────────────────────────
if [ ! -d "${SRC_DIR}" ]; then
  echo "Downloading FFmpeg ${FFMPEG_TAG} from ${FFMPEG_URL}..."
  curl -fsSL --retry 3 --retry-delay 5 -o "${WORK_DIR}/ffmpeg.tar.gz" "${FFMPEG_URL}"
  tar -xzf "${WORK_DIR}/ffmpeg.tar.gz" -C "${WORK_DIR}"
fi

# ── 2. Curated codec / filter definitions ───────────────────────────────────

MEDIUM_DECODERS="\
h264_mediacodec,hevc_mediacodec,vp8_mediacodec,vp9_mediacodec,av1_mediacodec,mpeg2_mediacodec,mpeg4_mediacodec,\
h264,hevc,vp8,vp9,av1,mpeg1video,mpeg2video,mpeg4,msmpeg4v1,msmpeg4v2,msmpeg4v3,h263,h263p,flv,theora,mjpeg,png,webp,gif,bmp,fits,\
aac,aac_latm,mp3,mp3float,mp2,mp2float,mp1,opus,vorbis,flac,alac,ac3,eac3,dca,truehd,mlp,wmav1,wmav2,wmapro,amrnb,amrwb,tak,\
pcm_s16le,pcm_s16be,pcm_s24le,pcm_s24be,pcm_s32le,pcm_s32be,pcm_f32le,pcm_f64le,pcm_u8,pcm_alaw,pcm_mulaw,adpcm_ima_wav,adpcm_ms,\
subrip,srt,ass,ssa,webvtt,mov_text,dvbsub,dvdsub,pgssub,text,jacosub,microdvd,mpl2,realtext,sami,stl,subviewer,subviewer1,vplayer"

MEDIUM_PARSERS="\
h264,hevc,vp8,vp9,av1,mpeg4video,mpegvideo,mpegaudio,aac,aac_latm,ac3,dca,flac,opus,vorbis,mjpeg,png,webp,dvdsub,dvbsub"

MEDIUM_BSFS="\
h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc,vp9_superframe,vp9_superframe_split,av1_metadata,av1_frame_split,av1_frame_merge,smpte436m_to_eia608,extract_extradata,null"

MEDIUM_FILTERS="\
equalizer,volume,aformat,anull,anullsrc,anullsink,aresample,atempo,bass,treble,superequalizer,firequalizer,loudnorm,dynaudnorm,\
format,null,scale,yadif,bwdif,transpose,hflip,vflip,crop,pad,fps,buffersink,buffer,abuffersink,abuffer"

LIGHT_DECODERS="\
h264_mediacodec,hevc_mediacodec,vp9_mediacodec,av1_mediacodec,\
h264,hevc,mjpeg,png,fits,\
aac,aac_latm,mp3,mp3float,opus,vorbis,flac,ac3,dca,tak,pcm_s16le,pcm_s24le,pcm_f32le,pcm_u8,\
subrip,srt,ass,ssa,webvtt,mov_text,text"

LIGHT_PARSERS="h264,hevc,vp9,av1,mpegvideo,mpegaudio,aac,aac_latm,ac3,dca,flac,opus,vorbis,mjpeg,png"
LIGHT_BSFS="h264_mp4toannexb,hevc_mp4toannexb,aac_adtstoasc,smpte436m_to_eia608,extract_extradata,null"
LIGHT_FILTERS="equalizer,volume,aformat,anull,aresample,atempo,format,null,scale,buffersink,buffer,abuffersink,abuffer"

# ── 3. Per-ABI cross-compile helper ─────────────────────────────────────────

build_profile_abi() {
  local PROFILE="$1"
  local ABI="$2"

  local ARCH CPU TARGET_TRIPLE EXTRA_CFG=""
  case "${ABI}" in
    arm64-v8a)
      ARCH="aarch64"
      CPU="armv8-a"
      TARGET_TRIPLE="aarch64-linux-android"
      ;;
    armeabi-v7a)
      ARCH="arm"
      CPU="armv7-a"
      TARGET_TRIPLE="armv7a-linux-androideabi"
      EXTRA_CFG="--enable-thumb"
      ;;
    x86)
      ARCH="x86"
      CPU="i686"
      TARGET_TRIPLE="i686-linux-android"
      EXTRA_CFG="--disable-asm"
      ;;
    x86_64)
      ARCH="x86_64"
      CPU="x86-64"
      TARGET_TRIPLE="x86_64-linux-android"
      # Keep x86_64 ASM ENABLED so the curated libavcodec/libavfilter match the
      # upstream mpv-android libavutil/libavformat build they link against.
      #
      # v3.6.2 history: this used to be `--disable-asm`. A C-only custom
      # libavcodec/libavfilter pair passes buffers whose alignment differs from
      # what the asm-enabled upstream libavutil expects, and playback of an
      # H.264 stream crashed with:
      #   Fatal signal 11 (SIGSEGV), code 128 (SI_KERNEL)
      #   #00 pc ... lib/x86_64/libavutil.so
      # Disassembly showed a 32-byte-aligned AVX load (`vmovaps 0x80(%rdx)`)
      # on a 16-byte-aligned pointer. Building with ASM enabled removes the
      # mixed-codegen hazard. Requires `nasm` on the build host (release.yml
      # installs it for this job).
      EXTRA_CFG=""
      ;;
    *)
      echo "::error::Unsupported ABI: ${ABI}"
      exit 1
      ;;
  esac

  local DECODERS PARSERS BSFS FILTERS
  if [ "${PROFILE}" = "medium" ]; then
    DECODERS="${MEDIUM_DECODERS}"
    PARSERS="${MEDIUM_PARSERS}"
    BSFS="${MEDIUM_BSFS}"
    FILTERS="${MEDIUM_FILTERS}"
  elif [ "${PROFILE}" = "light" ]; then
    DECODERS="${LIGHT_DECODERS}"
    PARSERS="${LIGHT_PARSERS}"
    BSFS="${LIGHT_BSFS}"
    FILTERS="${LIGHT_FILTERS}"
  else
    echo "::error::Unsupported profile: ${PROFILE}"
    exit 1
  fi

  local BDIR="${WORK_DIR}/build-${PROFILE}-${ABI}"
  local PDIR="${WORK_DIR}/prefix-${PROFILE}-${ABI}"
  rm -rf "${BDIR}" "${PDIR}"
  mkdir -p "${BDIR}" "${PDIR}"

  local CC="${TOOLCHAIN}/bin/${TARGET_TRIPLE}${ANDROID_API}-clang"
  local CXX="${TOOLCHAIN}/bin/${TARGET_TRIPLE}${ANDROID_API}-clang++"

  echo "============================================================"
  echo "Building FFmpeg ${FFMPEG_TAG} profile=${PROFILE} abi=${ABI}"
  echo "============================================================"

  (
    cd "${BDIR}"
    "${SRC_DIR}/configure" \
      --prefix="${PDIR}" \
      --target-os=android \
      --arch="${ARCH}" \
      --cpu="${CPU}" \
      --enable-cross-compile \
      --cc="${CC}" \
      --cxx="${CXX}" \
      --ar="${AR_BIN}" \
      --ranlib="${RANLIB_BIN}" \
      --nm="${NM_BIN}" \
      --strip="${STRIP_BIN}" \
      --enable-shared \
      --disable-static \
      --enable-gpl \
      --enable-version3 \
      --enable-jni \
      --enable-mediacodec \
      --enable-pic \
      --disable-symver \
      --disable-vulkan \
      --disable-doc \
      --disable-programs \
      --disable-avformat \
      --disable-avdevice \
      --disable-network \
      --disable-devices \
      --disable-muxers \
      --disable-demuxers \
      --disable-protocols \
      --disable-encoders \
      --enable-encoder="mjpeg,png" \
      --disable-decoders \
      --enable-decoder="${DECODERS}" \
      --disable-parsers \
      --enable-parser="${PARSERS}" \
      --disable-bsfs \
      --enable-bsf="${BSFS}" \
      --disable-filters \
      --enable-filter="${FILTERS}" \
      --extra-cflags="-Os -fPIC" \
      --extra-ldflags="-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384" \
      ${EXTRA_CFG}

    make -j"$(nproc)"
    make install
  )

  # Assemble profile jniLibs/<abi>/ starting from the full jniLibs/<abi>/
  local DEST="${OUT_DIR}/${PROFILE}/android/src/main/jniLibs/${ABI}"
  mkdir -p "${DEST}"
  cp -a "${FULL_JNILIBS_DIR}/${ABI}/." "${DEST}/"

  # Replace libavcodec.so and libavfilter.so with our curated profile builds.
  # Keep upstream libmpv.so, libavformat.so (mbedTLS 3.6.7 + libxml2),
  # libavutil.so, libswscale.so, libswresample.so, libavdevice.so, libplayer.so.
  cp -f "${PDIR}/lib/libavcodec.so" "${DEST}/libavcodec.so"
  cp -f "${PDIR}/lib/libavfilter.so" "${DEST}/libavfilter.so"

  # Strip debug/unneeded symbols from rebuilt libs and libc++_shared.so
  "${STRIP_BIN}" --strip-unneeded "${DEST}/libavcodec.so" "${DEST}/libavfilter.so"
  if [ -f "${DEST}/libc++_shared.so" ]; then
    "${STRIP_BIN}" --strip-unneeded "${DEST}/libc++_shared.so" || true
  fi

  # ── ABI Symbol Safety Gate ──────────────────────────────────────────────
  # Verify every undefined avcodec/avfilter symbol required by libmpv.so and
  # libavformat.so is exported by the profile's .so set.
  local DEFINED_SYMS="${WORK_DIR}/defined-${PROFILE}-${ABI}.txt"
  local MISSING_SYMS="${WORK_DIR}/missing-${PROFILE}-${ABI}.txt"
  "${NM_BIN}" -D --defined-only "${DEST}"/*.so 2>/dev/null \
    | awk 'NF >= 3 {print $3}' | sed 's/@.*//' | sort -u > "${DEFINED_SYMS}"

  : > "${MISSING_SYMS}"
  for CONSUMER in "${DEST}/libmpv.so" "${DEST}/libavformat.so" "${DEST}/libavcodec.so" "${DEST}/libavfilter.so" "${DEST}/libplayer.so"; do
    [ -f "${CONSUMER}" ] || continue
    "${NM_BIN}" -D --undefined-only "${CONSUMER}" 2>/dev/null \
      | awk '{print $NF}' | sed 's/@.*//' \
      | grep -E '^(av|avpriv|ff|sws|swr|mpv)_' \
      | sort -u \
      | comm -23 - "${DEFINED_SYMS}" >> "${MISSING_SYMS}" || true
  done

  if [ -s "${MISSING_SYMS}" ]; then
    echo "::error::ABI symbol check FAILED for profile=${PROFILE} abi=${ABI}!"
    echo "Missing symbols required by libmpv.so / libavformat.so:"
    sort -u "${MISSING_SYMS}"
    exit 1
  fi

  # Verify unversioned SONAME / NEEDED entries (Android linker requirement)
  for LIB in libavcodec.so libavfilter.so; do
    if "${READELF_BIN}" -d "${DEST}/${LIB}" | grep -E 'NEEDED|SONAME' | grep -qE '\.so\.[0-9]+'; then
      echo "::error::Versioned SONAME/NEEDED detected in ${PROFILE}/${ABI}/${LIB}!"
      "${READELF_BIN}" -d "${DEST}/${LIB}" | grep -E 'NEEDED|SONAME'
      exit 1
    fi
  done

  echo "OK [${PROFILE}/${ABI}]: ABI symbols & unversioned SONAME verified."
  ls -lh "${DEST}/libavcodec.so" "${DEST}/libavfilter.so" "${DEST}/libc++_shared.so"
}

for PROFILE in medium light; do
  for ABI in ${TARGET_ABIS}; do
    build_profile_abi "${PROFILE}" "${ABI}"
  done
done

echo "All FFmpeg profiles built and verified successfully."
