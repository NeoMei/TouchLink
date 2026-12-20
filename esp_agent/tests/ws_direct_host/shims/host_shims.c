#include <CommonCrypto/CommonDigest.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <poll.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>

#include "esp_err.h"
#include "esp_event.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "esp_tls.h"
#include "esp_tls_crypto.h"
#include "esp_transport.h"
#include "esp_transport_internal.h"
#include "esp_transport_tcp.h"
#include "freertos/FreeRTOS.h"
#include "freertos/event_groups.h"
#include "freertos/queue.h"
#include "freertos/semphr.h"
#include "freertos/task.h"

/* ---------------- esp_timer with optional test time offset ---------------- */
static pthread_mutex_t s_time_mux = PTHREAD_MUTEX_INITIALIZER;
static int64_t s_time_offset_us = 0;

int64_t esp_timer_get_time(void)
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    int64_t base_us = (int64_t)ts.tv_sec * 1000000LL + (int64_t)(ts.tv_nsec / 1000LL);
    pthread_mutex_lock(&s_time_mux);
    int64_t off = s_time_offset_us;
    pthread_mutex_unlock(&s_time_mux);
    return base_us + off;
}

void test_shim_advance_time_ms(int64_t delta_ms)
{
    pthread_mutex_lock(&s_time_mux);
    s_time_offset_us += delta_ms * 1000LL;
    pthread_mutex_unlock(&s_time_mux);
}

static struct timespec realtime_deadline_ms(TickType_t ticks_ms)
{
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    uint64_t ns = (uint64_t)ts.tv_nsec + (uint64_t)ticks_ms * 1000000ULL;
    ts.tv_sec += (time_t)(ns / 1000000000ULL);
    ts.tv_nsec = (long)(ns % 1000000000ULL);
    return ts;
}

/* ---------------- FreeRTOS Tasks ---------------- */
typedef struct {
    pthread_t thr;
    TaskFunction_t fn;
    void *arg;
    pthread_mutex_t ready_m;
    pthread_cond_t ready_c;
    bool ready;
} host_task_t;

static __thread TaskHandle_t t_current_task = NULL;

static void *task_trampoline(void *p)
{
    host_task_t *t = (host_task_t *)p;
    t_current_task = (TaskHandle_t)t;
    pthread_mutex_lock(&t->ready_m);
    t->ready = true;
    pthread_cond_signal(&t->ready_c);
    pthread_mutex_unlock(&t->ready_m);
    t->fn(t->arg);
    return NULL;
}

BaseType_t xTaskCreatePinnedToCore(TaskFunction_t pxTaskCode,
                                   const char *pcName,
                                   uint32_t usStackDepth,
                                   void *pvParameters,
                                   UBaseType_t uxPriority,
                                   TaskHandle_t *pxCreatedTask,
                                   BaseType_t xCoreID)
{
    (void)pcName;
    (void)usStackDepth;
    (void)uxPriority;
    (void)xCoreID;
    host_task_t *t = calloc(1, sizeof(host_task_t));
    if (!t) return pdFALSE;
    t->fn = pxTaskCode;
    t->arg = pvParameters;
    pthread_mutex_init(&t->ready_m, NULL);
    pthread_cond_init(&t->ready_c, NULL);
    if (pxCreatedTask) *pxCreatedTask = (TaskHandle_t)t;

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    int rc = pthread_create(&t->thr, &attr, task_trampoline, t);
    pthread_attr_destroy(&attr);
    if (rc != 0) {
        free(t);
        if (pxCreatedTask) *pxCreatedTask = NULL;
        return pdFALSE;
    }
    pthread_mutex_lock(&t->ready_m);
    while (!t->ready) {
        pthread_cond_wait(&t->ready_c, &t->ready_m);
    }
    pthread_mutex_unlock(&t->ready_m);
    return pdTRUE;
}

BaseType_t xTaskCreateWithCaps(TaskFunction_t pxTaskCode,
                               const char *pcName,
                               uint32_t usStackDepth,
                               void *pvParameters,
                               UBaseType_t uxPriority,
                               TaskHandle_t *pxCreatedTask,
                               uint32_t uxMemoryCaps)
{
    (void)uxMemoryCaps;
    return xTaskCreatePinnedToCore(pxTaskCode, pcName, usStackDepth, pvParameters, uxPriority, pxCreatedTask, tskNO_AFFINITY);
}

