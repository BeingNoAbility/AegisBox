cmake_minimum_required(VERSION 3.22.1)
project(aegis_ipc C)

add_library(aegis_ipc SHARED aegis_ipc_jni.c)
target_link_options(aegis_ipc PRIVATE "-Wl,-z,max-page-size=16384")
target_link_libraries(aegis_ipc log)
