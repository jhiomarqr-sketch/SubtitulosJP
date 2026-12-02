cmake_minimum_required(VERSION 3.22.1)
project(jplive_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
# Las libs estáticas de ggml/whisper/llama se enlazan dentro de un .so → PIC obligatorio
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# -----------------------------------------------------------------------------
# Optimización ARM
#   ON  -> armv8.2-a+fp16+dotprod (NEON + FP16 + producto escalar int8).
#          Válido para Cortex-A55/A75 o superiores (p. ej. Galaxy A56: A720/A520).
#   OFF -> armv8-a genérico (solo NEON) para CPUs antiguas (Cortex-A53/A73).
# Se cambia desde app/build.gradle.kts: -DJPLIVE_ARM_FP16=ON/OFF
# -----------------------------------------------------------------------------
option(JPLIVE_ARM_FP16 "Compilar ggml con armv8.2-a+fp16+dotprod" ON)

if (ANDROID_ABI STREQUAL "arm64-v8a")
    if (JPLIVE_ARM_FP16)
        set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16+dotprod" CACHE STRING "" FORCE)
    else ()
        set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
    endif ()
endif ()

# ggml compartido por whisper.cpp y llama.cpp: solo CPU, estático, sin extras.
set(BUILD_SHARED_LIBS        OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE              OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP              OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL          OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS         OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES      OFF CACHE BOOL "" FORCE)

# llama.cpp (v1.1.0): solo la librería, sin herramientas, servidor ni tests.
set(LLAMA_BUILD_COMMON       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES     OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP          OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_UI           OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL            OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_NUMBER       0   CACHE STRING "" FORCE)
set(LLAMA_BUILD_COMMIT       "v1.1.0" CACHE STRING "" FORCE)

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp llama_build)

# whisper.cpp (v1.9.6): se compila contra el ggml de llama.cpp.
set(WHISPER_DIR ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp)
add_library(whisper STATIC
    ${WHISPER_DIR}/src/whisper.cpp
    ${WHISPER_DIR}/src/aneforge/whisper-aneforge.cpp)
target_include_directories(whisper PUBLIC ${WHISPER_DIR}/include ${WHISPER_DIR}/src)
target_compile_definitions(whisper PRIVATE WHISPER_VERSION="1.9.6")
find_package(Threads REQUIRED)
target_link_libraries(whisper PUBLIC ggml Threads::Threads)

# Librería JNI única: transcripción (Whisper) + traducción (TranslateGemma).
add_library(jplive_native SHARED whisper_jni.cpp llama_jni.cpp)
target_link_libraries(jplive_native PRIVATE whisper llama ggml)
target_compile_options(jplive_native PRIVATE -Wno-deprecated-declarations)

if (ANDROID)
    find_library(LOG_LIB log)
    find_library(ANDROID_LIB android)
    target_link_libraries(jplive_native PRIVATE ${LOG_LIB} ${ANDROID_LIB})
endif ()

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(jplive_native PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
    if (ANDROID)
        target_link_options(jplive_native PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
    endif ()
endif ()