void vTaskDelete(TaskHandle_t xTaskToDelete)
{
    if (xTaskToDelete == NULL || xTaskToDelete == t_current_task) {
        pthread_exit(NULL);
    }
}

void vTaskDelay(TickType_t xTicksToDelay)
{
    if (xTicksToDelay == 0) {
        sched_yield();
        return;
    }
    struct timespec req = {
        .tv_sec = (time_t)(xTicksToDelay / 1000U),
        .tv_nsec = (long)((xTicksToDelay % 1000U) * 1000000UL),
    };
    nanosleep(&req, NULL);
}

TaskHandle_t xTaskGetCurrentTaskHandle(void)
{
    return t_current_task;
}

/* ---------------- FreeRTOS Semaphores / Mutexes ---------------- */
typedef struct {
    pthread_mutex_t m;
    pthread_cond_t c;
    bool recursive;
    int count;
    pthread_t owner;
} host_sem_t;

static SemaphoreHandle_t create_sem(bool recursive)
{
    host_sem_t *s = calloc(1, sizeof(host_sem_t));
    if (!s) return NULL;
    pthread_mutex_init(&s->m, NULL);
    pthread_cond_init(&s->c, NULL);
    s->recursive = recursive;
    return (SemaphoreHandle_t)s;
}

SemaphoreHandle_t xSemaphoreCreateMutex(void) { return create_sem(false); }
SemaphoreHandle_t xSemaphoreCreateRecursiveMutex(void) { return create_sem(true); }

void vSemaphoreDelete(SemaphoreHandle_t xSemaphore)
{
    host_sem_t *s = (host_sem_t *)xSemaphore;
    if (!s) return;
    pthread_cond_destroy(&s->c);
    pthread_mutex_destroy(&s->m);
    free(s);
}

static BaseType_t sem_take_impl(SemaphoreHandle_t xSemaphore, TickType_t xBlockTime, bool recursive)
{
    host_sem_t *s = (host_sem_t *)xSemaphore;
    if (!s) return pdFALSE;
    pthread_t self = pthread_self();
    pthread_mutex_lock(&s->m);
    if (recursive && s->count > 0 && pthread_equal(s->owner, self)) {
        s->count++;
        pthread_mutex_unlock(&s->m);
        return pdTRUE;
    }
    if (xBlockTime == 0) {
        if (s->count > 0) {
            pthread_mutex_unlock(&s->m);
            return pdFALSE;
        }
    } else if (xBlockTime == portMAX_DELAY) {
        while (s->count > 0) {
            pthread_cond_wait(&s->c, &s->m);
        }
    } else {
        struct timespec dl = realtime_deadline_ms(xBlockTime);
        while (s->count > 0) {
            if (pthread_cond_timedwait(&s->c, &s->m, &dl) == ETIMEDOUT) {
                if (s->count > 0) {
                    pthread_mutex_unlock(&s->m);
                    return pdFALSE;
                }
                break;
            }
        }
    }
    s->count = 1;
    s->owner = self;
    pthread_mutex_unlock(&s->m);
    return pdTRUE;
}

static BaseType_t sem_give_impl(SemaphoreHandle_t xSemaphore, bool recursive)
{
    host_sem_t *s = (host_sem_t *)xSemaphore;
    if (!s) return pdFALSE;
    pthread_mutex_lock(&s->m);
    if (s->count > 0) {
        if (recursive) {
            s->count--;
        } else {
            s->count = 0;
        }
        if (s->count == 0) {
            pthread_cond_signal(&s->c);
        }
    }
    pthread_mutex_unlock(&s->m);
    return pdTRUE;
}

BaseType_t xSemaphoreTake(SemaphoreHandle_t xSemaphore, TickType_t xBlockTime)
{
    return sem_take_impl(xSemaphore, xBlockTime, false);
}

BaseType_t xSemaphoreTakeRecursive(SemaphoreHandle_t xSemaphore, TickType_t xBlockTime)
{
    return sem_take_impl(xSemaphore, xBlockTime, true);
}

BaseType_t xSemaphoreGive(SemaphoreHandle_t xSemaphore)
{
    return sem_give_impl(xSemaphore, false);
}

BaseType_t xSemaphoreGiveRecursive(SemaphoreHandle_t xSemaphore)
{
    return sem_give_impl(xSemaphore, true);
}

