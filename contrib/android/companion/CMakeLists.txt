cmake_minimum_required(VERSION 3.16)
project(companion_db CXX)

add_executable(companion_db companion_db.cpp)
target_compile_features(companion_db PRIVATE cxx_std_17)
target_compile_options(companion_db PRIVATE -Wall -Wextra -Werror)
set_target_properties(companion_db PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    CXX_EXTENSIONS OFF
)

add_executable(companion_runtime companion_runtime.cpp)
target_compile_features(companion_runtime PRIVATE cxx_std_17)
target_compile_options(companion_runtime PRIVATE -Wall -Wextra -Werror)
set_target_properties(companion_runtime PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    CXX_EXTENSIONS OFF
)

add_executable(companion_backup companion_backup.cpp)
target_compile_features(companion_backup PRIVATE cxx_std_17)
target_compile_options(companion_backup PRIVATE -Wall -Wextra -Werror)
set_target_properties(companion_backup PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    CXX_EXTENSIONS OFF
)

add_executable(companion_data companion_data.cpp)
target_compile_features(companion_data PRIVATE cxx_std_17)
target_compile_options(companion_data PRIVATE -Wall -Wextra -Werror)
set_target_properties(companion_data PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    CXX_EXTENSIONS OFF
)

add_executable(companion_control companion_control.cpp)
target_compile_features(companion_control PRIVATE cxx_std_17)
target_compile_options(companion_control PRIVATE -Wall -Wextra -Werror)
set_target_properties(companion_control PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    CXX_EXTENSIONS OFF
)

add_executable(companion_backend companion_backend.cpp)
target_compile_features(companion_backend PRIVATE cxx_std_17)
target_compile_options(companion_backend PRIVATE -Wall -Wextra -Werror)
set_target_properties(companion_backend PROPERTIES
    POSITION_INDEPENDENT_CODE ON
    CXX_EXTENSIONS OFF
)
if(ANDROID)
    target_link_options(companion_db PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,--no-undefined
    )
    target_link_options(companion_data PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,--no-undefined
    )
    target_link_options(companion_control PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,--no-undefined
    )
    target_link_options(companion_backend PRIVATE
        -Wl,-z,max-page-size=16384
        -Wl,--no-undefined
    )
endif()
