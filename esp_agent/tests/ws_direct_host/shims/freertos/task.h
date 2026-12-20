#pragma once

#include "FreeRTOS.h"

typedef void *TaskHandle_t;
typedef void (*TaskFunction_t)(void *);

BaseType_t xTaskCreateWithCaps(TaskFunction_t pxTaskCode,
                               const char *pcName,
                               uint32_t usStackDepth,
                               void *pvParameters,
                               UBaseType_t uxPriority,
                               TaskHandle_t *pxCreatedTask,
                               uint32_t uxMemoryCaps);

BaseType_t xTaskCreatePinnedToCore(TaskFunction_t pxTaskCode,
                                   const char *pcName,
                                   uint32_t usStackDepth,
                                   void *pvParameters,
                                   UBaseType_t uxPriority,
                                   TaskHandle_t *pxCreatedTask,
                                   BaseType_t xCoreID);

void vTaskDelete(TaskHandle_t xTaskToDelete);
void vTaskDelay(TickType_t xTicksToDelay);
TaskHandle_t xTaskGetCurrentTaskHandle(void);
