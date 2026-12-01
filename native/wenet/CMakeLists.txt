cmake_minimum_required(VERSION 3.22.1)
project(zare_wenet LANGUAGES C CXX)
add_library(zare_wenet STATIC wenet_modem.cpp vendor/fsk.c vendor/kiss_fft.c
    vendor/mpdecode_core.c vendor/phi0.c)
target_compile_features(zare_wenet PUBLIC cxx_std_17)
set_target_properties(zare_wenet PROPERTIES POSITION_INDEPENDENT_CODE ON)
target_compile_definitions(zare_wenet PRIVATE KISS_FFT_USE_ALLOCA)
target_include_directories(zare_wenet PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(zare_wenet PUBLIC m)
