/*
 * JNI bridge embedding the upstream RRG/Iceman Proxmark3 client library
 * (libpm3rrg_rdv4_static) inside Proxmark Pocket.
 *
 * Licensed under GNU GPLv3 or later (see LICENSE).
 */
#include <jni.h>
#include <android/log.h>

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "cmdmain.h"
#include "cmdparser.h"
#include "commonutil.h"
#include "comms.h"
#include "flash.h"
#include "pm3.h"
#include "pm3line_vocabulary.h"
#include "preferences.h"
#include "proxmark3.h"
#include "ui.h"
#include "usart_defs.h"
#include "util.h"
#include "util_posix.h"

#define LOG_TAG "SlopProxPM3"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static JavaVM *g_jvm = NULL;
static pthread_mutex_t g_api_lock = PTHREAD_MUTEX_INITIALIZER;
static bool g_initialized = false;
static bool g_opened = false;
static bool g_offline = false;
static int g_stdin_write_fd = -1;
static atomic_bool g_cancel_requested = false;
static char g_last_error[512] = {0};

static void set_error(const char *fmt, ...) {
    va_list args;
    va_start(args, fmt);
    vsnprintf(g_last_error, sizeof(g_last_error), fmt, args);
    va_end(args);
}

static void clear_error(void) {
    g_last_error[0] = '\0';
}

static bool pm3_cancel_hook(void) {
    return atomic_load(&g_cancel_requested);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    g_jvm = vm;
    return JNI_VERSION_1_6;
}

static void ensure_stdin_pipe(void) {
    if (g_stdin_write_fd >= 0) {
        return;
    }
    if (fileno(stdin) < 0) {
        (void)freopen("/dev/null", "r", stdin);
    }
    int fds[2];
    if (pipe(fds) != 0) {
        LOGE("Failed to create stdin pipe: %s", strerror(errno));
        return;
    }
    // Make read end non-blocking so kbd_enter_pressed() never hangs.
    int flags = fcntl(fds[0], F_GETFL, 0);
    if (flags >= 0) {
        (void)fcntl(fds[0], F_SETFL, flags | O_NONBLOCK);
    }
    dup2(fds[0], STDIN_FILENO);
    close(fds[0]);
    g_stdin_write_fd = fds[1];
}

static void drain_stdin_pipe(void) {
    char discard[128];
    while (read(STDIN_FILENO, discard, sizeof(discard)) > 0) {
        // discard stale keypresses
    }
    clearerr(stdin);
}

typedef struct {
    int read_fd;
    jobject listener_global;
    jmethodID on_bytes_method;
} stream_reader_t;

static void *stream_reader_thread(void *arg) {
    stream_reader_t *reader = (stream_reader_t *)arg;
    JNIEnv *env = NULL;
    bool attached = false;

    if (g_jvm != NULL && reader->listener_global != NULL && reader->on_bytes_method != NULL) {
        jint rc = (*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6);
        if (rc == JNI_EDETACHED) {
            if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) == JNI_OK) {
                attached = true;
            } else {
                env = NULL;
            }
        }
    }

    unsigned char buf[4096];
    for (;;) {
        ssize_t n = read(reader->read_fd, buf, sizeof(buf));
        if (n <= 0) {
            if (n < 0 && errno == EINTR) {
                continue;
            }
            break;
        }
        if (env != NULL && reader->listener_global != NULL && reader->on_bytes_method != NULL) {
            jbyteArray arr = (*env)->NewByteArray(env, (jsize)n);
            if (arr != NULL) {
                (*env)->SetByteArrayRegion(env, arr, 0, (jsize)n, (const jbyte *)buf);
                (*env)->CallVoidMethod(env, reader->listener_global, reader->on_bytes_method, arr, (jint)n);
                if ((*env)->ExceptionCheck(env)) {
                    (*env)->ExceptionClear(env);
                }
                (*env)->DeleteLocalRef(env, arr);
            }
        }
    }

    if (attached && g_jvm != NULL) {
        (*g_jvm)->DetachCurrentThread(g_jvm);
    }
    return NULL;
}

