cmake_minimum_required(VERSION 3.22.1)
project(sdr_dsp LANGUAGES C CXX)
add_library(sdr_dsp SHARED signal_id/jni.cpp spectrum_jni.cpp audio_jni.cpp wp1_jni.cpp acars_pool_route_jni.cpp pool_output_wait_jni.cpp
    pool/iq_pool.cpp consumers/am_consumer.cpp consumers/vfo_consumer.cpp consumers/spectrum_consumer.cpp
    consumers/acars_consumer.cpp consumers/dmr_pool_consumer.cpp dmr_pool_route_jni.cpp
    consumers/ais_pool_consumer.cpp ais_pool_route_jni.cpp
    consumers/rs41_pool_consumer.cpp rs41_pool_route_jni.cpp
    consumers/ism_pool_consumer.cpp ism_pool_route_jni.cpp
    consumers/adsb_pool_consumer.cpp adsb_pool_route_jni.cpp)
target_compile_features(sdr_dsp PRIVATE cxx_std_17)
target_compile_options(sdr_dsp PRIVATE -Wall -Wextra -O3)
target_link_options(sdr_dsp PRIVATE "-Wl,-z,max-page-size=16384")

target_link_libraries(sdr_dsp PRIVATE aaudio)


include(rtl_usb.cmake)
add_library(sdr_acars SHARED acars_frontend.cpp)
target_compile_features(sdr_acars PRIVATE cxx_std_17)
target_compile_options(sdr_acars PRIVATE -O3 -ffp-contract=off)
set_source_files_properties(consumers/acars_consumer.cpp consumers/ais_pool_consumer.cpp
    consumers/rs41_pool_consumer.cpp consumers/ism_pool_consumer.cpp
    consumers/adsb_pool_consumer.cpp PROPERTIES COMPILE_OPTIONS "-ffp-contract=off")
target_link_options(sdr_acars PRIVATE "-Wl,-z,max-page-size=16384")
add_library(sdr_ais SHARED ais_frontend.cpp)
target_compile_features(sdr_ais PRIVATE cxx_std_17)
target_compile_options(sdr_ais PRIVATE -O3 -ffp-contract=off)
target_link_options(sdr_ais PRIVATE "-Wl,-z,max-page-size=16384")

add_library(sdr_rs41 SHARED rs41_frontend.cpp)
target_compile_features(sdr_rs41 PRIVATE cxx_std_17)
target_compile_options(sdr_rs41 PRIVATE -O3 -ffp-contract=off)
target_link_options(sdr_rs41 PRIVATE "-Wl,-z,max-page-size=16384")

add_library(sdr_ism SHARED ism_frontend.cpp)
target_compile_features(sdr_ism PRIVATE cxx_std_17)
target_compile_options(sdr_ism PRIVATE -O3 -ffp-contract=off)
target_link_options(sdr_ism PRIVATE "-Wl,-z,max-page-size=16384")

add_library(sdr_adsb SHARED adsb_frontend.cpp)
target_compile_features(sdr_adsb PRIVATE cxx_std_17)
target_compile_options(sdr_adsb PRIVATE -O3 -ffp-contract=off)
target_link_options(sdr_adsb PRIVATE "-Wl,-z,max-page-size=16384")

# The shared DMR frontend has no codec dependency. Each route uses one frontend.
add_subdirectory(${CMAKE_CURRENT_LIST_DIR}/../../../../native/dmr dmr)
target_link_libraries(sdr_dsp PRIVATE zare_dmr_frontend)
add_library(sdr_dmr SHARED dmr_probe_jni.cpp dmr_stream_jni.cpp)
target_compile_features(sdr_dmr PRIVATE cxx_std_17)
target_link_libraries(sdr_dmr PRIVATE zare_dmr)
target_link_options(sdr_dmr PRIVATE "-Wl,-z,max-page-size=16384")

option(ZARE_RSP_PROBE "Build the experimental RSP receiver and probe support" OFF)
if(ZARE_RSP_PROBE)
    add_subdirectory(${CMAKE_CURRENT_LIST_DIR}/../../../../native/rsp rsp)
endif()

add_subdirectory(${CMAKE_CURRENT_LIST_DIR}/../../../../native/wenet wenet)
add_subdirectory(${CMAKE_CURRENT_LIST_DIR}/../../../../native/balloon balloon)
target_sources(sdr_dsp PRIVATE consumers/wenet_pool_consumer.cpp wenet_pool_route_jni.cpp balloon_image_jni.cpp)
target_link_libraries(sdr_dsp PRIVATE zare_wenet zare_ssdv)
target_compile_options(zare_wenet PRIVATE -O3 -ffp-contract=off)

add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../../../../native/horus ${CMAKE_CURRENT_BINARY_DIR}/horus)
target_link_libraries(sdr_dsp PRIVATE zare_horus)

find_package(Python3 REQUIRED COMPONENTS Interpreter)
add_custom_target(check_decoder_rate_literals
    COMMAND "${Python3_EXECUTABLE}" "${CMAKE_CURRENT_LIST_DIR}/../../../../tools/rate_matrix/check_rate_literals.py"
    COMMENT "Checking decoder acquisition clocks"
    VERBATIM)
foreach(target IN ITEMS sdr_dsp sdr_acars sdr_ais sdr_rs41 sdr_ism sdr_adsb sdr_dmr)
    add_dependencies(${target} check_decoder_rate_literals)
endforeach()

# Clear M17 speech is available in every distribution, independently of DMR.
set(m17_dir ${CMAKE_CURRENT_LIST_DIR}/../../../../native/m17)
add_subdirectory(${m17_dir} m17)
target_sources(sdr_dsp PRIVATE consumers/m17_pool_consumer.cpp m17_pool_route_jni.cpp
    ${m17_dir}/modem.cpp ${m17_dir}/frame.cpp)

# Signal ID uses slot-type FEC and transport checks only.
target_sources(sdr_dsp PRIVATE ${m17_dir}/../vendor/dsdcc-dmr/fec.cpp)

set(ysf_dir ${CMAKE_CURRENT_LIST_DIR}/../../../../native/ysf)
set(dstar_dir ${CMAKE_CURRENT_LIST_DIR}/../../../../native/dstar)
target_sources(sdr_dsp PRIVATE dstar_pool_route_jni.cpp ysf_pool_route_jni.cpp ${ysf_dir}/modem.cpp)
set(ZARE_YSF_BUILD_RECOVERY ON)
set(ZARE_YSF_BUILD_CODEC ${ZARE_DMR_VOICE})
add_subdirectory(${ysf_dir} ysf)
target_sources(sdr_dmr PRIVATE ysf_recovery_jni.cpp)
target_link_libraries(sdr_dmr PRIVATE zare_ysf_recovery)
if(ZARE_DMR_VOICE)
    target_sources(sdr_dmr PRIVATE ${ysf_dir}/speech_jni.cpp
        ${dstar_dir}/codec.cpp ${dstar_dir}/codec_jni.cpp)
    target_link_libraries(sdr_dmr PRIVATE zare_ysf_codec zare_mbelib)
endif()

target_link_libraries(sdr_dsp PRIVATE zare_ambe_half_rate)
