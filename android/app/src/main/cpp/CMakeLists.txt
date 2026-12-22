cmake_minimum_required(VERSION 3.22)
project(lanphone C)
set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

# The phone host shares TailRTC and its pinned Mbed TLS with the desktop hosts.
get_filename_component(RTC "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../tailrtc" ABSOLUTE)
set(MBED_VERSION 3.6.4)
set(MBED_SHA256 ec35b18a6c593cf98c3e30db8b98ff93e8940a8c4e690e66b41dfc011d678110)
set(MBED_NAME mbedtls-${MBED_VERSION})
set(MBED_ARCHIVE "${RTC}/.deps/cache/${MBED_NAME}.tar.bz2")

# Gradle configures every ABI at once, so only one may fetch the archive.
file(MAKE_DIRECTORY "${RTC}/.deps/cache")
file(LOCK "${RTC}/.deps/cache/android.lock" GUARD FILE TIMEOUT 300)
set(MBED_HASH "")
if(EXISTS "${MBED_ARCHIVE}")
    file(SHA256 "${MBED_ARCHIVE}" MBED_HASH)
endif()
if(NOT MBED_HASH STREQUAL MBED_SHA256)
    file(DOWNLOAD
        "https://github.com/Mbed-TLS/mbedtls/releases/download/${MBED_NAME}/${MBED_NAME}.tar.bz2"
        "${MBED_ARCHIVE}" EXPECTED_HASH SHA256=${MBED_SHA256} TLS_VERIFY ON)
endif()
file(LOCK "${RTC}/.deps/cache/android.lock" RELEASE)

set(MBED "${CMAKE_CURRENT_BINARY_DIR}/${MBED_NAME}")
if(NOT EXISTS "${MBED}/library/ssl_tls.c")
    file(ARCHIVE_EXTRACT INPUT "${MBED_ARCHIVE}" DESTINATION "${CMAKE_CURRENT_BINARY_DIR}"
        PATTERNS "${MBED_NAME}/include/*" "${MBED_NAME}/library/*")
endif()

file(GLOB MBED_SOURCES "${MBED}/library/*.c")
add_library(mbed STATIC ${MBED_SOURCES})
target_include_directories(mbed PUBLIC "${MBED}/include" PRIVATE "${MBED}/library")
target_compile_definitions(mbed PUBLIC
    MBEDTLS_CONFIG_FILE="${RTC}/third_party/mbedtls_tailrtc_config.h" TAILRTC_DTLS_SERVER_ONLY=1)

add_library(lanphone SHARED phone.c
    ${RTC}/src/slab.c ${RTC}/src/sdp.c ${RTC}/src/sdp_answer.c ${RTC}/src/ice_stun.c
    ${RTC}/src/dtls.c ${RTC}/src/srtp_wrap.c ${RTC}/src/rtp_rtcp.c ${RTC}/src/bwe.c
    ${RTC}/src/sctp.c ${RTC}/src/sctp_data.c ${RTC}/src/tailrtc.c
    ${RTC}/src/tailrtc_transport.c ${RTC}/src/tailrtc_media.c)
target_include_directories(lanphone PRIVATE "${RTC}/include" "${RTC}/src")
target_compile_options(lanphone PRIVATE -Wall -Wextra -Werror)
foreach(lib mbed lanphone)
    target_compile_options(${lib} PRIVATE -O2 -fvisibility=hidden -ffunction-sections -fdata-sections)
endforeach()
target_link_options(lanphone PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
target_link_libraries(lanphone PRIVATE mbed android log m)