static int save_fd_or_null(int target_fd, FILE *stream) {
    if (fileno(stream) < 0) {
        (void)freopen("/dev/null", "w", stream);
    }
    int saved = dup(target_fd);
    if (saved >= 0) {
        return saved;
    }
    int null_fd = open("/dev/null", O_WRONLY);
    if (null_fd < 0) {
        return -1;
    }
    if (null_fd == target_fd) {
        int moved = dup(null_fd);
        close(null_fd);
        if (moved < 0) return -1;
        null_fd = moved;
    }
    if (dup2(null_fd, target_fd) < 0) {
        close(null_fd);
        return -1;
    }
    return null_fd;
}

typedef struct {
    int pipe_read;
    int pipe_write;
    int saved_stdout;
    int saved_stderr;
    pthread_t thread;
    bool active;
    jobject listener_global;
} stdio_capture_t;

/* Reader thread owns and frees its stream_reader_t struct on exit. */
static void *stream_reader_thread_owned(void *arg) {
    void *res = stream_reader_thread(arg);
    free(arg);
    return res;
}

static bool begin_capture(JNIEnv *env, jobject listener, stdio_capture_t *cap) {
    memset(cap, 0, sizeof(*cap));
    cap->pipe_read = -1;
    cap->pipe_write = -1;
    cap->saved_stdout = -1;
    cap->saved_stderr = -1;

    int fds[2];
    if (pipe(fds) != 0) {
        set_error("Failed to create output pipe: %s", strerror(errno));
        return false;
    }

    jobject global_ref = NULL;
    jmethodID method_id = NULL;
    if (listener != NULL) {
        jclass cls = (*env)->GetObjectClass(env, listener);
        if (cls != NULL) {
            method_id = (*env)->GetMethodID(env, cls, "onOutputBytes", "([BI)V");
            (*env)->DeleteLocalRef(env, cls);
        }
        if (method_id != NULL) {
            global_ref = (*env)->NewGlobalRef(env, listener);
        }
    }

    stream_reader_t *reader = (stream_reader_t *)calloc(1, sizeof(stream_reader_t));
    if (reader == NULL) {
        close(fds[0]);
        close(fds[1]);
        if (global_ref != NULL) (*env)->DeleteGlobalRef(env, global_ref);
        set_error("Out of memory starting output stream");
        return false;
    }
    reader->read_fd = fds[0];
    reader->listener_global = global_ref;
    reader->on_bytes_method = method_id;

    fflush(stdout);
    fflush(stderr);
    int saved_out = save_fd_or_null(STDOUT_FILENO, stdout);
    int saved_err = save_fd_or_null(STDERR_FILENO, stderr);
    if (saved_out < 0 || dup2(fds[1], STDOUT_FILENO) < 0) {
        if (saved_out >= 0) close(saved_out);
        if (saved_err >= 0) close(saved_err);
        close(fds[0]);
        close(fds[1]);
        if (global_ref != NULL) (*env)->DeleteGlobalRef(env, global_ref);
        free(reader);
        set_error("Failed to redirect stdout");
        return false;
    }
    if (saved_err >= 0) {
        (void)dup2(fds[1], STDERR_FILENO);
    }
    setvbuf(stdout, NULL, _IONBF, 0);
    setvbuf(stderr, NULL, _IONBF, 0);

    if (pthread_create(&cap->thread, NULL, stream_reader_thread_owned, reader) != 0) {
        dup2(saved_out, STDOUT_FILENO);
        close(saved_out);
        if (saved_err >= 0) {
            dup2(saved_err, STDERR_FILENO);
            close(saved_err);
        }
        close(fds[0]);
        close(fds[1]);
        if (global_ref != NULL) (*env)->DeleteGlobalRef(env, global_ref);
        free(reader);
        set_error("Failed to create output reader thread");
        return false;
    }

    cap->pipe_read = fds[0];
    cap->pipe_write = fds[1];
    cap->saved_stdout = saved_out;
    cap->saved_stderr = saved_err;
    cap->listener_global = global_ref;
    cap->active = true;
    return true;
}

