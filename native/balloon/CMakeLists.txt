# Standalone native component, not registered as a receiver until Wenet integration.
cmake_minimum_required(VERSION 3.22.1)
project(zare_balloon LANGUAGES C CXX)
add_library(zare_ssdv STATIC ../ssdv/vendor/ssdv.c ../ssdv/vendor/rs8.c ssdv_assembler.cpp)
target_compile_features(zare_ssdv PUBLIC cxx_std_17)
target_compile_definitions(zare_ssdv PRIVATE ZARE_SSDV_QUIET)
set_target_properties(zare_ssdv PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_include_directories(zare_ssdv PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
