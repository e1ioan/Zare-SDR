# Include the DMR-owned native/common target first when building recovery.
# The plugin can select only the codec and supply its own mbelib target.
option(ZARE_YSF_BUILD_RECOVERY "Build codec-free YSF speech recovery" ON)
option(ZARE_YSF_BUILD_CODEC "Build the optional YSF speech codec" OFF)
if(ZARE_YSF_BUILD_RECOVERY)
    add_library(zare_ysf_recovery STATIC speech.cpp)
    target_compile_features(zare_ysf_recovery PUBLIC cxx_std_17)
    target_link_libraries(zare_ysf_recovery PUBLIC zare_ambe_half_rate)
    set_target_properties(zare_ysf_recovery PROPERTIES POSITION_INDEPENDENT_CODE ON)
endif()
if(ZARE_YSF_BUILD_CODEC)
    add_library(zare_ysf_codec STATIC codec.cpp)
    target_compile_features(zare_ysf_codec PUBLIC cxx_std_17)
    set_target_properties(zare_ysf_codec PROPERTIES POSITION_INDEPENDENT_CODE ON)
    # Final full/plugin link supplies the project's seeded mbelib implementation.
endif()