/* ---------------- FreeRTOS Queues ---------------- */
typedef struct {
    pthread_mutex_t m;
    pthread_cond_t not_empty;
    pthread_cond_t not_full;
    uint8_t *buf;
    size_t cap;
    size_t item_sz;
    size_t head;
    size_t tail;
    size_t count;
} host_queue_t;

QueueHandle_t xQueueCreate(UBaseType_t uxQueueLength, UBaseType_t uxItemSize)
{
    host_queue_t *q = calloc(1, sizeof(host_queue_t));
    if (!q) return NULL;
    q->buf = calloc(uxQueueLength, uxItemSize);
    if (!q->buf) {
        free(q);
        return NULL;
    }
    q->cap = uxQueueLength;
    q->item_sz = uxItemSize;
    pthread_mutex_init(&q->m, NULL);
    pthread_cond_init(&q->not_empty, NULL);
    pthread_cond_init(&q->not_full, NULL);
    return (QueueHandle_t)q;
}

void vQueueDelete(QueueHandle_t xQueue)
{
    host_queue_t *q = (host_queue_t *)xQueue;
    if (!q) return;
    pthread_cond_destroy(&q->not_empty);
    pthread_cond_destroy(&q->not_full);
    pthread_mutex_destroy(&q->m);
    free(q->buf);
    free(q);
}

BaseType_t xQueueSend(QueueHandle_t xQueue, const void *pvItemToQueue, TickType_t xTicksToWait)
{
    host_queue_t *q = (host_queue_t *)xQueue;
    if (!q || !pvItemToQueue) return pdFALSE;
    pthread_mutex_lock(&q->m);
    if (xTicksToWait == 0) {
        if (q->count == q->cap) {
            pthread_mutex_unlock(&q->m);
            return pdFALSE;
        }
    } else if (xTicksToWait == portMAX_DELAY) {
        while (q->count == q->cap) {
            pthread_cond_wait(&q->not_full, &q->m);
        }
    } else {
        struct timespec dl = realtime_deadline_ms(xTicksToWait);
        while (q->count == q->cap) {
            if (pthread_cond_timedwait(&q->not_full, &q->m, &dl) == ETIMEDOUT) {
                if (q->count == q->cap) {
                    pthread_mutex_unlock(&q->m);
                    return pdFALSE;
                }
                break;
            }
        }
    }
    memcpy(q->buf + q->tail * q->item_sz, pvItemToQueue, q->item_sz);
    q->tail = (q->tail + 1) % q->cap;
    q->count++;
    pthread_cond_signal(&q->not_empty);
    pthread_mutex_unlock(&q->m);
    return pdTRUE;
}

BaseType_t xQueueReceive(QueueHandle_t xQueue, void *pvBuffer, TickType_t xTicksToWait)
{
    host_queue_t *q = (host_queue_t *)xQueue;
    if (!q || !pvBuffer) return pdFALSE;
    pthread_mutex_lock(&q->m);
    if (xTicksToWait == 0) {
        if (q->count == 0) {
            pthread_mutex_unlock(&q->m);
            return pdFALSE;
        }
    } else if (xTicksToWait == portMAX_DELAY) {
        while (q->count == 0) {
            pthread_cond_wait(&q->not_empty, &q->m);
        }
    } else {
        struct timespec dl = realtime_deadline_ms(xTicksToWait);
        while (q->count == 0) {
            if (pthread_cond_timedwait(&q->not_empty, &q->m, &dl) == ETIMEDOUT) {
                if (q->count == 0) {
                    pthread_mutex_unlock(&q->m);
                    return pdFALSE;
                }
                break;
            }
        }
    }
    memcpy(pvBuffer, q->buf + q->head * q->item_sz, q->item_sz);
    q->head = (q->head + 1) % q->cap;
    q->count--;
    pthread_cond_signal(&q->not_full);
    pthread_mutex_unlock(&q->m);
    return pdTRUE;
}

/* ---------------- FreeRTOS EventGroups ---------------- */
typedef struct {
    pthread_mutex_t m;
    pthread_cond_t c;
    EventBits_t bits;
} host_eg_t;

EventGroupHandle_t xEventGroupCreate(void)
{
    host_eg_t *eg = calloc(1, sizeof(host_eg_t));
    if (!eg) return NULL;
    pthread_mutex_init(&eg->m, NULL);
    pthread_cond_init(&eg->c, NULL);
    return (EventGroupHandle_t)eg;
}

