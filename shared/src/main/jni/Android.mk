LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := xcertplay_i2c
LOCAL_SRC_FILES := linux_i2c_jni.c
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := local_hotspot_radio
LOCAL_SRC_FILES := local_hotspot_radio.c
LOCAL_CFLAGS := -Wall -Wextra -Werror
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := speex_echo
LOCAL_SRC_FILES := speex_echo_jni.c \
    speexdsp/mdf.c speexdsp/preprocess.c speexdsp/fftwrap.c \
    speexdsp/kiss_fft.c speexdsp/kiss_fftr.c speexdsp/filterbank.c
LOCAL_C_INCLUDES := $(LOCAL_PATH)/speexdsp $(LOCAL_PATH)/speexdsp/include
LOCAL_CFLAGS := -O2 -DFLOATING_POINT -DUSE_KISS_FFT -DEXPORT= -Wno-unused-parameter
LOCAL_LDLIBS := -lm
include $(BUILD_SHARED_LIBRARY)

# WebRTC AECM (acoustic echo cancellation, mobile edition).
# Vendored BSD-licensed fixed-point AECM C sources live in jni/aecm/
# (see jni/aecm/LISENCE). aecm_jni.c is DiPlay's own 64-bit-safe jlong wrapper.
include $(CLEAR_VARS)
LOCAL_MODULE := webrtc_aecm
LOCAL_CFLAGS := -DWEBRTC_POSIX -O2 -Wno-unused-parameter -Wno-unused-variable
LOCAL_SRC_FILES := aecm_jni.c \
    aecm/randomization_functions.c aecm/spl_sqrt_floor.c aecm/division_operations.c \
    aecm/vector_scaling_operations.c aecm/downsample_fast.c aecm/cross_correlation.c \
    aecm/spl_init.c aecm/min_max_operations.c aecm/complex_fft.c aecm/complex_bit_reverse.c \
    aecm/real_fft.c aecm/delay_estimator.c aecm/delay_estimator_wrapper.c aecm/ring_buffer.c \
    aecm/aecm_core.c aecm/echo_control_mobile.c
LOCAL_C_INCLUDES := $(LOCAL_PATH)/aecm
include $(BUILD_SHARED_LIBRARY)
