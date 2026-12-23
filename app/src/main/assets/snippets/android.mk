LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)

# 模块名称（生成 lib<name>.so）
LOCAL_MODULE := native

# 源文件
LOCAL_SRC_FILES := native.c

# 编译标志
LOCAL_CFLAGS := -Wall -Wextra

# 构建共享库
include $(BUILD_SHARED_LIBRARY)
