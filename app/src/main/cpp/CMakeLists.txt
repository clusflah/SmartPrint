cmake_minimum_required(VERSION 3.22.1)
project("smartprint_uvc")

add_library(smartprint_uvc SHARED
    uvc_engine.cpp
)

find_library(log-lib log)

target_link_libraries(smartprint_uvc
    ${log-lib}
)

# Android 15/16 16 KB page-size alignment compliance
target_link_options(smartprint_uvc PRIVATE "-Wl,-z,max-page-size=16384")
