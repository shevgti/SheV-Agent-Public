cmake_minimum_required(VERSION 3.22.1)
project(bonsai_jni LANGUAGES CXX)
if(NOT DEFINED LLAMA_SOURCE_DIR OR NOT DEFINED LLAMA_LIBRARY OR NOT DEFINED GGML_LIBRARY OR NOT DEFINED GGML_BASE_LIBRARY)
    message(FATAL_ERROR "LLAMA_SOURCE_DIR, LLAMA_LIBRARY, GGML_LIBRARY and GGML_BASE_LIBRARY are required")
endif()
add_library(llama SHARED IMPORTED)
add_library(ggml SHARED IMPORTED)
add_library(ggml-base SHARED IMPORTED)
set_target_properties(llama PROPERTIES IMPORTED_LOCATION "${LLAMA_LIBRARY}")
set_target_properties(ggml PROPERTIES IMPORTED_LOCATION "${GGML_LIBRARY}")
set_target_properties(ggml-base PROPERTIES IMPORTED_LOCATION "${GGML_BASE_LIBRARY}")
add_library(bonsai_jni SHARED bonsai_jni.cpp)
target_compile_features(bonsai_jni PRIVATE cxx_std_17)
target_include_directories(bonsai_jni PRIVATE
    "${LLAMA_SOURCE_DIR}/include"
    "${LLAMA_SOURCE_DIR}/ggml/include"
)
target_link_libraries(bonsai_jni PRIVATE llama ggml ggml-base log)
install(TARGETS bonsai_jni LIBRARY DESTINATION lib)
