cmake_minimum_required(VERSION 3.22.1)
project(fold_display C)

set(FREERDP_LIBS "${CMAKE_CURRENT_LIST_DIR}/../../../jni/libs/deps/FreeRDP/client/Android/Studio/freeRDPCore/src/main/jniLibs/${ANDROID_ABI}")
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ENABLE_UTILS OFF CACHE BOOL "" FORCE)
set(ENABLE_EXAMPLES OFF CACHE BOOL "" FORCE)
set(ENABLE_LIBKRB5 OFF CACHE BOOL "" FORCE)
set(ENABLE_GSSAPI OFF CACHE BOOL "" FORCE)
set(ENABLE_LIBDCERPC OFF CACHE BOOL "" FORCE)
add_subdirectory("${SMB2_SOURCE_DIR}" "${CMAKE_CURRENT_BINARY_DIR}/smb2" EXCLUDE_FROM_ALL)

add_library(fold_display SHARED display_control.c clipboard_channel.c rdp_cursor.c remote_shadow.c remote_shadow_rpc.c)
target_include_directories(fold_display PRIVATE
    "${FREERDP_LIBS}/include"
    "${FREERDP_LIBS}/include/freerdp2"
    "${FREERDP_LIBS}/include/winpr2"
    "${SMB2_SOURCE_DIR}/include")
target_link_directories(fold_display PRIVATE "${FREERDP_LIBS}")
target_link_libraries(fold_display PRIVATE freerdp2 freerdp-client2 winpr2 smb2)
target_compile_options(fold_display PRIVATE -Wall -Wextra -Wno-unused-parameter)
target_link_options(fold_display PRIVATE "-Wl,-z,max-page-size=16384")

get_filename_component(SOURCE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)
target_compile_options(fold_display PRIVATE "-ffile-prefix-map=${SOURCE_ROOT}=.")