void vEventGroupDelete(EventGroupHandle_t xEventGroup)
{
    host_eg_t *eg = (host_eg_t *)xEventGroup;
    if (!eg) return;
    pthread_cond_destroy(&eg->c);
    pthread_mutex_destroy(&eg->m);
    free(eg);
}

EventBits_t xEventGroupSetBits(EventGroupHandle_t xEventGroup, EventBits_t uxBitsToSet)
{
    host_eg_t *eg = (host_eg_t *)xEventGroup;
    pthread_mutex_lock(&eg->m);
    eg->bits |= uxBitsToSet;
    EventBits_t res = eg->bits;
    pthread_cond_broadcast(&eg->c);
    pthread_mutex_unlock(&eg->m);
    return res;
}

EventBits_t xEventGroupClearBits(EventGroupHandle_t xEventGroup, EventBits_t uxBitsToClear)
{
    host_eg_t *eg = (host_eg_t *)xEventGroup;
    pthread_mutex_lock(&eg->m);
    EventBits_t prev = eg->bits;
    eg->bits &= ~uxBitsToClear;
    pthread_mutex_unlock(&eg->m);
    return prev;
}

EventBits_t xEventGroupGetBits(EventGroupHandle_t xEventGroup)
{
    host_eg_t *eg = (host_eg_t *)xEventGroup;
    pthread_mutex_lock(&eg->m);
    EventBits_t res = eg->bits;
    pthread_mutex_unlock(&eg->m);
    return res;
}

static bool eg_match(EventBits_t cur, EventBits_t wait_bits, BaseType_t wait_all)
{
    if (wait_all) {
        return (cur & wait_bits) == wait_bits;
    }
    return (cur & wait_bits) != 0;
}

EventBits_t xEventGroupWaitBits(EventGroupHandle_t xEventGroup,
                                EventBits_t uxBitsToWaitFor,
                                BaseType_t xClearOnExit,
                                BaseType_t xWaitForAllBits,
                                TickType_t xTicksToWait)
{
    host_eg_t *eg = (host_eg_t *)xEventGroup;
    pthread_mutex_lock(&eg->m);
    if (xTicksToWait == portMAX_DELAY) {
        while (!eg_match(eg->bits, uxBitsToWaitFor, xWaitForAllBits)) {
            pthread_cond_wait(&eg->c, &eg->m);
        }
    } else if (xTicksToWait > 0) {
        struct timespec dl = realtime_deadline_ms(xTicksToWait);
        while (!eg_match(eg->bits, uxBitsToWaitFor, xWaitForAllBits)) {
            if (pthread_cond_timedwait(&eg->c, &eg->m, &dl) == ETIMEDOUT) {
                break;
            }
        }
    }
    EventBits_t res = eg->bits;
    if (eg_match(res, uxBitsToWaitFor, xWaitForAllBits) && xClearOnExit) {
        eg->bits &= ~uxBitsToWaitFor;
    }
    pthread_mutex_unlock(&eg->m);
    return res;
}

/* ---------------- esp_event loop ---------------- */
#define MAX_EV_HANDLERS 8
#define MAX_EV_QUEUE    16

typedef struct {
    esp_event_base_t base;
    int32_t id;
    esp_event_handler_t fn;
    void *arg;
    bool used;
} host_ev_handler_t;

typedef struct {
    esp_event_base_t base;
    int32_t id;
    void *data;
    size_t data_sz;
} host_ev_item_t;

typedef struct {
    pthread_mutex_t m;
    host_ev_handler_t handlers[MAX_EV_HANDLERS];
    host_ev_item_t queue[MAX_EV_QUEUE];
    size_t q_head;
    size_t q_tail;
    size_t q_count;
} host_ev_loop_t;

esp_err_t esp_event_loop_create(const esp_event_loop_args_t *event_loop_args, esp_event_loop_handle_t *event_loop)
{
    (void)event_loop_args;
    host_ev_loop_t *l = calloc(1, sizeof(host_ev_loop_t));
    if (!l) return ESP_ERR_NO_MEM;
    pthread_mutex_init(&l->m, NULL);
    *event_loop = l;
    return ESP_OK;
}

