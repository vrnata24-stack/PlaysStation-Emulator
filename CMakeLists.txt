cmake_minimum_required(VERSION 3.22.1)
project("ps1bridge")

add_library(ps1bridge SHARED native-lib.cpp)

target_link_libraries(
    ps1bridge
    android
    log
    dl
    EGL
    GLESv3
    aaudio
)
