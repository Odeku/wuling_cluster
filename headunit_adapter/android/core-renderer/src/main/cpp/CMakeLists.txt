cmake_minimum_required(VERSION 3.18.1)
project(cluster_yuv)

add_library(cluster_yuv SHARED native_yuv_encoder.cpp)

find_library(jnigraphics-lib jnigraphics)
find_library(log-lib log)

target_link_libraries(cluster_yuv ${jnigraphics-lib} ${log-lib})

# Optional on-device encoder comparison. The default build has no third-party dependency.
if(CLUSTER_JPEG STREQUAL "rgba" OR CLUSTER_JPEG STREQUAL "yuv")
    target_sources(cluster_yuv PRIVATE turbo_encoder.cpp)
    target_include_directories(cluster_yuv PRIVATE "${CLUSTER_TURBO_DIR}")
    target_link_libraries(cluster_yuv "${CLUSTER_TURBO_DIR}/${ANDROID_ABI}/libturbojpeg.a")
    target_compile_definitions(cluster_yuv PRIVATE CLUSTER_TURBO=1)
    if(CLUSTER_JPEG STREQUAL "rgba")
        target_compile_definitions(cluster_yuv PRIVATE CLUSTER_RGBA=1)
    endif()
endif()
