cmake_minimum_required(VERSION 3.22)
project(qwen21_sd LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# Sorgenti vendor (non inclusi nel repository, vedere android/README.md):
#   android/app/src/main/cpp/vendor/stable-diffusion.cpp  (con il submodulo ggml popolato)
set(SD_CPP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/vendor/stable-diffusion.cpp")
if(NOT EXISTS "${SD_CPP_DIR}/CMakeLists.txt")
    message(FATAL_ERROR "stable-diffusion.cpp non trovato in ${SD_CPP_DIR}. Vedere android/README.md")
endif()
if(NOT EXISTS "${SD_CPP_DIR}/ggml/CMakeLists.txt")
    message(FATAL_ERROR "Submodulo ggml mancante in ${SD_CPP_DIR}/ggml. Vedere android/README.md")
endif()

# ---------------------------------------------------------------- Vulkan SDK (host)
# L'NDK non include gli header Vulkan né glslc: si usano quelli del Vulkan SDK dell'host
# (passati da Gradle tramite -DSD_VULKAN_INCLUDE_DIR / -DSD_VULKAN_GLSLC / -DSD_SPIRV_HEADERS_DIR).
if(SD_VULKAN_INCLUDE_DIR)
    set(Vulkan_INCLUDE_DIR "${SD_VULKAN_INCLUDE_DIR}" CACHE PATH "" FORCE)
    list(APPEND CMAKE_PREFIX_PATH "${Vulkan_INCLUDE_DIR}/..")
endif()
if(SD_VULKAN_GLSLC)
    set(Vulkan_GLSLC_EXECUTABLE "${SD_VULKAN_GLSLC}" CACHE FILEPATH "" FORCE)
endif()
if(SD_SPIRV_HEADERS_DIR)
    set(SPIRV-Headers_DIR "${SD_SPIRV_HEADERS_DIR}" CACHE PATH "" FORCE)
endif()

# ---------------------------------------------------------------- stable-diffusion.cpp
set(SD_VULKAN ON CACHE BOOL "" FORCE)           # Vulkan + fallback CPU (backend scelto a runtime)
set(SD_BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(SD_OPENSSL OFF CACHE BOOL "" FORCE)
set(SD_WEBP OFF CACHE BOOL "" FORCE)
set(SD_WEBM OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN ON CACHE BOOL "" FORCE)
set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN "${CMAKE_CURRENT_SOURCE_DIR}/host-toolchain.cmake" CACHE FILEPATH "" FORCE)
# ARM64 CPU acceleration: tutti i dispositivi Android 11+ con >=8 GB RAM (Cortex-A55/A76/A78/A710/X1+)
# supportano ARMv8.2-A + dotprod + fp16 (3x-5x piu' veloce su Q4_K/Q3_K rispetto ad armv8-a base).
# KleidiAI abilita in aggiunta micro-kernel ARM assembly con dispatch runtime via getauxval().
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)

add_subdirectory("${SD_CPP_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/sdcpp")

# ---------------------------------------------------------------- Ponte JNI
add_library(qwen21_sd SHARED sd_jni.cpp)
target_include_directories(qwen21_sd PRIVATE "${SD_CPP_DIR}/include" "${SD_CPP_DIR}/ggml/include")
target_compile_options(qwen21_sd PRIVATE -Wall -Wextra -Wno-unused-parameter)
target_compile_definitions(qwen21_sd PRIVATE QWEN_ENABLE_VULKAN=1)
if(GGML_HEXAGON)
    target_compile_definitions(qwen21_sd PRIVATE QWEN_ENABLE_HEXAGON=1)
    add_custom_command(TARGET qwen21_sd POST_BUILD
        COMMAND ${CMAKE_COMMAND} -E copy_if_different
            $<TARGET_FILE:qwen21_sd> $<TARGET_FILE:qwen21_sd>
        COMMAND ${CMAKE_COMMAND} -E echo "Hexagon HTP skel dir: ${CMAKE_CURRENT_BINARY_DIR}/sdcpp/ggml/src/ggml-hexagon"
    )
    file(GLOB HTP_SKEL_FILES "${CMAKE_CURRENT_BINARY_DIR}/sdcpp/ggml/src/ggml-hexagon/libggml-htp-*.so")
    if(HTP_SKEL_FILES)
        add_custom_command(TARGET qwen21_sd POST_BUILD
            COMMAND ${CMAKE_COMMAND} -E copy_if_different ${HTP_SKEL_FILES} "$<TARGET_FILE_DIR:qwen21_sd>/"
        )
    endif()
endif()
target_link_libraries(qwen21_sd PRIVATE stable-diffusion android log vulkan)
