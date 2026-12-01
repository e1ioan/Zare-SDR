cmake_minimum_required(VERSION 3.16)
project(zare_rsp_probe LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(RSP_UPSTREAM ${CMAKE_CURRENT_SOURCE_DIR}/../vendor/openrsp-3.15.2-46)
set(RSP_USB ${CMAKE_CURRENT_SOURCE_DIR}/../vendor/libusb-1.0.27)
set(RSP_CORE ${RSP_UPSTREAM}/src/core)
add_library(zare_rsp_protocol STATIC
    ${RSP_CORE}/device/rsp1a/Rsp1aProtocol.cpp
    ${RSP_CORE}/device/rsp1a/Rsp1aCalc.cpp
    ${RSP_CORE}/device/rsp1a/Rsp1aTables.cpp
    ${RSP_CORE}/device/rsp1b/Rsp1bCalc.cpp
    ${RSP_CORE}/device/rsp1b/Rsp1bProtocol.cpp
    ${RSP_CORE}/device/rsp1b/Rsp1bTables.cpp
    ${RSP_CORE}/device/common/CommonRspProtocol.cpp
    ${RSP_CORE}/device/DefaultParams.cpp
    ${RSP_CORE}/dsp/Packet.cpp)
target_include_directories(zare_rsp_protocol PUBLIC ${RSP_UPSTREAM}/src ${RSP_UPSTREAM}/include)
target_compile_options(zare_rsp_protocol PRIVATE -ffp-contract=off)
set_source_files_properties(${RSP_CORE}/dsp/Packet.cpp PROPERTIES COMPILE_OPTIONS "-O2")
add_library(zare_rsp_probe_core STATIC probe.cpp)
target_include_directories(zare_rsp_probe_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(zare_rsp_probe_core PUBLIC zare_rsp_protocol)
target_compile_options(zare_rsp_probe_core PRIVATE -O2 -Wall -Wextra -Werror)
if(ANDROID)
    # Separate, hidden libusb copy. No options or symbols can affect the existing RTL driver.
    add_library(zare_rsp_usb STATIC
        ${RSP_USB}/libusb/core.c ${RSP_USB}/libusb/descriptor.c ${RSP_USB}/libusb/hotplug.c
        ${RSP_USB}/libusb/io.c ${RSP_USB}/libusb/sync.c ${RSP_USB}/libusb/strerror.c
        ${RSP_USB}/libusb/os/linux_usbfs.c ${RSP_USB}/libusb/os/events_posix.c
        ${RSP_USB}/libusb/os/threads_posix.c ${RSP_USB}/libusb/os/linux_netlink.c)
    target_include_directories(zare_rsp_usb PUBLIC ${RSP_USB}/libusb PRIVATE ${RSP_USB}/libusb/os)
    target_compile_definitions(zare_rsp_usb PRIVATE _GNU_SOURCE)
    target_compile_options(zare_rsp_usb PRIVATE -fvisibility=hidden)
    add_library(zare_rsp_probe SHARED usb_transport.cpp probe_jni.cpp)
    target_link_libraries(zare_rsp_probe PRIVATE zare_rsp_probe_core zare_rsp_usb log)
    target_link_options(zare_rsp_probe PRIVATE -Wl,-z,max-page-size=16384 -Wl,--exclude-libs,ALL
        -Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map)
    target_compile_options(zare_rsp_probe PRIVATE -O2 -Wall -Wextra -Werror -fvisibility=hidden)
else()
    find_package(Threads REQUIRED)
    enable_testing()
    add_executable(rsp_packed_iq_tests tests/packed_iq.cpp)
    target_link_libraries(rsp_packed_iq_tests PRIVATE zare_rsp_probe_core)
    target_compile_options(rsp_packed_iq_tests PRIVATE -Wall -Wextra -Werror -UNDEBUG)
    add_test(NAME rsp_packed_iq COMMAND rsp_packed_iq_tests)
    add_executable(rsp_probe_tests ../../tools/rsp/probe_tests.cpp ../../app/src/main/cpp/pool/iq_pool.cpp)
    target_include_directories(rsp_probe_tests PRIVATE ../../app/src/main/cpp/pool)
    target_link_libraries(rsp_probe_tests PRIVATE zare_rsp_probe_core Threads::Threads)
    target_compile_options(rsp_probe_tests PRIVATE -Wall -Wextra -Werror -UNDEBUG)
    add_test(NAME rsp_probe_host COMMAND rsp_probe_tests)
    add_executable(rsp_usb_pump_tests usb_transport.cpp ../../tools/rsp/mock_libusb.cpp ../../tools/rsp/usb_pump_tests.cpp)
    target_include_directories(rsp_usb_pump_tests PRIVATE ${RSP_USB}/libusb)
    target_link_libraries(rsp_usb_pump_tests PRIVATE zare_rsp_probe_core Threads::Threads)
    target_compile_options(rsp_usb_pump_tests PRIVATE -Wall -Wextra -Werror -UNDEBUG)
    add_test(NAME rsp_usb_pump COMMAND rsp_usb_pump_tests)
    find_package(JNI)
    if(JNI_FOUND)
        add_library(rsp_base_mock OBJECT ../../tools/rsp/mock_libusb.cpp)
        target_include_directories(rsp_base_mock PRIVATE ${RSP_USB}/libusb)
        target_compile_definitions(rsp_base_mock PRIVATE
            libusb_submit_transfer=rsp_mock_submit_transfer
            libusb_control_transfer=rsp_mock_control_transfer)
        add_library(zare_rsp_probe SHARED usb_transport.cpp probe_jni.cpp
            tests/mock_bulk_format.cpp $<TARGET_OBJECTS:rsp_base_mock>)
        target_include_directories(zare_rsp_probe PRIVATE ${JNI_INCLUDE_DIRS} ${RSP_USB}/libusb)
        target_link_libraries(zare_rsp_probe PRIVATE zare_rsp_probe_core Threads::Threads)
        target_compile_options(zare_rsp_probe PRIVATE -O2 -Wall -Wextra -Werror)
    endif()
endif()

if(NOT ANDROID)
 add_executable(rsp_preview_tests ../../tools/rsp/preview_tests.cpp)
 target_include_directories(rsp_preview_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
 target_compile_options(rsp_preview_tests PRIVATE -O2 -Wall -Wextra -Werror -UNDEBUG)
 add_test(NAME rsp_preview COMMAND rsp_preview_tests)
endif()