esp_err_t esp_event_loop_delete(esp_event_loop_handle_t event_loop)
{
    host_ev_loop_t *l = (host_ev_loop_t *)event_loop;
    if (!l) return ESP_ERR_INVALID_ARG;
    pthread_mutex_lock(&l->m);
    while (l->q_count > 0) {
        free(l->queue[l->q_head].data);
        l->q_head = (l->q_head + 1) % MAX_EV_QUEUE;
        l->q_count--;
    }
    pthread_mutex_unlock(&l->m);
    pthread_mutex_destroy(&l->m);
    free(l);
    return ESP_OK;
}

esp_err_t esp_event_post_to(esp_event_loop_handle_t event_loop,
                          esp_event_base_t event_base,
                          int32_t event_id,
                          const void *event_data,
                          size_t event_data_size,
                          TickType_t ticks_to_wait)
{
    (void)ticks_to_wait;
    host_ev_loop_t *l = (host_ev_loop_t *)event_loop;
    if (!l) return ESP_ERR_INVALID_ARG;
    void *copy = NULL;
    if (event_data && event_data_size > 0) {
        copy = malloc(event_data_size);
        if (!copy) return ESP_ERR_NO_MEM;
        memcpy(copy, event_data, event_data_size);
    }
    pthread_mutex_lock(&l->m);
    if (l->q_count == MAX_EV_QUEUE) {
        pthread_mutex_unlock(&l->m);
        free(copy);
        return ESP_FAIL;
    }
    l->queue[l->q_tail] = (host_ev_item_t){
        .base = event_base,
        .id = event_id,
        .data = copy,
        .data_sz = event_data_size,
    };
    l->q_tail = (l->q_tail + 1) % MAX_EV_QUEUE;
    l->q_count++;
    pthread_mutex_unlock(&l->m);
    return ESP_OK;
}

esp_err_t esp_event_loop_run(esp_event_loop_handle_t event_loop, TickType_t ticks_to_run)
{
    (void)ticks_to_run;
    host_ev_loop_t *l = (host_ev_loop_t *)event_loop;
    if (!l) return ESP_ERR_INVALID_ARG;
    while (1) {
        pthread_mutex_lock(&l->m);
        if (l->q_count == 0) {
            pthread_mutex_unlock(&l->m);
            break;
        }
        host_ev_item_t item = l->queue[l->q_head];
        l->q_head = (l->q_head + 1) % MAX_EV_QUEUE;
        l->q_count--;

        host_ev_handler_t snapshot[MAX_EV_HANDLERS];
        memcpy(snapshot, l->handlers, sizeof(snapshot));
        pthread_mutex_unlock(&l->m);

        for (int i = 0; i < MAX_EV_HANDLERS; i++) {
            if (snapshot[i].used &&
                (snapshot[i].base == item.base || strcmp(snapshot[i].base, item.base) == 0) &&
                (snapshot[i].id == -1 || snapshot[i].id == item.id)) {
                snapshot[i].fn(snapshot[i].arg, item.base, item.id, item.data);
            }
        }
        free(item.data);
    }
    return ESP_OK;
}

esp_err_t esp_event_handler_register_with(esp_event_loop_handle_t event_loop,
                                          esp_event_base_t event_base,
                                          int32_t event_id,
                                          esp_event_handler_t event_handler,
                                          void *event_handler_arg)
{
    host_ev_loop_t *l = (host_ev_loop_t *)event_loop;
    if (!l || !event_handler) return ESP_ERR_INVALID_ARG;
    pthread_mutex_lock(&l->m);
    for (int i = 0; i < MAX_EV_HANDLERS; i++) {
        if (!l->handlers[i].used) {
            l->handlers[i] = (host_ev_handler_t){
                .base = event_base,
                .id = event_id,
                .fn = event_handler,
                .arg = event_handler_arg,
                .used = true,
            };
            pthread_mutex_unlock(&l->m);
            return ESP_OK;
        }
    }
    pthread_mutex_unlock(&l->m);
    return ESP_ERR_NO_MEM;
}

