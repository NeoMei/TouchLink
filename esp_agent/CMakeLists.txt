cmake_minimum_required(VERSION 3.16)

set(PROJECT_VER "0.5.7")
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
add_compile_options(-Wno-format -Wno-error=attributes -Wno-error=cpp)
project(touchlink_hid)
