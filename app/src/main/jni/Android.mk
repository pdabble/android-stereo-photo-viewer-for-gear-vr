LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := vrapi
LOCAL_SRC_FILES := vrapi/$(TARGET_ARCH_ABI)/libvrapi.so
LOCAL_EXPORT_C_INCLUDES := $(LOCAL_PATH)/vrapi/Include
include $(PREBUILT_SHARED_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := stereoviewer
LOCAL_SRC_FILES := vr.cpp
LOCAL_CPPFLAGS := -std=c++17 -O2 -Wall -Wno-unused-function
LOCAL_LDLIBS := -llog -landroid -ljnigraphics -lEGL -lGLESv3
LOCAL_SHARED_LIBRARIES := vrapi
include $(BUILD_SHARED_LIBRARY)
