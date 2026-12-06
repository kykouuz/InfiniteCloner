cmake_minimum_required(VERSION 3.22.1)
project(ic_iohook LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

find_package(bytehook REQUIRED CONFIG)

add_library(ic_iohook SHARED
    ic_iohook.cpp
)

target_link_options(ic_iohook PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(ic_iohook
    bytehook::bytehook
    log
    dl
)
