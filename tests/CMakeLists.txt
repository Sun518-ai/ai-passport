cmake_minimum_required(VERSION 3.16)
project(buddy_host_tests C)

enable_testing()

if(NOT DEFINED ENV{IDF_PATH} OR "$ENV{IDF_PATH}" STREQUAL "")
    message(FATAL_ERROR "IDF_PATH must point to an ESP-IDF checkout")
endif()

set(BUDDY_CJSON_DIR "$ENV{IDF_PATH}/components/json/cJSON")
set(BUDDY_CJSON_SOURCE "${BUDDY_CJSON_DIR}/cJSON.c")

add_executable(test_buddy_state test_buddy_state.c ../main/buddy_state.c
               ../main/buddy_protocol.c ${BUDDY_CJSON_SOURCE})
target_include_directories(test_buddy_state PRIVATE ../main ${BUDDY_CJSON_DIR})
target_compile_options(test_buddy_state PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_state COMMAND test_buddy_state)

add_executable(test_buddy_line test_buddy_line.c ../main/buddy_line.c)
target_include_directories(test_buddy_line PRIVATE ../main)
target_compile_options(test_buddy_line PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_line COMMAND test_buddy_line)

add_executable(test_buddy_ble test_buddy_ble.c ../main/buddy_ble.c ../main/buddy_ble_store.c
               ../main/buddy_ble_lifecycle.c)
target_include_directories(test_buddy_ble PRIVATE test_shims ../main)
target_compile_definitions(test_buddy_ble PRIVATE BUDDY_BLE_HOST_TEST)
target_compile_options(test_buddy_ble PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_ble COMMAND test_buddy_ble)

add_executable(test_buddy_protocol test_buddy_protocol.c ../main/buddy_protocol.c
               ${BUDDY_CJSON_SOURCE})
target_include_directories(test_buddy_protocol PRIVATE ../main ${BUDDY_CJSON_DIR})
target_compile_options(test_buddy_protocol PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_protocol COMMAND test_buddy_protocol)

add_executable(test_buddy_settings test_buddy_settings.c ../main/buddy_settings.c)
target_include_directories(test_buddy_settings PRIVATE test_shims ../main)
target_compile_definitions(test_buddy_settings PRIVATE BUDDY_SETTINGS_TESTING)
target_compile_options(test_buddy_settings PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_settings COMMAND test_buddy_settings)

add_executable(test_buddy_character test_buddy_character.c ../main/buddy_character.c)
target_include_directories(test_buddy_character PRIVATE ../main)
target_compile_options(test_buddy_character PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_character COMMAND test_buddy_character)

add_executable(test_buddy_app_logic test_buddy_app_logic.c ../main/buddy_app_logic.c)
target_include_directories(test_buddy_app_logic PRIVATE test_shims ../main)
target_compile_options(test_buddy_app_logic PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_app_logic COMMAND test_buddy_app_logic)

add_executable(test_buddy_orchestrator test_buddy_orchestrator.c
               ../main/buddy_orchestrator.c ../main/buddy_state.c
               ../main/buddy_protocol.c ${BUDDY_CJSON_SOURCE})
target_include_directories(test_buddy_orchestrator PRIVATE test_shims ../main
                           ${BUDDY_CJSON_DIR})
target_compile_options(test_buddy_orchestrator PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_orchestrator COMMAND test_buddy_orchestrator)

add_executable(test_buddy_i4 test_buddy_i4.c ../main/buddy_i4.c)
target_include_directories(test_buddy_i4 PRIVATE ../main)
add_test(NAME buddy_i4 COMMAND test_buddy_i4)

add_executable(test_buddy_sprite test_buddy_sprite.c ../main/buddy_sprite.c
               ../main/buddy_i4.c)
target_include_directories(test_buddy_sprite PRIVATE ../main)
target_compile_options(test_buddy_sprite PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_sprite COMMAND test_buddy_sprite)

add_executable(test_buddy_text_layout test_buddy_text_layout.c
               ../main/buddy_text_layout.c)
target_include_directories(test_buddy_text_layout PRIVATE ../main)
target_compile_options(test_buddy_text_layout PRIVATE -Wall -Wextra -Werror)
add_test(NAME buddy_text_layout COMMAND test_buddy_text_layout)

add_executable(test_recorder_adpcm test_recorder_adpcm.c ../main/recorder_adpcm.c)
target_include_directories(test_recorder_adpcm PRIVATE ../main)
target_compile_options(test_recorder_adpcm PRIVATE -Wall -Wextra -Werror)
target_link_libraries(test_recorder_adpcm PRIVATE m)
add_test(NAME recorder_adpcm COMMAND test_recorder_adpcm)

add_executable(test_recorder_ring test_recorder_ring.c ../main/recorder_ring.c)
target_include_directories(test_recorder_ring PRIVATE ../main)
target_compile_options(test_recorder_ring PRIVATE -Wall -Wextra -Werror)
add_test(NAME recorder_ring COMMAND test_recorder_ring)

add_executable(test_recorder_protocol test_recorder_protocol.c ../main/recorder_protocol.c
               ${BUDDY_CJSON_SOURCE})
target_include_directories(test_recorder_protocol PRIVATE ../main ${BUDDY_CJSON_DIR})
target_compile_options(test_recorder_protocol PRIVATE -Wall -Wextra -Werror)
target_link_libraries(test_recorder_protocol PRIVATE m)
add_test(NAME recorder_protocol COMMAND test_recorder_protocol)

add_executable(test_recorder_state test_recorder_state.c ../main/recorder_state.c
               ../main/recorder_protocol.c ${BUDDY_CJSON_SOURCE})
target_include_directories(test_recorder_state PRIVATE ../main ${BUDDY_CJSON_DIR})
target_compile_options(test_recorder_state PRIVATE -Wall -Wextra -Werror)
target_link_libraries(test_recorder_state PRIVATE m)
add_test(NAME recorder_state COMMAND test_recorder_state)

add_executable(test_recorder_power test_recorder_power.c ../main/recorder_power.c)
target_include_directories(test_recorder_power PRIVATE ../main)
target_compile_options(test_recorder_power PRIVATE -Wall -Wextra -Werror)
add_test(NAME recorder_power COMMAND test_recorder_power)

add_executable(test_recorder_playback test_recorder_playback.c ../main/recorder_playback.c)
target_include_directories(test_recorder_playback PRIVATE ../main)
target_compile_options(test_recorder_playback PRIVATE -Wall -Wextra -Werror)
add_test(NAME recorder_playback COMMAND test_recorder_playback)

add_executable(test_bsp_audio_recovery test_bsp_audio_recovery.c)
target_include_directories(test_bsp_audio_recovery PRIVATE audio_stubs ../components/bsp/include)
target_compile_options(test_bsp_audio_recovery PRIVATE -Wall -Wextra -Werror)
add_test(NAME bsp_audio_recovery COMMAND test_bsp_audio_recovery)

add_executable(test_bsp_battery test_bsp_battery.c)
target_include_directories(test_bsp_battery PRIVATE audio_stubs ../components/bsp/include)
target_compile_options(test_bsp_battery PRIVATE -Wall -Wextra -Werror)
add_test(NAME bsp_battery COMMAND test_bsp_battery)
