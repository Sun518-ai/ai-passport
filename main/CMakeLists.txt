set(BADGE_IMAGE_SRC "badge_image.c")
if(EXISTS "${CMAKE_CURRENT_LIST_DIR}/local_assets/badge_image.c")
    set(BADGE_IMAGE_SRC "local_assets/badge_image.c")
endif()

set(CHEER_IMAGE_SRC "cheer_image.c")
if(EXISTS "${CMAKE_CURRENT_LIST_DIR}/local_assets/cheer_image.c")
    set(CHEER_IMAGE_SRC "local_assets/cheer_image.c")
endif()

idf_component_register(
    SRCS "main.c"
         "buddy_line.c"
         "buddy_ble.c"
         "buddy_ble_store.c"
         "buddy_ble_lifecycle.c"
         "recorder_adpcm.c"
         "recorder_ring.c"
         "recorder_protocol.c"
         "recorder_power.c"
         "recorder_playback.c"
         "recorder_state.c"
         "recorder_ui.c"
         "${BADGE_IMAGE_SRC}"
         "${CHEER_IMAGE_SRC}"
         "cheer_audio.c"
    INCLUDE_DIRS "."
    REQUIRES bsp bt esp_hw_support esp_timer esp_pm json nvs_flash
)

# ESP-IDF 5.5.3 only applies WRITE_ENC to generated CCCDs. Wrap the private
# registration boundary so protected CCCDs also receive READ_ENC.
target_link_libraries(${COMPONENT_LIB} INTERFACE "-Wl,--wrap=ble_att_svr_register")
target_link_libraries(${COMPONENT_LIB} INTERFACE "-Wl,-u,__wrap_ble_att_svr_register")