static void end_capture(JNIEnv *env, stdio_capture_t *cap) {
    if (!cap->active) {
        return;
    }
    fflush(stdout);
    fflush(stderr);
    if (cap->saved_stdout >= 0) {
        dup2(cap->saved_stdout, STDOUT_FILENO);
        close(cap->saved_stdout);
        cap->saved_stdout = -1;
    }
    if (cap->saved_stderr >= 0) {
        dup2(cap->saved_stderr, STDERR_FILENO);
        close(cap->saved_stderr);
        cap->saved_stderr = -1;
    }
    if (cap->pipe_write >= 0) {
        close(cap->pipe_write);
        cap->pipe_write = -1;
    }
    pthread_join(cap->thread, NULL);
    if (cap->pipe_read >= 0) {
        close(cap->pipe_read);
        cap->pipe_read = -1;
    }
    if (cap->listener_global != NULL) {
        (*env)->DeleteGlobalRef(env, cap->listener_global);
        cap->listener_global = NULL;
    }
    cap->active = false;
    fflush(stdout);
    fflush(stderr);
}

static void ensure_pm3_initialized_locked(void) {
    if (g_initialized) {
        return;
    }
    ensure_stdin_pipe();
    pm3_init();
    preferences_load();
    g_session.supports_colors = true;
    g_session.stdoutOnTTY = true;
    g_session.stdinOnTTY = false;
    g_session.emoji_mode = EMO_ALTTEXT;
    g_session.show_hints = true;
    SetFlushAfterWrite(true);
    kbd_set_hook(pm3_cancel_hook);
    g_initialized = true;
}

JNIEXPORT void JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeInit(
    JNIEnv *env, jobject thiz, jstring homeDir) {
    pthread_mutex_lock(&g_api_lock);
    clear_error();
    if (homeDir != NULL) {
        const char *c_home = (*env)->GetStringUTFChars(env, homeDir, NULL);
        if (c_home != NULL) {
            setenv("HOME", c_home, 1);
            // Work inside ~/.proxmark3 so relative file paths stay in private app storage.
            char pm3_dir[1024];
            snprintf(pm3_dir, sizeof(pm3_dir), "%s/.proxmark3", c_home);
            if (chdir(pm3_dir) != 0) {
                (void)chdir(c_home);
            }
            (*env)->ReleaseStringUTFChars(env, homeDir, c_home);
        }
    }
    ensure_pm3_initialized_locked();
    pm3line_vocabulary_build();
    pthread_mutex_unlock(&g_api_lock);
}

JNIEXPORT jint JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeOpen(
    JNIEnv *env, jobject thiz, jstring port, jobject listener) {
    pthread_mutex_lock(&g_api_lock);
    clear_error();
    atomic_store(&g_cancel_requested, false);
    ensure_pm3_initialized_locked();

    // Close any previous live session cleanly before opening a new one.
    if (g_opened && g_session.pm3_present && g_session.current_device != NULL) {
        clearCommandBuffer();
        SendCommandNG(CMD_QUIT_SESSION, NULL, 0);
        msleep(60);
        CloseProxmark(g_session.current_device);
    }
    g_session.pm3_present = false;
    g_opened = false;
    g_offline = false;

    const char *c_port = NULL;
    if (port != NULL) {
        c_port = (*env)->GetStringUTFChars(env, port, NULL);
    }

    if (c_port == NULL || c_port[0] == '\0') {
        if (c_port != NULL) {
            (*env)->ReleaseStringUTFChars(env, port, c_port);
        }
        if (g_session.current_device == NULL) {
            g_session.current_device = (pm3_device_t *)calloc(1, sizeof(pm3_device_t));
            if (g_session.current_device != NULL) {
                g_session.current_device->g_conn = &g_conn;
            }
        }
        g_offline = true;
        g_opened = true;
        pthread_mutex_unlock(&g_api_lock);
        return PM3_SUCCESS;
    }

    stdio_capture_t cap;
    bool capturing = begin_capture(env, listener, &cap);

    OpenProxmark(&g_session.current_device, c_port, false, 20, false, USART_BAUD_RATE);
    int status = PM3_SUCCESS;
    if (!g_session.pm3_present) {
        set_error("No Proxmark device responded on %s", c_port);
        g_session.current_device = NULL;
        status = PM3_ENOTTY;
    } else {
        status = TestProxmark(g_session.current_device);
        if (status != PM3_SUCCESS) {
            set_error("Handshake failed on %s (status %d)", c_port, status);
            CloseProxmark(g_session.current_device);
            g_session.pm3_present = false;
            g_session.current_device = NULL;
        }
    }

    if (capturing) {
        end_capture(env, &cap);
    }
    (*env)->ReleaseStringUTFChars(env, port, c_port);

    if (status == PM3_SUCCESS) {
        g_offline = false;
        g_opened = true;
        pm3line_vocabulary_build();
    }
    pthread_mutex_unlock(&g_api_lock);
    return status;
}

