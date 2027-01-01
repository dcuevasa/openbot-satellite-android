cmake_minimum_required(VERSION 3.22.1)
project("orbit_microfrontend")

# Keep the build machine's paths out of the library (__FILE__ in assertions, debug info).
add_compile_options(
    "-ffile-prefix-map=${CMAKE_CURRENT_SOURCE_DIR}=orbit"
    "-ffile-prefix-map=${CMAKE_BINARY_DIR}=obj"
    "-ffile-prefix-map=${ANDROID_NDK}=ndk")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_compile_options(-O3 -ffunction-sections -fdata-sections)
add_link_options(-Wl,--gc-sections)

set(TFLITE_FRONTEND "${CMAKE_CURRENT_SOURCE_DIR}/tensorflow/lite/experimental/microfrontend/lib")

add_library(orbit_microfrontend SHARED
    OrbitMicroFrontendJni.cpp
    ${TFLITE_FRONTEND}/fft.cc
    ${TFLITE_FRONTEND}/fft_util.cc
    ${TFLITE_FRONTEND}/kiss_fft_int16.cc
    ${TFLITE_FRONTEND}/filterbank.c
    ${TFLITE_FRONTEND}/filterbank_util.c
    ${TFLITE_FRONTEND}/frontend.c
    ${TFLITE_FRONTEND}/frontend_util.c
    ${TFLITE_FRONTEND}/log_lut.c
    ${TFLITE_FRONTEND}/log_scale.c
    ${TFLITE_FRONTEND}/log_scale_util.c
    ${TFLITE_FRONTEND}/noise_reduction.c
    ${TFLITE_FRONTEND}/noise_reduction_util.c
    ${TFLITE_FRONTEND}/pcan_gain_control.c
    ${TFLITE_FRONTEND}/pcan_gain_control_util.c
    ${TFLITE_FRONTEND}/window.c
    ${TFLITE_FRONTEND}/window_util.c
)

target_include_directories(orbit_microfrontend PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/kissfft
)

target_compile_definitions(orbit_microfrontend PUBLIC
    FIXED_POINT=16
)

target_compile_options(orbit_microfrontend PRIVATE
    -Wno-unused-parameter
    -Wno-sign-compare
    -Wno-unused-variable
)

target_link_libraries(orbit_microfrontend
    log
)
