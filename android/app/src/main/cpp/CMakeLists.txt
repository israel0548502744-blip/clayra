# Clayra's native code: mesh simplification with meshoptimizer (MIT, vendored in meshoptimizer/).
cmake_minimum_required(VERSION 3.22.1)
project(clayra_mesh CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

add_library(clayra_mesh SHARED
    clayra_mesh.cpp
    meshoptimizer/simplifier.cpp
    meshoptimizer/allocator.cpp)

target_include_directories(clayra_mesh PRIVATE meshoptimizer)
# Speed over size for the simplifier; no exceptions leave the library (caught in clayra_mesh.cpp).
target_compile_options(clayra_mesh PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections)
target_link_options(clayra_mesh PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
# 16 KB pages (Android 15+ devices may use them).
if(ANDROID)
    target_link_options(clayra_mesh PRIVATE -Wl,-z,max-page-size=16384)
else()
    # A host build for the JVM unit tests in CI (check-branch.yml): needs the JDK's JNI headers.
    target_include_directories(clayra_mesh PRIVATE $ENV{JAVA_HOME}/include $ENV{JAVA_HOME}/include/linux)
endif()
