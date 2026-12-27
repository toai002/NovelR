cmake_minimum_required(VERSION 3.22.1)
project(vieneu_gguf_jni LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_library(audiocpp SHARED IMPORTED)
    set_target_properties(audiocpp PROPERTIES
        IMPORTED_LOCATION "${CMAKE_CURRENT_SOURCE_DIR}/../jniLibs/${ANDROID_ABI}/libaudiocpp.so"
    )

    add_library(vieneu_gguf_jni SHARED
        vieneu_gguf_jni.cpp
    )

    target_include_directories(vieneu_gguf_jni PRIVATE
        "${CMAKE_CURRENT_SOURCE_DIR}"
    )

    find_library(log-lib log)

    target_link_libraries(vieneu_gguf_jni
        audiocpp
        ${log-lib}
    )
endif()
