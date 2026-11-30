cmake_minimum_required(VERSION 3.0)

# 固定提交和本地定制均以实际内核版本标识，不依赖远程分支引用。
execute_process(
  COMMAND git describe --always --dirty --match= --abbrev=7
  WORKING_DIRECTORY "${CMAKE_CURRENT_SOURCE_DIR}/../../foss/golang/clash"
  OUTPUT_VARIABLE CORE_REVISION
  OUTPUT_STRIP_TRAILING_WHITESPACE
  RESULT_VARIABLE CORE_REVISION_RESULT
  ERROR_VARIABLE CORE_REVISION_ERROR
)
if (NOT CORE_REVISION_RESULT STREQUAL "0" OR CORE_REVISION STREQUAL "")
  message(FATAL_ERROR "Cannot read kernel revision: ${CORE_REVISION_ERROR}")
endif ()

# 获取生成时间
string(TIMESTAMP COMPILE_TIME "%y%m%d")

# 生成版本信息
set(GIT_VERSION "mihomo_${CORE_REVISION}_${COMPILE_TIME}")
message(STATUS "version info = ${GIT_VERSION}")

# 保存变量到文件
configure_file("${CMAKE_CURRENT_SOURCE_DIR}/version.h.in" "${CMAKE_CURRENT_SOURCE_DIR}/version.h" @ONLY)

project(clash-bridge C)


set(CMAKE_POSITION_INDEPENDENT_CODE on)
set(CMAKE_C_FLAGS_RELEASE "${CMAKE_C_FLAGS_RELEASE} -O3")

set(GO_OUTPUT_BASE ${GO_OUTPUT}/${FLAVOR_NAME})

if ("${CMAKE_BUILD_TYPE}" STREQUAL "Debug")
    set(GO_OUTPUT_BASE "${GO_OUTPUT_BASE}Debug")
elseif ("${CMAKE_BUILD_TYPE}" STREQUAL "Release")
    set(GO_OUTPUT_BASE "${GO_OUTPUT_BASE}Release")
elseif ("${CMAKE_BUILD_TYPE}" STREQUAL "RelWithDebInfo")
    set(GO_OUTPUT_BASE "${GO_OUTPUT_BASE}Release")
else ()
    message(FATAL_ERROR "Unknown build type ${CMAKE_BUILD_TYPE}")
endif ()

include_directories("${GO_OUTPUT_BASE}/${CMAKE_ANDROID_ARCH_ABI}")
include_directories("${GO_SOURCE}")

link_directories("${GO_OUTPUT_BASE}/${CMAKE_ANDROID_ARCH_ABI}")

add_library(bridge SHARED main.c jni_helper.c bridge_helper.c)
target_link_libraries(bridge log clash)