esp_err_t esp_event_handler_unregister_with(esp_event_loop_handle_t event_loop,
                                            esp_event_base_t event_base,
                                            int32_t event_id,
                                            esp_event_handler_t event_handler)
{
    host_ev_loop_t *l = (host_ev_loop_t *)event_loop;
    if (!l || !event_handler) return ESP_ERR_INVALID_ARG;
    pthread_mutex_lock(&l->m);
    for (int i = 0; i < MAX_EV_HANDLERS; i++) {
        if (l->handlers[i].used && l->handlers[i].fn == event_handler &&
            l->handlers[i].id == event_id &&
            (l->handlers[i].base == event_base || strcmp(l->handlers[i].base, event_base) == 0)) {
            l->handlers[i].used = false;
        }
    }
    pthread_mutex_unlock(&l->m);
    return ESP_OK;
}

/* ---------------- Crypto (SHA1 + Base64) ---------------- */
int esp_crypto_sha1(const unsigned char *input, size_t ilen, unsigned char output[20])
{
    CC_SHA1(input, (CC_LONG)ilen, output);
    return 0;
}

int esp_crypto_base64_encode(unsigned char *dst, size_t dlen, size_t *olen, const unsigned char *src, size_t slen)
{
    static const char tbl[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    size_t req = ((slen + 2) / 3) * 4 + 1;
    if (olen) *olen = req - 1;
    if (dst == NULL || dlen < req) {
        return -1;
    }
    size_t j = 0;
    for (size_t i = 0; i < slen; i += 3) {
        uint32_t v = ((uint32_t)src[i]) << 16;
        if (i + 1 < slen) v |= ((uint32_t)src[i + 1]) << 8;
        if (i + 2 < slen) v |= (uint32_t)src[i + 2];
        dst[j++] = (unsigned char)tbl[(v >> 18) & 0x3F];
        dst[j++] = (unsigned char)tbl[(v >> 12) & 0x3F];
        dst[j++] = (i + 1 < slen) ? (unsigned char)tbl[(v >> 6) & 0x3F] : '=';
        dst[j++] = (i + 2 < slen) ? (unsigned char)tbl[v & 0x3F] : '=';
    }
    dst[j] = '\0';
    if (olen) *olen = j;
    return 0;
}

/* ---------------- POSIX TCP esp_transport ---------------- */
typedef struct {
    int sock;
} tcp_transport_data_t;

static int tcp_connect(esp_transport_handle_t t, const char *host, int port, int timeout_ms)
{
    tcp_transport_data_t *d = (tcp_transport_data_t *)esp_transport_get_context_data(t);
    if (!d) return -1;
    char port_str[16];
    snprintf(port_str, sizeof(port_str), "%d", port);

    struct addrinfo hints = { .ai_family = AF_UNSPEC, .ai_socktype = SOCK_STREAM };
    struct addrinfo *res = NULL;
    if (getaddrinfo(host, port_str, &hints, &res) != 0 || !res) {
        capture_tcp_transport_error(t, ERR_TCP_TRANSPORT_CONNECTION_FAILED);
        return -1;
    }

    int fd = -1;
    for (struct addrinfo *rp = res; rp; rp = rp->ai_next) {
        fd = socket(rp->ai_family, rp->ai_socktype, rp->ai_protocol);
        if (fd < 0) continue;
        int one = 1;
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &one, sizeof(one));
        int flags = fcntl(fd, F_GETFL, 0);
        fcntl(fd, F_SETFL, flags | O_NONBLOCK);

        int rc = connect(fd, rp->ai_addr, rp->ai_addrlen);
        if (rc < 0 && errno != EINPROGRESS) {
            close(fd);
            fd = -1;
            continue;
        }
        if (rc != 0) {
            struct pollfd pfd = { .fd = fd, .events = POLLOUT };
            int prc = poll(&pfd, 1, timeout_ms > 0 ? timeout_ms : 5000);
            int so_err = 0;
            socklen_t sl = sizeof(so_err);
            getsockopt(fd, SOL_SOCKET, SO_ERROR, &so_err, &sl);
            if (prc <= 0 || so_err != 0) {
                errno = so_err ? so_err : ETIMEDOUT;
                esp_transport_capture_errno(t, errno);
                close(fd);
                fd = -1;
                continue;
            }
        }
        fcntl(fd, F_SETFL, flags);
        break;
    }
    freeaddrinfo(res);
    if (fd < 0) {
        capture_tcp_transport_error(t, ERR_TCP_TRANSPORT_CONNECTION_FAILED);
        return -1;
    }
    d->sock = fd;
    return fd;
}

