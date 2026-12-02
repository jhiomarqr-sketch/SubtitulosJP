cmake_minimum_required(VERSION 3.22.1)
project(jplive_whisper LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
# Las libs estáticas de ggml/whisper se enlazan dentro de un .so → PIC obligatorio
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# -----------------------------------------------------------------------------
# Optimización ARM
#   ON  -> armv8.2-a+fp16 (NEON + aritmética FP16). Válido para la gran mayoría
#          de móviles arm64 con Android 10+ (Cortex-A55/A75 o superiores).
#   OFF -> armv8-a genérico (solo NEON). Úsalo si tu móvil usa Cortex-A53/A73.
# Se cambia desde app/build.gradle.kts: -DJPLIVE_ARM_FP16=ON/OFF
# -----------------------------------------------------------------------------
option(JPLIVE_ARM_FP16 "Compilar ggml con armv8.2-a+fp16" ON)

if (ANDROID_ABI STREQUAL "arm64-v8a")
    if (JPLIVE_ARM_FP16)
        set(GGML_CPU_ARM_ARCH "armv8.2-a+fp16" CACHE STRING "" FORCE)
    else ()
        set(GGML_CPU_ARM_ARCH "armv8-a" CACHE STRING "" FORCE)
    endif ()
endif ()

# Opciones de whisper.cpp / ggml: biblioteca estática, solo CPU, sin extras.
set(BUILD_SHARED_LIBS        OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS      OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES   OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER     OFF CACHE BOOL "" FORCE)
set(WHISPER_CURL             OFF CACHE BOOL "" FORCE)
set(WHISPER_SDL2             OFF CACHE BOOL "" FORCE)
set(WHISPER_ALL_WARNINGS     OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE              OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP              OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL          OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE           OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS         OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES      OFF CACHE BOOL "" FORCE)

# Fuente de whisper.cpp: copia local incluida en el proyecto (v1.9.6).
set(WHISPER_SRC_DIR ${CMAKE_CURRENT_SOURCE_DIR}/whisper.cpp)
if (NOT EXISTS ${WHISPER_SRC_DIR}/CMakeLists.txt)
    # Respaldo: descargar desde GitHub si se borró la copia local (requiere git).
    include(FetchContent)
    FetchContent_Declare(
        whisper
        GIT_REPOSITORY https://github.com/ggml-org/whisper.cpp.git
        GIT_TAG        v1.9.6
        GIT_SHALLOW    TRUE
    )
    FetchContent_MakeAvailable(whisper)
else ()
    add_subdirectory(${WHISPER_SRC_DIR} whisper_build)
endif ()

add_library(jplive_whisper SHARED whisper_jni.cpp)

target_link_libraries(jplive_whisper PRIVATE whisper)

if (ANDROID)
    find_library(LOG_LIB log)
    find_library(ANDROID_LIB android)
    target_link_libraries(jplive_whisper PRIVATE ${LOG_LIB} ${ANDROID_LIB})
endif ()

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(jplive_whisper PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
    if (ANDROID)
        target_link_options(jplive_whisper PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
    endif ()
endif ()
