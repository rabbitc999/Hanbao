# 憨包本机大模型（llama.cpp）Android 原生库。
#
# 不把 llama.cpp 源码放进本仓库：构建时用 -DLLAMA_SRC=<llama.cpp 目录> 指向外部检出，
# 产出的 .so 直接放进 app/src/main/jniLibs/<abi>/，Gradle 打包时按常规 jniLibs 处理。
# 构建入口见同目录 build.sh。
cmake_minimum_required(VERSION 3.22.1)

project("hanbao-llm" VERSION 1.0.0 LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# llama.cpp 源码目录（外部检出，通过 -DLLAMA_SRC=... 传入）。
set(LLAMA_SRC "" CACHE PATH "llama.cpp source tree")
if(NOT EXISTS "${LLAMA_SRC}/CMakeLists.txt")
    message(FATAL_ERROR "llama.cpp 源码目录不存在：${LLAMA_SRC}（用 -DLLAMA_SRC=<path> 指定）")
endif()

# 只保留推理需要的库：工具 / 示例 / 服务端 / 测试全关，
# 否则会把 llama-cli、llama-server 之类的可执行文件也编进 Android 产物。
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(LLAMA_LLGUIDANCE OFF CACHE BOOL "" FORCE)

# 不针对构建机 CPU 做特化（产物要跑在各代手机上）；
# CPU 后端编成多个按指令集分发的动态库，运行时由 ggml_backend_load_all_from_path 挑。
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_KLEIDIAI OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_OPENCL OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_METAL OFF CACHE BOOL "" FORCE)
set(GGML_SYCL OFF CACHE BOOL "" FORCE)

# 只给 arm64 开 OpenMP（官方 Android 示例同口径）：x86_64 模拟器上 libomp 容易拖慢或链接失败。
if(ANDROID_ABI STREQUAL "arm64-v8a")
    set(GGML_OPENMP ON CACHE BOOL "" FORCE)
else()
    set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
endif()

add_subdirectory(${LLAMA_SRC} build-llama)

add_library(hanbao_llm SHARED hanbao_llm.cpp)

target_include_directories(hanbao_llm PRIVATE
    ${LLAMA_SRC}/common
    ${LLAMA_SRC}/include
    ${LLAMA_SRC}/ggml/include)

target_link_libraries(hanbao_llm PRIVATE
    llama
    llama-common
    log)
