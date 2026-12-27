cmake_minimum_required(VERSION 3.16)
project(rmtest CXX)

add_executable(rmtest rmtest.cpp)
target_include_directories(rmtest PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
target_compile_features(rmtest PRIVATE cxx_std_17)
target_compile_options(rmtest PRIVATE -Wall -Wextra -Werror)
target_link_libraries(rmtest PRIVATE z)
set_target_properties(rmtest PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    CXX_EXTENSIONS OFF
    PREFIX "lib"
    SUFFIX ".so"
)
if(ANDROID)
    target_link_options(rmtest PRIVATE
        -static-libstdc++
        -Wl,-z,max-page-size=16384
        -Wl,--no-undefined
    )
endif()
