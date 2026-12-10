cmake_minimum_required(VERSION 3.22.1)
project("litecraft_jni")

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(
    litecraft_jni
    SHARED
    jre_launcher.cpp
)

find_library(log-lib log)
find_library(android-lib android)
find_library(egl-lib EGL)
find_library(gles-lib GLESv2)

target_link_libraries(
    litecraft_jni
    ${log-lib}
    ${android-lib}
    ${egl-lib}
    ${gles-lib}
    dl
)
