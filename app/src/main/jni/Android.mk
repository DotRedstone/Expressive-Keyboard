LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := materialboard_quickjs
LOCAL_SRC_FILES := plugin_quickjs.c quickjs/quickjs.c quickjs/cutils.c quickjs/dtoa.c \
    quickjs/libregexp.c quickjs/libunicode.c
LOCAL_CFLAGS := -D_GNU_SOURCE -DCONFIG_VERSION=\"2026-06-04\" -fvisibility=hidden
LOCAL_LDLIBS := -lm
include $(BUILD_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := materialboard_swipe
LOCAL_SRC_FILES := neural_swipe_jni.cpp swipekb/swipe_net.cpp swipekb/swipe_layout.cpp
LOCAL_C_INCLUDES := $(LOCAL_PATH)
LOCAL_CPPFLAGS := -std=c++17 -O3 -ffast-math -fvisibility=hidden
LOCAL_LDLIBS := -lm
include $(BUILD_SHARED_LIBRARY)

# ---------------------------------------------------------------- Rime (librime + rime-ice)
# Static libraries come from fcitx5-android/prebuilt: run `python3 tools/rime/fetch_deps.py` first.
RIME_PREBUILT_REL := rime_prebuilt/$(TARGET_ARCH_ABI)
RIME_PREBUILT := $(LOCAL_PATH)/$(RIME_PREBUILT_REL)

ifneq ($(wildcard $(RIME_PREBUILT)/lib/librime.a),)

include $(CLEAR_VARS)
LOCAL_MODULE := rime_core
LOCAL_SRC_FILES := $(RIME_PREBUILT_REL)/lib/librime.a
LOCAL_EXPORT_C_INCLUDES := $(RIME_PREBUILT)/include
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := rime_opencc
LOCAL_SRC_FILES := $(RIME_PREBUILT_REL)/lib/libopencc.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := rime_marisa
LOCAL_SRC_FILES := $(RIME_PREBUILT_REL)/lib/libmarisa.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := rime_leveldb
LOCAL_SRC_FILES := $(RIME_PREBUILT_REL)/lib/libleveldb.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := rime_yaml_cpp
LOCAL_SRC_FILES := $(RIME_PREBUILT_REL)/lib/libyaml-cpp.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := rime_glog
LOCAL_SRC_FILES := $(RIME_PREBUILT_REL)/lib/libglog.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := rime_lua
LOCAL_SRC_FILES := $(RIME_PREBUILT_REL)/lib/liblua_static.a
include $(PREBUILT_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := materialboard_rime
LOCAL_SRC_FILES := rime_jni.cpp
LOCAL_CPPFLAGS := -std=c++17 -O2 -fvisibility=hidden
# librime.a goes in whole (-Wl,--whole-archive ... --no-whole-archive): its modules (core, dict, gears,
# levers, deployer) and the bundled plugins (lua, octagram, predict) register via static constructors
LOCAL_WHOLE_STATIC_LIBRARIES := rime_core
LOCAL_STATIC_LIBRARIES := rime_opencc rime_marisa rime_leveldb rime_yaml_cpp rime_glog rime_lua
LOCAL_LDLIBS := -llog -lm -ldl
# symbols of the static libraries stay private: only the JNI entry points are exported
LOCAL_LDFLAGS := -Wl,--exclude-libs,ALL -Wl,--gc-sections
include $(BUILD_SHARED_LIBRARY)

else
$(warning Rime prebuilt libraries not found in $(RIME_PREBUILT): run python3 tools/rime/fetch_deps.py. libmaterialboard_rime.so is skipped, the keyboard falls back to the built-in pinyin.)
endif
