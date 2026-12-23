LOCAL_PATH := $(call my-dir)

# 清除变量
include $(CLEAR_VARS)

# 模块名称（生成 lib<name>.so）
LOCAL_MODULE := {{LIB_NAME}}

# 源文件
LOCAL_SRC_FILES := native.c

# 编译标志
LOCAL_CFLAGS := -Wall -Wextra

# 构建共享库
include $(BUILD_SHARED_LIBRARY)