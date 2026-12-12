cmake_minimum_required(VERSION 3.22.1)
project(vrlauncher_native VERSION 1.0.0 LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_compile_options(-Wall -Wextra -Wno-unused-parameter)

find_library(ANDROID_LIB android)
find_library(GLESV3_LIB GLESv3)
find_library(LOG_LIB log)

set(CARDBOARD_DIR "${CMAKE_CURRENT_SOURCE_DIR}/cardboard")
set(CARDBOARD_LIB "${CARDBOARD_DIR}/jni/${ANDROID_ABI}/libGfxPluginCardboard.so")

add_library(vrlauncher_cardboard SHARED
    cardboard_jni.cpp
)

target_include_directories(vrlauncher_cardboard PRIVATE
    "${CARDBOARD_DIR}"
)

target_link_libraries(vrlauncher_cardboard
    ${ANDROID_LIB}
    ${GLESV3_LIB}
    ${LOG_LIB}
    "${CARDBOARD_LIB}"
)

# 16 KB page size alignment for Android 15/16 devices
target_link_options(vrlauncher_cardboard PRIVATE "-Wl,-z,max-page-size=16384")
