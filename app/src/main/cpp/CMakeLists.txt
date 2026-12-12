cmake_minimum_required(VERSION 3.22.1)
project(vrlauncher_native VERSION 1.1.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_compile_options(-Wall -Wextra -Wno-unused-parameter)

find_library(ANDROID_LIB android)
find_library(GLESV3_LIB GLESv3)
find_library(LOG_LIB log)

set(CARDBOARD_DIR "${CMAKE_CURRENT_SOURCE_DIR}/cardboard")
set(CARDBOARD_LIB "${CARDBOARD_DIR}/jni/${ANDROID_ABI}/libGfxPluginCardboard.so")

# 1. Google Cardboard OSS SDK JNI bridge (used by VR UI process)
add_library(vrlauncher_cardboard SHARED
    cardboard_jni.cpp
)
target_include_directories(vrlauncher_cardboard PRIVATE "${CARDBOARD_DIR}")
target_link_libraries(vrlauncher_cardboard
    ${ANDROID_LIB}
    ${GLESV3_LIB}
    ${LOG_LIB}
    "${CARDBOARD_LIB}"
)
target_link_options(vrlauncher_cardboard PRIVATE "-Wl,-z,max-page-size=16384")

# 2. Linux evdev exclusive gamepad grabber (used by Root privileged process)
add_library(vrlauncher_evdev SHARED
    evdev_gamepad_jni.cpp
)
target_link_libraries(vrlauncher_evdev
    ${LOG_LIB}
)
target_link_options(vrlauncher_evdev PRIVATE "-Wl,-z,max-page-size=16384")