JNIEXPORT void JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeClose(
    JNIEnv *env, jobject thiz) {
    atomic_store(&g_cancel_requested, true);
    pthread_mutex_lock(&g_api_lock);
    clear_error();
    if (g_session.pm3_present && g_session.current_device != NULL) {
        clearCommandBuffer();
        SendCommandNG(CMD_QUIT_SESSION, NULL, 0);
        msleep(60);
        CloseProxmark(g_session.current_device);
        g_session.pm3_present = false;
    }
    g_session.current_device = NULL;
    free_grabber();
    g_opened = false;
    g_offline = false;
    atomic_store(&g_cancel_requested, false);
    pthread_mutex_unlock(&g_api_lock);
}

JNIEXPORT jboolean JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeIsConnected(
    JNIEnv *env, jobject thiz) {
    return (g_opened && !g_offline && g_session.pm3_present && !IsCommunicationThreadDead())
        ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeIsPm5(
    JNIEnv *env, jobject thiz) {
    return (g_opened && g_session.pm3_present && IfPm5()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeVersion(
    JNIEnv *env, jobject thiz) {
    const char *ver = g_version_information.gitversion;
#ifdef PM3_SUBMODULE_REV
    if (ver == NULL || ver[0] == '\0' || strstr(ver, "default version") != NULL) {
        return (*env)->NewStringUTF(env, "Iceman/" PM3_SUBMODULE_REV);
    }
#endif
    return (*env)->NewStringUTF(env, ver != NULL ? ver : "Iceman");
}

JNIEXPORT jstring JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeLastError(
    JNIEnv *env, jobject thiz) {
    return (*env)->NewStringUTF(env, g_last_error);
}

JNIEXPORT jint JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeExecuteStream(
    JNIEnv *env, jobject thiz, jstring command, jobject listener) {
    if (command == NULL) {
        return PM3_EINVARG;
    }
    pthread_mutex_lock(&g_api_lock);
    clear_error();
    ensure_pm3_initialized_locked();

    if (!g_opened) {
        if (g_session.current_device == NULL) {
            g_session.current_device = (pm3_device_t *)calloc(1, sizeof(pm3_device_t));
            if (g_session.current_device != NULL) {
                g_session.current_device->g_conn = &g_conn;
            }
        }
        g_opened = true;
        g_offline = true;
    }

    const char *c_cmd = (*env)->GetStringUTFChars(env, command, NULL);
    if (c_cmd == NULL) {
        pthread_mutex_unlock(&g_api_lock);
        return PM3_EMALLOC;
    }

    atomic_store(&g_cancel_requested, false);
    drain_stdin_pipe();

    // Ensure ANSI colors stay enabled for our terminal renderer.
    g_session.supports_colors = true;
    g_session.stdoutOnTTY = true;

    stdio_capture_t cap;
    bool capturing = begin_capture(env, listener, &cap);
    int status = pm3_console(g_session.current_device, c_cmd, false, false);
    if (capturing) {
        end_capture(env, &cap);
    }

    (*env)->ReleaseStringUTFChars(env, command, c_cmd);
    atomic_store(&g_cancel_requested, false);
    pthread_mutex_unlock(&g_api_lock);
    return status;
}

JNIEXPORT void JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeCancel(
    JNIEnv *env, jobject thiz) {
    atomic_store(&g_cancel_requested, true);
    if (g_stdin_write_fd >= 0) {
        const char nl = '\n';
        (void)write(g_stdin_write_fd, &nl, 1);
    }
}

JNIEXPORT jboolean JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeSendInput(
    JNIEnv *env, jobject thiz, jstring text) {
    if (text == NULL || g_stdin_write_fd < 0) {
        return JNI_FALSE;
    }
    const char *c_text = (*env)->GetStringUTFChars(env, text, NULL);
    if (c_text == NULL) {
        return JNI_FALSE;
    }
    size_t len = strlen(c_text);
    size_t off = 0;
    bool ok = true;
    while (off < len) {
        ssize_t n = write(g_stdin_write_fd, c_text + off, len - off);
        if (n <= 0) {
            ok = false;
            break;
        }
        off += (size_t)n;
    }
    (*env)->ReleaseStringUTFChars(env, text, c_text);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jobjectArray JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeVocabulary(
    JNIEnv *env, jobject thiz, jboolean onlyAvailable) {
    pthread_mutex_lock(&g_api_lock);
    ensure_pm3_initialized_locked();

    size_t total = 0;
    const vocabulary_t *vocab = pm3line_vocabulary_get(&total);

    size_t count = 0;
    for (size_t i = 0; i < total; i++) {
        if (!onlyAvailable || pm3line_vocabulary_is_available(&vocab[i])) {
            count++;
        }
    }

    jclass str_cls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray out = (*env)->NewObjectArray(env, (jsize)count, str_cls, NULL);
    if (out != NULL) {
        jsize idx = 0;
        for (size_t i = 0; i < total; i++) {
            if (!onlyAvailable || pm3line_vocabulary_is_available(&vocab[i])) {
                jstring s = (*env)->NewStringUTF(env, vocab[i].name != NULL ? vocab[i].name : "");
                (*env)->SetObjectArrayElement(env, out, idx++, s);
                (*env)->DeleteLocalRef(env, s);
            }
        }
    }
    (*env)->DeleteLocalRef(env, str_cls);
    pthread_mutex_unlock(&g_api_lock);
    return out;
}

JNIEXPORT jint JNICALL
Java_dev_proxmark_pocket_nativebridge_Pm3NativeBridge_nativeFlash(
    JNIEnv *env, jobject thiz, jstring port, jobjectArray imagePaths,
    jboolean unlockBootloader, jboolean force, jobject listener) {
    if (port == NULL || imagePaths == NULL) {
        return PM3_EINVARG;
    }
    jsize n = (*env)->GetArrayLength(env, imagePaths);
    if (n < 1 || n > FLASH_MAX_FILES) {
        return PM3_EINVARG;
    }

    pthread_mutex_lock(&g_api_lock);
    clear_error();
    ensure_pm3_initialized_locked();

    const char *c_port = (*env)->GetStringUTFChars(env, port, NULL);
    const char *c_paths[FLASH_MAX_FILES] = {0};
    jstring j_paths[FLASH_MAX_FILES] = {0};
    for (jsize i = 0; i < n; i++) {
        j_paths[i] = (jstring)(*env)->GetObjectArrayElement(env, imagePaths, i);
        c_paths[i] = (*env)->GetStringUTFChars(env, j_paths[i], NULL);
    }

    stdio_capture_t cap;
    bool capturing = begin_capture(env, listener, &cap);
    int status = pm3_flash(c_port, c_paths, (int)n, unlockBootloader == JNI_TRUE, force == JNI_TRUE);
    if (capturing) {
        end_capture(env, &cap);
    }

    for (jsize i = 0; i < n; i++) {
        (*env)->ReleaseStringUTFChars(env, j_paths[i], c_paths[i]);
        (*env)->DeleteLocalRef(env, j_paths[i]);
    }
    (*env)->ReleaseStringUTFChars(env, port, c_port);

    if (status != PM3_SUCCESS) {
        set_error("Flash failed (status %d)", status);
    }
    pthread_mutex_unlock(&g_api_lock);
    return status;
}
