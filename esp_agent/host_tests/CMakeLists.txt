cmake_minimum_required(VERSION 3.16)
project(touchlink_esp_host_tests C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

option(TL_SANITIZE "Enable AddressSanitizer and UndefinedBehaviorSanitizer" ON)

set(DEFAULT_CJSON_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../managed_components/espressif__cjson/cJSON")
set(CJSON_DIR "${DEFAULT_CJSON_DIR}" CACHE PATH "Directory containing cJSON.c and cJSON.h")

if(NOT EXISTS "${CJSON_DIR}/cJSON.c")
    message(FATAL_ERROR "cJSON.c not found at ${CJSON_DIR}. Run `idf.py reconfigure` first or pass -DCJSON_DIR=/path/to/cJSON")
endif()

add_executable(test_tl_core
    test_tl_core.c
    "${CMAKE_CURRENT_SOURCE_DIR}/../main/tl_core.c"
    "${CJSON_DIR}/cJSON.c"
)

target_include_directories(test_tl_core PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/../main"
    "${CJSON_DIR}"
)

target_compile_options(test_tl_core PRIVATE -Wall -Wextra -Werror)
set_source_files_properties("${CJSON_DIR}/cJSON.c" PROPERTIES COMPILE_OPTIONS "-Wno-deprecated-declarations")

if(TL_SANITIZE AND NOT MSVC)
    target_compile_options(test_tl_core PRIVATE -fsanitize=address,undefined -fno-omit-frame-pointer -g)
    target_link_options(test_tl_core PRIVATE -fsanitize=address,undefined)
endif()

if(UNIX AND NOT APPLE)
    target_link_libraries(test_tl_core PRIVATE m)
endif()

enable_testing()
add_test(NAME tl_core_suite COMMAND test_tl_core)
