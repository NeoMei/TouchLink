idf_component_register(
    SRCS
        "main.c"
        "ble_agent.c"
        "board_hw.c"
        "cmd_engine.c"
        "ui_app.c"
    INCLUDE_DIRS "."
    REQUIRES
        esp32_s3_touch_lcd_1_83
        lvgl__lvgl
        nvs_flash
        bt
        esp_timer
        esp_driver_i2c
)
