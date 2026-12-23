cmake_minimum_required(VERSION 3.18.1)
project(cluster_yuv)

add_library(cluster_yuv SHARED native_yuv_encoder.cpp)

find_library(jnigraphics-lib jnigraphics)
find_library(log-lib log)

target_link_libraries(cluster_yuv ${jnigraphics-lib} ${log-lib})
