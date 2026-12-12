cmake_minimum_required(VERSION 3.22.1)
project(airplayfair C)

set(PLAYFAIR_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/playfair)

add_library(airplayfair SHARED
    playfair_jni.c
    ${PLAYFAIR_DIR}/playfair.c
    ${PLAYFAIR_DIR}/omg_hax.c
    ${PLAYFAIR_DIR}/hand_garble.c
    ${PLAYFAIR_DIR}/modified_md5.c
    ${PLAYFAIR_DIR}/sap_hash.c
)

target_include_directories(airplayfair PRIVATE ${PLAYFAIR_DIR})
set_target_properties(airplayfair PROPERTIES C_STANDARD 11 C_STANDARD_REQUIRED ON)
target_compile_options(airplayfair PRIVATE -O2 -Wno-unused-variable -Wno-unused-function -Wno-int-conversion -Wno-incompatible-pointer-types)
