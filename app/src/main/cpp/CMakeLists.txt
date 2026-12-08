cmake_minimum_required(VERSION 3.22.1)
project(filtar_uvc C)

add_library(filtar_uvc SHARED uvc_iso.c)

find_library(log-lib log)
target_link_libraries(filtar_uvc ${log-lib})
target_compile_options(filtar_uvc PRIVATE -O2 -Wall -Wextra)