static int tcp_poll_read(esp_transport_handle_t t, int timeout_ms)
{
    tcp_transport_data_t *d = (tcp_transport_data_t *)esp_transport_get_context_data(t);
    if (!d || d->sock < 0) return -1;
    struct pollfd pfd = { .fd = d->sock, .events = POLLIN };
    int rc = poll(&pfd, 1, timeout_ms);
    if (rc < 0) {
        esp_transport_capture_errno(t, errno);
        return -1;
    }
    if (rc > 0 && (pfd.revents & (POLLERR | POLLNVAL))) {
        return -1;
    }
    return rc;
}

static int tcp_poll_write(esp_transport_handle_t t, int timeout_ms)
{
    tcp_transport_data_t *d = (tcp_transport_data_t *)esp_transport_get_context_data(t);
    if (!d || d->sock < 0) return -1;
    struct pollfd pfd = { .fd = d->sock, .events = POLLOUT };
    return poll(&pfd, 1, timeout_ms);
}

static int tcp_read(esp_transport_handle_t t, char *buffer, int len, int timeout_ms)
{
    tcp_transport_data_t *d = (tcp_transport_data_t *)esp_transport_get_context_data(t);
    if (!d || d->sock < 0) return -1;
    int prc = tcp_poll_read(t, timeout_ms);
    if (prc <= 0) return prc;
    ssize_t r = recv(d->sock, buffer, (size_t)len, 0);
    if (r == 0) {
        capture_tcp_transport_error(t, ERR_TCP_TRANSPORT_CONNECTION_CLOSED_BY_FIN);
        return -1;
    }
    if (r < 0) {
        esp_transport_capture_errno(t, errno);
        return -1;
    }
    return (int)r;
}

static int tcp_write(esp_transport_handle_t t, const char *buffer, int len, int timeout_ms)
{
    tcp_transport_data_t *d = (tcp_transport_data_t *)esp_transport_get_context_data(t);
    if (!d || d->sock < 0) return -1;
    int prc = tcp_poll_write(t, timeout_ms);
    if (prc <= 0) return prc;
    ssize_t w = send(d->sock, buffer, (size_t)len, 0);
    if (w < 0) {
        esp_transport_capture_errno(t, errno);
        return -1;
    }
    return (int)w;
}

static int tcp_close(esp_transport_handle_t t)
{
    tcp_transport_data_t *d = (tcp_transport_data_t *)esp_transport_get_context_data(t);
    if (!d) return 0;
    if (d->sock >= 0) {
        close(d->sock);
        d->sock = -1;
    }
    return 0;
}

static int tcp_destroy(esp_transport_handle_t t)
{
    tcp_close(t);
    free(esp_transport_get_context_data(t));
    return 0;
}

static int tcp_get_socket(esp_transport_handle_t t)
{
    tcp_transport_data_t *d = (tcp_transport_data_t *)esp_transport_get_context_data(t);
    return d ? d->sock : -1;
}

esp_transport_handle_t esp_transport_tcp_init(void)
{
    esp_transport_handle_t t = esp_transport_init();
    if (!t) return NULL;
    tcp_transport_data_t *d = calloc(1, sizeof(tcp_transport_data_t));
    if (!d) {
        esp_transport_destroy(t);
        return NULL;
    }
    d->sock = -1;
    esp_transport_set_context_data(t, d);
    esp_transport_set_func(t, tcp_connect, tcp_read, tcp_write, tcp_close, tcp_poll_read, tcp_poll_write, tcp_destroy);
    t->_get_socket = tcp_get_socket;
    return t;
}

void esp_transport_tcp_set_keep_alive(esp_transport_handle_t t, esp_transport_keep_alive_t *keep_alive_cfg)
{
    (void)t;
    (void)keep_alive_cfg;
}

void esp_transport_tcp_set_interface_name(esp_transport_handle_t t, struct ifreq *if_name)
{
    (void)t;
    (void)if_name;
}

int esp_transport_poll_connection_closed(esp_transport_handle_t t, int timeout_ms)
{
    int sock = esp_transport_get_socket(t);
    if (sock < 0) return -1;
    struct pollfd pfd = { .fd = sock, .events = POLLIN };
    int rc = poll(&pfd, 1, timeout_ms);
    if (rc == 0) return 0;
    if (rc < 0) return -1;
    char tmp;
    ssize_t r = recv(sock, &tmp, 1, MSG_PEEK);
    if (r == 0) return 1;
    return -1;
}
