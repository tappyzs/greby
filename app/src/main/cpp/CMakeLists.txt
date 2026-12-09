cmake_minimum_required(VERSION 3.22)
project(greby C CXX)
set(CMAKE_CXX_STANDARD 17)
set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE) # image understanding library
add_subdirectory(${LLAMA_DIR} build-llama)
add_library(greby SHARED greby.cpp)
target_link_libraries(greby llama mtmd log)
