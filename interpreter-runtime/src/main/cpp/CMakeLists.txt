# Designed and developed by 2026 skydoves (Jaewoong Eum)
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
# http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
#
# CMake build for libhotswan_interp.
#
# The .so ships inside the :interpreter-runtime AAR at jni/<abi>/libhotswan_interp.so and is loaded at
# runtime only when -Dhotswan.native=shadow is set (default off).

cmake_minimum_required(VERSION 3.22)
project(hotswan_interp CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS ON)   # need GNU computed-goto for threaded dispatch

# Export only the JNI entry points.
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

# Optimization and size settings.
add_compile_options(
    -O2
    -fno-rtti
    -fno-exceptions
    -fomit-frame-pointer
    -fdata-sections
    -ffunction-sections
    -Wall
    -Wextra
    -Wno-unused-parameter
)

add_library(hotswan_interp SHARED
    src/jni_bridge.cc
    src/native_bridge.cc
    src/decoder.cc
    src/dispatch_loop.cc
    src/frame_arena.cc
    src/exception_table.cc
)

target_include_directories(hotswan_interp PRIVATE include)

# The short git SHA the Gradle build passes as -DHOTSWAN_BUILD_HASH; hotswan_interp.h falls back to "dev".
# Quotes are stripped and re-added so the macro is a string literal whether or not the caller quoted it.
if (DEFINED HOTSWAN_BUILD_HASH)
    string(REPLACE "\"" "" HOTSWAN_BUILD_HASH_UNQUOTED "${HOTSWAN_BUILD_HASH}")
    target_compile_definitions(hotswan_interp PRIVATE "HOTSWAN_BUILD_HASH=\"${HOTSWAN_BUILD_HASH_UNQUOTED}\"")
endif()

# Android-only dependencies (log, etc.).
if (ANDROID)
    target_link_libraries(hotswan_interp PRIVATE log)
    target_link_options(hotswan_interp PRIVATE
        -Wl,--gc-sections
        -Wl,--exclude-libs,ALL
        -Wl,-z,max-page-size=16384  # AGP / Google Play 64KB-page-ready requirement (2025+)
    )
endif()
