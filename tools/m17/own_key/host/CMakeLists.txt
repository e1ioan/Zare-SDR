cmake_minimum_required(VERSION 3.22)
project(m17_own_key_test LANGUAGES C CXX)
get_filename_component(ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
add_subdirectory(${ROOT}/native/m17 speech)
add_executable(pool_frames pool_frames.cpp ${ROOT}/native/m17/modem.cpp ${ROOT}/native/m17/frame.cpp)
target_compile_features(pool_frames PRIVATE cxx_std_17)
target_include_directories(pool_frames PRIVATE ${ROOT})

if(CMAKE_SYSTEM_NAME STREQUAL "Linux")
    get_target_property(speech_sources sdr_m17_speech SOURCES)
    list(FILTER speech_sources INCLUDE REGEX "/(src|generated)/.*[.]c$")
    add_executable(speech_allocation_test
        ${ROOT}/tools/m17/speech_allocation_test.c ${ROOT}/native/m17/speech.c ${speech_sources})
    target_compile_definitions(speech_allocation_test PRIVATE
        CODEC2_MODE_EN_DEFAULT=0 CODEC2_MODE_3200_EN=1 CODEC2_MODE_1600_EN=1)
    target_include_directories(speech_allocation_test PRIVATE
        ${ROOT}/native/vendor/codec2-speech/src ${ROOT}/native/vendor/codec2-speech/generated)
    target_link_options(speech_allocation_test PRIVATE
        "-Wl,--wrap=malloc,--wrap=calloc,--wrap=free")
    target_link_libraries(speech_allocation_test PRIVATE m)
    enable_testing()
    add_test(NAME m17_speech_allocation COMMAND speech_allocation_test)
endif()
