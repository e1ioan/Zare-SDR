# Reuse the pinned tiny-AES-c block primitive. Each width has a private symbol namespace.
set(vendor_aes ${CMAKE_CURRENT_SOURCE_DIR}/../../vendor/tiny-aes)
add_library(zare_m17_crypto STATIC stream.cpp)
target_compile_features(zare_m17_crypto PRIVATE cxx_std_17)
set_target_properties(zare_m17_crypto PROPERTIES POSITION_INDEPENDENT_CODE ON)
foreach(bits IN ITEMS 128 192 256)
    add_library(m17_block${bits} OBJECT ${vendor_aes}/aes.c block.c)
    target_include_directories(m17_block${bits} PRIVATE ${vendor_aes})
    target_compile_definitions(m17_block${bits} PRIVATE CBC=0 CTR=0 ECB=1 AES${bits}=1
        AES_init_ctx=m17_init${bits} AES_ECB_encrypt=m17_encrypt${bits}
        AES_ECB_decrypt=m17_inverse${bits} M17_BLOCK=m17_block${bits})
    set_target_properties(m17_block${bits} PROPERTIES POSITION_INDEPENDENT_CODE ON)
    target_sources(zare_m17_crypto PRIVATE $<TARGET_OBJECTS:m17_block${bits}>)
endforeach()
