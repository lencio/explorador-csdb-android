// Frontend libretro nativo mínimo para el núcleo vice_x64 arm64.
// LencioAsimov, con la ayuda de Muse.
//
// Sustituye al núcleo WASM en WebView (0.37): con 1541 real el WASM
// saturaba la CPU del móvil de pruebas móvil modesto (medido 2026-12-31: renderer
// 117-192% + app ~60%, carga multidisco ~2,5 min, caídas a ~42 fps).
// Aquí el núcleo oficial de libretro (vice_x64_libretro_android.so,
// arm64) corre nativo y este frontend hace solo lo imprescindible:
// vídeo a un buffer compartido con Java, audio a AudioTrack (su
// escritura bloqueante marca el ritmo de 50,12 fps), teclado/mando
// desde la UI y control de discos para multidisco. Durante la carga
// se puede correr sin freno (warp propio: frames sin presentar ni
// sonar) hasta que la demo suena, para cargar en segundos.
#include <jni.h>
#include <dlfcn.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <stdbool.h>
#include <math.h>
#include <stdarg.h>
#include <stdio.h>
#include <android/log.h>

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "ExploradorNativo", __VA_ARGS__)

// ---- Tipos libretro mínimos (de libretro.h, GPL) ----
struct retro_game_geometry { unsigned base_width, base_height, max_width, max_height; float aspect_ratio; };
struct retro_system_timing { double fps; double sample_rate; };
struct retro_system_av_info { struct retro_game_geometry geometry; struct retro_system_timing timing; };
struct retro_game_info { const char *path; const void *data; size_t size; const char *meta; };
struct retro_variable { const char *key; const char *value; };
struct retro_log_callback { void (*log)(int level, const char *fmt, ...); };
struct retro_disk_control_callback {
    bool (*set_eject_state)(bool ejected);
    bool (*get_eject_state)(void);
    unsigned (*get_image_index)(void);
    bool (*set_image_index)(unsigned index);
    unsigned (*get_num_images)(void);
    bool (*replace_image_index)(unsigned index, const struct retro_game_info *info);
    bool (*add_image_index)(void);
};
struct retro_disk_control_ext_callback {
    bool (*set_eject_state)(bool ejected);
    bool (*get_eject_state)(void);
    unsigned (*get_image_index)(void);
    bool (*set_image_index)(unsigned index);
    unsigned (*get_num_images)(void);
    bool (*replace_image_index)(unsigned index, const struct retro_game_info *info);
    bool (*add_image_index)(void);
    bool (*set_initial_image)(unsigned index, const char *path);
    bool (*get_image_path)(unsigned index, char *path, size_t len);
    bool (*get_image_label)(unsigned index, char *label, size_t len);
};
struct retro_core_option_value { const char *value; const char *label; };
struct retro_core_option_v2_definition {
    const char *key; const char *desc; const char *info;
    const char *desc_categorized; const char *info_categorized;
    const char *category_key;
    struct retro_core_option_value values[10];
    const char *default_value;
};
struct retro_core_option_definition {
    const char *key; const char *desc; const char *info;
    struct retro_core_option_value values[10];
    const char *default_value;
};
struct retro_core_options_v2 {
    void *categories;
    struct retro_core_option_v2_definition *definitions;
};
struct retro_led_interface {
    void (*set_led_state)(int led, int state);
};
struct retro_keyboard_callback {
    void (*callback)(bool down, unsigned keycode,
                     uint32_t character, uint16_t key_modifiers);
};
typedef bool (*retro_environment_t)(unsigned cmd, void *data);
typedef void (*retro_video_refresh_t)(const void *data, unsigned w, unsigned h, size_t pitch);
typedef void (*retro_audio_sample_t)(int16_t left, int16_t right);
typedef size_t (*retro_audio_sample_batch_t)(const int16_t *data, size_t frames);
typedef void (*retro_input_poll_t)(void);
typedef int16_t (*retro_input_state_t)(unsigned port, unsigned device, unsigned index, unsigned id);

#define RETRO_ENVIRONMENT_SET_ROTATION 1
#define RETRO_ENVIRONMENT_GET_OVERSCAN 2
#define RETRO_ENVIRONMENT_GET_CAN_DUPE 3
#define RETRO_ENVIRONMENT_SET_MESSAGE 6
#define RETRO_ENVIRONMENT_SHUTDOWN 7
#define RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL 8
#define RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY 9
#define RETRO_ENVIRONMENT_SET_PIXEL_FORMAT 10
#define RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS 11
#define RETRO_ENVIRONMENT_SET_KEYBOARD_CALLBACK 12
#define RETRO_ENVIRONMENT_SET_DISK_CONTROL_INTERFACE 13
#define RETRO_ENVIRONMENT_SET_HW_RENDER 14
#define RETRO_ENVIRONMENT_GET_VARIABLE 15
#define RETRO_ENVIRONMENT_SET_VARIABLES 16
#define RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE 17
#define RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME 18
#define RETRO_ENVIRONMENT_GET_LIBRETRO_PATH 19
#define RETRO_ENVIRONMENT_SET_FRAME_TIME_CALLBACK 21
#define RETRO_ENVIRONMENT_SET_AUDIO_CALLBACK 22
#define RETRO_ENVIRONMENT_GET_RUMBLE_INTERFACE 23
#define RETRO_ENVIRONMENT_GET_INPUT_DEVICE_CAPABILITIES 24
#define RETRO_ENVIRONMENT_GET_SENSOR_INTERFACE 25
#define RETRO_ENVIRONMENT_GET_CAMERA_INTERFACE 26
#define RETRO_ENVIRONMENT_GET_LOG_INTERFACE 27
#define RETRO_ENVIRONMENT_GET_PERF_INTERFACE 28
#define RETRO_ENVIRONMENT_GET_LOCATION_INTERFACE 29
#define RETRO_ENVIRONMENT_GET_CONTENT_DIRECTORY 30
#define RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY 31
#define RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO 32
#define RETRO_ENVIRONMENT_SET_PROC_ADDRESS_CALLBACK 33
#define RETRO_ENVIRONMENT_SET_SUBSYSTEM_INFO 34
#define RETRO_ENVIRONMENT_SET_CONTROLLER_INFO 35
#define RETRO_ENVIRONMENT_SET_MEMORY_MAPS 36
#define RETRO_ENVIRONMENT_SET_GEOMETRY 37
#define RETRO_ENVIRONMENT_GET_USERNAME 38
#define RETRO_ENVIRONMENT_GET_LANGUAGE 39
#define RETRO_ENVIRONMENT_GET_CURRENT_SOFTWARE_FRAMEBUFFER 40
#define RETRO_ENVIRONMENT_GET_HW_RENDER_INTERFACE 41
#define RETRO_ENVIRONMENT_SET_SUPPORT_ACHIEVEMENTS 42
#define RETRO_ENVIRONMENT_SET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE 43
#define RETRO_ENVIRONMENT_SET_SERIALIZATION_QUIRKS 44
#define RETRO_ENVIRONMENT_SET_HW_SHARED_CONTEXT 45
#define RETRO_ENVIRONMENT_GET_VFS_INTERFACE 45
#define RETRO_ENVIRONMENT_GET_LED_INTERFACE 46
#define RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE 47
#define RETRO_ENVIRONMENT_GET_MIDI_INTERFACE 48
#define RETRO_ENVIRONMENT_GET_FASTFORWARDING 49
#define RETRO_ENVIRONMENT_GET_TARGET_REFRESH_RATE 51
#define RETRO_ENVIRONMENT_GET_INPUT_BITMASKS 52
#define RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION 53
#define RETRO_ENVIRONMENT_SET_CORE_OPTIONS 54
#define RETRO_ENVIRONMENT_SET_CORE_OPTIONS_INTL 55
#define RETRO_ENVIRONMENT_SET_CORE_OPTIONS_DISPLAY 56
#define RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER 57
#define RETRO_ENVIRONMENT_GET_DISK_CONTROL_INTERFACE_VERSION 58
#define RETRO_ENVIRONMENT_SET_DISK_CONTROL_EXT_INTERFACE 59
#define RETRO_ENVIRONMENT_GET_MESSAGE_INTERFACE_VERSION 60
#define RETRO_ENVIRONMENT_SET_MESSAGE_EXT 61
#define RETRO_ENVIRONMENT_GET_INPUT_MAX_USERS 62
#define RETRO_ENVIRONMENT_SET_AUDIO_BUFFER_STATUS_CALLBACK 63
#define RETRO_ENVIRONMENT_SET_MINIMUM_AUDIO_LATENCY 64
#define RETRO_ENVIRONMENT_SET_FASTFORWARDING_OVERRIDE 65
#define RETRO_ENVIRONMENT_SET_CONTENT_INFO_OVERRIDE 66
#define RETRO_ENVIRONMENT_GET_GAME_INFO_EXT 67
#define RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2 68
#define RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2_INTL 69
#define RETRO_ENVIRONMENT_SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK 70
#define RETRO_ENVIRONMENT_SET_VARIABLE 71
#define RETRO_ENVIRONMENT_GET_THROTTLE_STATE 72
#define RETRO_ENVIRONMENT_GET_SAVESTATE_CONTEXT 73
#define RETRO_ENVIRONMENT_GET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE_SUPPORT 74
#define RETRO_ENVIRONMENT_GET_JIT_CAPABLE 75
#define RETRO_ENVIRONMENT_GET_MICROPHONE_INTERFACE 76
#define RETRO_ENVIRONMENT_SET_NETPACKET_INTERFACE 77
#define RETRO_ENVIRONMENT_GET_DEVICE_POWER 78
#define RETRO_ENVIRONMENT_SET_DISK_CONTROL_EXT_INTERFACE_2 79

#define RETRO_DEVICE_JOYPAD 1
#define RETRO_DEVICE_KEYBOARD 3

// ---- Estado global del frontend ----
static void *nucleo = NULL;
static struct retro_disk_control_ext_callback discos;
static bool hayDiscos = false;
static char dirSistema[512] = "";
static char dirGuardado[512] = "";
// Opciones del núcleo (clave=valor separadas por \n, desde Java).
static char opciones[8192] = "";
// Vídeo: buffer directo compartido con Java en RGB565, el
// formato nativo del núcleo: copiar filas sin convertir ahorra
// varios ms por frame para el ReSID (medido en el móvil de pruebas).
static uint16_t *videoBuf = NULL;
static int videoAncho = 0, videoAlto = 0;
static volatile int frameAncho = 0, frameAlto = 0;
static volatile long frames = 0;
// Audio: RMS reciente para detectar música (fin de carga en warp).
static volatile double audioRms = 0;
static volatile long audioFramesTotal = 0;
// Entrada: teclado por código retro (RETROK_*) y mando puerto 2.
static volatile uint8_t teclas[512];
static uint8_t teclasPrevias[512];
static volatile uint16_t mando = 0;
static void (*tecladoCb)(bool, unsigned, uint32_t, uint16_t) = NULL;
// Modo warp de carga: sin presentar audio (se descarta) ni freno.
static volatile int warp = 0;
// LED de actividad (0.45): GET_LED_INTERFACE es el cmd 46
// (con 47 el núcleo nunca pedía la interfaz y no había señal). el núcleo VICE avisa por la interfaz
// LED de libretro (GET_LED_INTERFACE) del estado del LED de la
// unidad; se guarda estado, transiciones y último cambio para
// que Java pinte el LED verde junto a Disco 1.
static volatile int ledEstado[8] = {0};
static volatile long ledTransiciones = 0;
static volatile long ledUltimoFrame = -1000000;
static void ledCallback(int led, int state) {
    if (led < 0 || led >= 8) return;
    if (ledEstado[led] != state) {
        ledEstado[led] = state;
        ledTransiciones++;
        // led 0 = encendido (siempre activo), led 1 = actividad
        // de la unidad: solo este marca el último cambio.
        if (led == 1) ledUltimoFrame = frames;
        if (ledTransiciones < 40 || ledTransiciones % 100 == 0)
            LOG("LED nucleo led=%d estado=%d frames=%ld trans=%ld",
                led, state, frames, ledTransiciones);
    }
}
static volatile int opcionesCambiadas = 0;
static unsigned formatoPixel = 2; // el núcleo pide RGB565
// Java: AudioTrack.write bloqueante marca el ritmo.
static JavaVM *jvm = NULL;
static jobject objActividad = NULL;
static jmethodID metEscribirAudio = NULL;
// Buffer directo compartido con Java para el audio: sin asignar
// un array Java por frame (eso metía GC periódico en el bucle).
static int16_t *audioBuf = NULL;
static int audioBufFrames = 0;

static void logNucleo(int nivel, const char *fmt, ...) {
    char buf[1024];
    va_list ap; va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    __android_log_print(ANDROID_LOG_INFO, "ViceNativo", "%s", buf);
}

// Valores por defecto declarados por el núcleo (SET_CORE_OPTIONS_V2).
static struct { char clave[64]; char valor[256]; } defectos[256];
static int nCacheDef = 0;

// Busca una opción en la tabla clave=valor.
static struct { char clave[64]; char valor[256]; } cacheOpciones[256];
static int nCache = 0;
static const char *buscarOpcion(const char *clave) {
    // Cada clave con su propio buffer: el núcleo guarda el puntero
    // devuelto y lo relee después; con un buffer compartido todas
    // las opciones acababan valiendo la última (medido: paleta
    // "disabled" y pantalla negra en el móvil de pruebas).
    struct { char clave[64]; char valor[256]; } *cache = cacheOpciones;
    for (int i = 0; i < nCache; i++)
        if (strcmp(cache[i].clave, clave) == 0) return cache[i].valor;
    char *valor = nCache < 256 ? cache[nCache].valor : NULL;
    if (!valor) return NULL;
    strncpy(cache[nCache].clave, clave, 63);
    valor[0] = 0;
    nCache++;
    size_t n = strlen(clave);
    const char *p = opciones;
    while (*p) {
        const char *fin = strchr(p, '\n');
        if (!fin) fin = p + strlen(p);
        if ((size_t)(fin - p) > n && strncmp(p, clave, n) == 0 && p[n] == '=') {
            size_t m = fin - p - n - 1;
            if (m >= 256) m = 255;
            memcpy(valor, p + n + 1, m); valor[m] = 0;
            return valor;
        }
        p = *fin ? fin + 1 : fin;
    }
    // Sin valor nuestro: el defecto del núcleo (si no, gamma y
    // demás ajustes de color quedaban a 0 y todo salía negro).
    for (int i = 0; i < nCacheDef; i++)
        if (strcmp(defectos[i].clave, clave) == 0) {
            strncpy(valor, defectos[i].valor, 255);
            return valor;
        }
    return NULL;
}

static bool entorno(unsigned cmd, void *data) {
    cmd &= ~0x10000u; // RETRO_ENVIRONMENT_EXPERIMENTAL
    switch (cmd) {
    case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY:
        *(const char **)data = dirSistema; return true;
    case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY:
    case RETRO_ENVIRONMENT_GET_CONTENT_DIRECTORY:
        *(const char **)data = dirGuardado; return true;
    case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
        unsigned fmt = *(unsigned *)data;
        LOG("pixel format pedido=%u (2=RGB565)", fmt);
        formatoPixel = fmt;
        return fmt == 1 || fmt == 2;
    }
    case RETRO_ENVIRONMENT_GET_VARIABLE: {
        struct retro_variable *v = data;
        if (warp && strcmp(v->key, "vice_sid_engine") == 0) {
            v->value = "FastSID"; return true;
        }
        if (warp && strcmp(v->key, "vice_resid_sampling") == 0) {
            v->value = "fast"; return true;
        }
        const char *valor = buscarOpcion(v->key);
        if (valor) { v->value = valor; return true; }
        return false;
    }
    case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE:
        *(bool *)data = opcionesCambiadas != 0;
        opcionesCambiadas = 0;
        return true;
    case RETRO_ENVIRONMENT_GET_LOG_INTERFACE:
        ((struct retro_log_callback *)data)->log = logNucleo; return true;
    case RETRO_ENVIRONMENT_SET_DISK_CONTROL_INTERFACE: {
        struct retro_disk_control_callback *d = data;
        memset(&discos, 0, sizeof(discos));
        discos.set_eject_state = d->set_eject_state;
        discos.get_eject_state = d->get_eject_state;
        discos.get_image_index = d->get_image_index;
        discos.set_image_index = d->set_image_index;
        discos.get_num_images = d->get_num_images;
        discos.replace_image_index = d->replace_image_index;
        discos.add_image_index = d->add_image_index;
        hayDiscos = true; return true;
    }
    case RETRO_ENVIRONMENT_SET_DISK_CONTROL_EXT_INTERFACE:
        memcpy(&discos, data, sizeof(discos));
        hayDiscos = true; return true;
    case RETRO_ENVIRONMENT_GET_DISK_CONTROL_INTERFACE_VERSION:
        *(unsigned *)data = 1; return true;
    case RETRO_ENVIRONMENT_GET_CORE_OPTIONS_VERSION:
        *(unsigned *)data = 2; return true;
    case RETRO_ENVIRONMENT_GET_INPUT_DEVICE_CAPABILITIES:
        *(uint64_t *)data = (1 << RETRO_DEVICE_JOYPAD) | (1 << RETRO_DEVICE_KEYBOARD);
        return true;
    case RETRO_ENVIRONMENT_GET_CAN_DUPE:
        *(bool *)data = true; return true;
    case RETRO_ENVIRONMENT_GET_AUDIO_VIDEO_ENABLE:
        *(int *)data = 1 | 2; return true; // vídeo+audio
    case RETRO_ENVIRONMENT_GET_LED_INTERFACE:
        ((struct retro_led_interface *)data)->set_led_state = ledCallback;
        LOG("interfaz LED entregada al nucleo");
        return true;
    case RETRO_ENVIRONMENT_GET_FASTFORWARDING:
        *(bool *)data = warp != 0; return true;
    case RETRO_ENVIRONMENT_GET_THROTTLE_STATE: {
        // struct { enum mode; float rate; } — modo 0=ninguno,1=FF
        struct { unsigned mode; float rate; } *t = data;
        t->mode = warp ? 1 : 0; t->rate = warp ? 0.0f : 50.12f;
        return true;
    }
    case RETRO_ENVIRONMENT_GET_LANGUAGE:
        *(unsigned *)data = 0; return true;
    case RETRO_ENVIRONMENT_SET_GEOMETRY:
    case RETRO_ENVIRONMENT_SET_SYSTEM_AV_INFO: {
        struct retro_game_geometry *g = cmd == RETRO_ENVIRONMENT_SET_GEOMETRY
            ? (struct retro_game_geometry *)data
            : &((struct retro_system_av_info *)data)->geometry;
        LOG("geometria %ux%u max %ux%u aspecto %.3f", g->base_width,
            g->base_height, g->max_width, g->max_height, g->aspect_ratio);
        return true;
    }
    case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2: {
        struct retro_core_options_v2 *o = data;
        int n = 0;
        for (struct retro_core_option_v2_definition *d = o->definitions;
             d && d->key; d++) {
            if (d->default_value && nCacheDef < 256) {
                strncpy(defectos[nCacheDef].clave, d->key, 63);
                strncpy(defectos[nCacheDef].valor, d->default_value, 255);
                nCacheDef++; n++;
            }
        }
        LOG("opciones del nucleo: %d con defecto", n);
        for (struct retro_core_option_v2_definition *d = o->definitions;
             d && d->key; d++) {
            if (strstr(d->key, "sid") || strstr(d->key, "resid")
                    || strstr(d->key, "warp")
                    || strstr(d->key, "sound_sample")
                    || strstr(d->key, "autoload")
                    || strstr(d->key, "statusbar")) {
                char vals[512] = "";
                for (int i = 0; i < 10 && d->values[i].value; i++) {
                    strncat(vals, d->values[i].value, sizeof(vals) - 2);
                    strncat(vals, "|", sizeof(vals) - 2);
                }
                LOG("opcion %s defecto=%s valores=%s", d->key,
                    d->default_value ? d->default_value : "?", vals);
            }
        }
        return true;
    }
    case RETRO_ENVIRONMENT_SET_CORE_OPTIONS: {
        struct retro_core_option_definition *d = data;
        int n = 0;
        for (; d && d->key; d++) {
            if (d->default_value && nCacheDef < 256) {
                strncpy(defectos[nCacheDef].clave, d->key, 63);
                strncpy(defectos[nCacheDef].valor, d->default_value, 255);
                nCacheDef++; n++;
            }
        }
        LOG("opciones del nucleo v1: %d con defecto", n);
        return true;
    }
    case RETRO_ENVIRONMENT_SET_VARIABLES: {
        // Formato antiguo: value = "descripción; defecto|opción|…".
        struct retro_variable *v = data;
        int n = 0;
        for (; v && v->key; v++) {
            const char *p = v->value ? strchr(v->value, ';') : NULL;
            if (!p) continue;
            p++;
            while (*p == ' ') p++;
            const char *fin = strchr(p, '|');
            if (!fin) fin = p + strlen(p);
            if (nCacheDef < 256 && fin > p) {
                strncpy(defectos[nCacheDef].clave, v->key, 63);
                size_t m = fin - p;
                if (m > 255) m = 255;
                memcpy(defectos[nCacheDef].valor, p, m);
                defectos[nCacheDef].valor[m] = 0;
                nCacheDef++; n++;
            }
        }
        LOG("opciones del nucleo (variables): %d con defecto", n);
        for (v = data; v && v->key; v++) {
            if (strstr(v->key, "sid") || strstr(v->key, "resid")
                    || strstr(v->key, "warp")
                    || strstr(v->key, "sound_sample")
                    || strstr(v->key, "autoload")
                    || strstr(v->key, "drive_true")
                    || strstr(v->key, "statusbar"))
                LOG("opcion %s = %s", v->key,
                    v->value ? v->value : "?");
        }
        return true;
    }
    case RETRO_ENVIRONMENT_SET_KEYBOARD_CALLBACK:
        // Solo este comando trae el callback de teclado. Antes
        // varios comandos caían aquí por fallthrough y lo
        // sobrescribían con datos ajenos: al pulsar una tecla se
        // llamaba a un puntero basura y el proceso moría con
        // SIGBUS (medido en el móvil de pruebas con STOP+RESTORE, 0.40).
        tecladoCb = data
            ? ((struct retro_keyboard_callback *)data)->callback
            : NULL;
        LOG("callback de teclado registrado: %p", (void *)tecladoCb);
        return true;
    case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
    case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_INTL:
    case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_V2_INTL:
    case RETRO_ENVIRONMENT_SET_INPUT_DESCRIPTORS:
    case RETRO_ENVIRONMENT_SET_CONTROLLER_INFO:
    case RETRO_ENVIRONMENT_SET_SERIALIZATION_QUIRKS:
    case RETRO_ENVIRONMENT_SET_PERFORMANCE_LEVEL:
    case RETRO_ENVIRONMENT_SET_ROTATION:
    case RETRO_ENVIRONMENT_SET_MESSAGE:
    case RETRO_ENVIRONMENT_SET_MESSAGE_EXT:
        return true;
    case RETRO_ENVIRONMENT_SET_FRAME_TIME_CALLBACK:
    case RETRO_ENVIRONMENT_SET_AUDIO_CALLBACK:
    case RETRO_ENVIRONMENT_SET_AUDIO_BUFFER_STATUS_CALLBACK:
    case RETRO_ENVIRONMENT_SET_MINIMUM_AUDIO_LATENCY:
    case RETRO_ENVIRONMENT_SET_FASTFORWARDING_OVERRIDE:
    case RETRO_ENVIRONMENT_SET_CONTENT_INFO_OVERRIDE:
    case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_DISPLAY:
    case RETRO_ENVIRONMENT_SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK:
    case RETRO_ENVIRONMENT_SET_VARIABLE:
    case RETRO_ENVIRONMENT_SET_SUBSYSTEM_INFO:
        return true;
    default:
        LOG("entorno cmd=%u no soportado", cmd);
        return false;
    }
}

static void video(const void *data, unsigned w, unsigned h, size_t pitch) {
    frames++;
    if (!data || !videoBuf) return;
    // En warp solo se copia 1 de cada 25 frames.
    if (warp && frames % 25 != 0) return;
    if ((int)w > videoAncho) w = videoAncho;
    if ((int)h > videoAlto) h = videoAlto;
    const uint8_t *src = data;
    if (formatoPixel == 2) {
        for (unsigned y = 0; y < h; y++)
            memcpy(videoBuf + (size_t)y * videoAncho,
                   src + y * pitch, w * 2);
    } else {
        // XRGB8888 -> RGB565 por si el núcleo cambiara de formato.
        for (unsigned y = 0; y < h; y++) {
            const uint32_t *fila = (const uint32_t *)(src + y * pitch);
            uint16_t *dest = videoBuf + (size_t)y * videoAncho;
            for (unsigned x = 0; x < w; x++) {
                uint32_t p = fila[x];
                dest[x] = (uint16_t)(((p >> 8) & 0xF800)
                        | ((p >> 5) & 0x07E0) | ((p >> 3) & 0x001F));
            }
        }
    }
    frameAncho = w; frameAlto = h;
}

static size_t audioLote(const int16_t *data, size_t nFrames) {
    audioFramesTotal += nFrames;
    // RMS para detectar música y salir del warp de carga.
    double suma = 0;
    for (size_t i = 0; i < nFrames * 2; i += 16) {
        double s = data[i] / 32768.0;
        suma += s * s;
    }
    double rms = sqrt(suma / (nFrames / 8 + 1));
    audioRms = audioRms * 0.7 + rms * 0.3;
    if (warp) return nFrames; // en warp se descarta: sin freno
    // Escritura bloqueante en AudioTrack: marca el ritmo real.
    JNIEnv *env = NULL;
    if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK)
        (*jvm)->AttachCurrentThread(jvm, &env, NULL);
    if (env && objActividad && metEscribirAudio && audioBuf
            && (int)nFrames <= audioBufFrames) {
        memcpy(audioBuf, data, nFrames * 2 * sizeof(int16_t));
        (*env)->CallVoidMethod(env, objActividad, metEscribirAudio,
                               (jint)nFrames);
        if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    }
    return nFrames;
}
static void audioMuestra(int16_t l, int16_t r) {
    int16_t par[2] = {l, r};
    audioLote(par, 1);
}
static void sondearEntrada(void) {}
static int16_t estadoEntrada(unsigned port, unsigned device,
                             unsigned index, unsigned id) {
    if (device == RETRO_DEVICE_KEYBOARD)
        return id < 512 ? teclas[id] : 0;
    if (device == RETRO_DEVICE_JOYPAD && port == 1)
        return (mando >> id) & 1;
    return 0;
}

// ---- Puntos de entrada del núcleo (resueltos con dlsym) ----
typedef void (*fn_void)(void);
typedef bool (*fn_load)(const struct retro_game_info *);
static fn_void p_init, p_deinit, p_run, p_reset;
static fn_load p_load;
static void (*p_set_env)(retro_environment_t);
static void (*p_set_video)(retro_video_refresh_t);
static void (*p_set_audio)(retro_audio_sample_t);
static void (*p_set_audio_batch)(retro_audio_sample_batch_t);
static void (*p_set_poll)(retro_input_poll_t);
static void (*p_set_state)(retro_input_state_t);
static void (*p_set_port)(unsigned, unsigned);
static void (*p_get_av)(struct retro_system_av_info *);
static size_t (*p_serialize_size)(void);
static bool (*p_serialize)(void *, size_t);
static bool (*p_unserialize)(const void *, size_t);

#define SIMBOLO(nombre) do { \
    *(void **)&p_##nombre = dlsym(nucleo, "retro_" #nombre); \
    if (!p_##nombre) { LOG("falta retro_" #nombre); return JNI_FALSE; } \
} while (0)

// Carga el núcleo y la demo. Devuelve true si la demo arrancó.
JNIEXPORT jboolean JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoIniciar(
        JNIEnv *env, jobject thiz, jstring rutaNucleo, jstring rutaDemo,
        jstring dirSis, jstring dirGua, jstring opcionesJava,
        jobject bufferVideo, jint anchoBuf, jint altoBuf,
        jobject bufferAudio) {
    (*env)->GetJavaVM(env, &jvm);
    if (objActividad) (*env)->DeleteGlobalRef(env, objActividad);
    objActividad = (*env)->NewGlobalRef(env, thiz);
    jclass clase = (*env)->GetObjectClass(env, thiz);
    metEscribirAudio = (*env)->GetMethodID(env, clase, "escribirAudio", "(I)V");
    audioBuf = (*env)->GetDirectBufferAddress(env, bufferAudio);
    audioBufFrames = (int)((*env)->GetDirectBufferCapacity(env, bufferAudio)
                           / (2 * sizeof(int16_t)));

    const char *s;
    s = (*env)->GetStringUTFChars(env, dirSis, NULL);
    strncpy(dirSistema, s, sizeof(dirSistema) - 1);
    (*env)->ReleaseStringUTFChars(env, dirSis, s);
    s = (*env)->GetStringUTFChars(env, dirGua, NULL);
    strncpy(dirGuardado, s, sizeof(dirGuardado) - 1);
    (*env)->ReleaseStringUTFChars(env, dirGua, s);
    s = (*env)->GetStringUTFChars(env, opcionesJava, NULL);
    strncpy(opciones, s, sizeof(opciones) - 1);
    (*env)->ReleaseStringUTFChars(env, opcionesJava, s);

    videoBuf = (*env)->GetDirectBufferAddress(env, bufferVideo);
    videoAncho = anchoBuf; videoAlto = altoBuf;
    frames = 0; audioRms = 0; warp = 0;
    memset((void*)ledEstado, 0, sizeof(ledEstado));
    ledTransiciones = 0; ledUltimoFrame = -1000000;
    // Opciones nuevas en cada lanzamiento: sin limpiar, la caché
    // devolvía los valores de la demo anterior en este proceso.
    nCache = 0; nCacheDef = 0; hayDiscos = false; tecladoCb = NULL;
    memset((void *)teclas, 0, sizeof(teclas));
    memset(teclasPrevias, 0, sizeof(teclasPrevias));
    mando = 0;

    s = (*env)->GetStringUTFChars(env, rutaNucleo, NULL);
    nucleo = dlopen(s, RTLD_NOW | RTLD_LOCAL);
    if (!nucleo) LOG("dlopen fallo: %s", dlerror());
    (*env)->ReleaseStringUTFChars(env, rutaNucleo, s);
    if (!nucleo) return JNI_FALSE;

    // Resolver símbolos con nombres cortos vía macro auxiliar.
    struct { const char *nombre; void **destino; } tabla[] = {
        {"retro_init", (void **)&p_init},
        {"retro_deinit", (void **)&p_deinit},
        {"retro_run", (void **)&p_run},
        {"retro_reset", (void **)&p_reset},
        {"retro_load_game", (void **)&p_load},
        {"retro_set_environment", (void **)&p_set_env},
        {"retro_set_video_refresh", (void **)&p_set_video},
        {"retro_set_audio_sample", (void **)&p_set_audio},
        {"retro_set_audio_sample_batch", (void **)&p_set_audio_batch},
        {"retro_set_input_poll", (void **)&p_set_poll},
        {"retro_set_input_state", (void **)&p_set_state},
        {"retro_set_controller_port_device", (void **)&p_set_port},
        {"retro_get_system_av_info", (void **)&p_get_av},
        {"retro_serialize_size", (void **)&p_serialize_size},
        {"retro_serialize", (void **)&p_serialize},
        {"retro_unserialize", (void **)&p_unserialize},
    };
    for (size_t i = 0; i < sizeof(tabla) / sizeof(tabla[0]); i++) {
        *tabla[i].destino = dlsym(nucleo, tabla[i].nombre);
        if (!*tabla[i].destino) { LOG("falta %s", tabla[i].nombre); return JNI_FALSE; }
    }

    p_set_env(entorno);
    p_init();
    p_set_video(video);
    p_set_audio(audioMuestra);
    p_set_audio_batch(audioLote);
    p_set_poll(sondearEntrada);
    p_set_state(estadoEntrada);
    p_set_port(0, RETRO_DEVICE_KEYBOARD);
    p_set_port(1, RETRO_DEVICE_JOYPAD);

    s = (*env)->GetStringUTFChars(env, rutaDemo, NULL);
    struct retro_game_info info = {s, NULL, 0, NULL};
    bool ok = p_load(&info);
    LOG("retro_load_game(%s) = %d", s, ok);
    (*env)->ReleaseStringUTFChars(env, rutaDemo, s);
    if (!ok) return JNI_FALSE;

    struct retro_system_av_info av;
    p_get_av(&av);
    LOG("AV: %ux%u aspecto %.3f fps %.2f audio %.0f Hz",
        av.geometry.base_width, av.geometry.base_height,
        av.geometry.aspect_ratio, av.timing.fps, av.timing.sample_rate);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoFrame(
        JNIEnv *env, jobject thiz) {
    // Teclado por callback desde este hilo: cambios desde el
    // último frame (el núcleo VICE no sondea el teclado).
    if (tecladoCb) {
        for (int i = 0; i < 512; i++) {
            if (teclas[i] != teclasPrevias[i]) {
                teclasPrevias[i] = teclas[i];
                LOG("tecla retro=%d %s", i,
                    teclas[i] ? "abajo" : "arriba");
                tecladoCb(teclas[i], i, i < 128 ? i : 0, 0);
            }
        }
    }
    if (p_run) p_run();
}

JNIEXPORT void JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoWarp(
        JNIEnv *env, jobject thiz, jboolean activo) {
    if (warp != activo) opcionesCambiadas = 1;
    warp = activo;
}

JNIEXPORT jlong JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoFrames(
        JNIEnv *env, jobject thiz) { return frames; }

JNIEXPORT jlong JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoAudioFrames(
        JNIEnv *env, jobject thiz) { return audioFramesTotal; }

JNIEXPORT jdouble JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoRms(
        JNIEnv *env, jobject thiz) { return audioRms; }

// Fracción de píxeles no negros del último frame convertido:
// sirve para salir del warp cuando la demo ya se ve (el audio va
// silenciado en carga con disk_mute y no vale como detector).
JNIEXPORT jdouble JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoBrillo(
        JNIEnv *env, jobject thiz) {
    if (!videoBuf || frameAncho == 0) return 0;
    long noNegros = 0, total = 0;
    for (int y = 0; y < frameAlto; y += 4)
        for (int x = 0; x < frameAncho; x += 4) {
            total++;
            if (videoBuf[y * videoAncho + x] > 0x0841)
                noNegros++;
        }
    return total ? (double)noNegros / total : 0;
}

JNIEXPORT jlong JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoHashFrame(
        JNIEnv *env, jobject thiz) {
    if (!videoBuf || frameAncho == 0) return 0;
    uint64_t h = 1469598103934665603ULL;
    for (int y = 0; y < frameAlto; y += 2)
        for (int x = 0; x < frameAncho; x += 2) {
            h ^= videoBuf[y * videoAncho + x];
            h *= 1099511628211ULL;
        }
    return (jlong)h;
}

// Tamaño empaquetado en un long: sin asignar un int[] por frame.
JNIEXPORT jlong JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoTamanoFrame(
        JNIEnv *env, jobject thiz) {
    return ((jlong)frameAncho << 32) | (unsigned int)frameAlto;
}

JNIEXPORT void JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoTecla(
        JNIEnv *env, jobject thiz, jint codigoRetro, jboolean pulsada) {
    // Solo se anota: el callback del núcleo se llama desde el
    // hilo del emulador en nativoFrame (llamarlo desde la UI
    // crasheó con SIGBUS en el móvil de pruebas al teclear).
    if (codigoRetro >= 0 && codigoRetro < 512) teclas[codigoRetro] = pulsada;
}
JNIEXPORT void JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoMando(
        JNIEnv *env, jobject thiz, jint mascara) { mando = mascara; }

JNIEXPORT jint JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoNumDiscos(
        JNIEnv *env, jobject thiz) {
    return hayDiscos && discos.get_num_images ? discos.get_num_images() : 0;
}
JNIEXPORT jint JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoDiscoActual(
        JNIEnv *env, jobject thiz) {
    return hayDiscos && discos.get_image_index ? discos.get_image_index() : 0;
}
// Cambio de disco en caliente: expulsar, elegir, insertar.
JNIEXPORT jboolean JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoCambiarDisco(
        JNIEnv *env, jobject thiz, jint indice) {
    if (!hayDiscos) return JNI_FALSE;
    bool ok = discos.set_eject_state(true);
    ok = discos.set_image_index(indice) && ok;
    ok = discos.set_eject_state(false) && ok;
    LOG("cambiar disco %d -> %d (actual %u)", indice, ok,
        discos.get_image_index());
    return ok;
}

JNIEXPORT jbyteArray JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoGuardarEstado(
        JNIEnv *env, jobject thiz) {
    if (!p_serialize_size) return NULL;
    size_t n = p_serialize_size();
    void *buf = malloc(n);
    if (!buf || !p_serialize(buf, n)) { free(buf); return NULL; }
    jbyteArray r = (*env)->NewByteArray(env, n);
    (*env)->SetByteArrayRegion(env, r, 0, n, buf);
    free(buf);
    return r;
}
JNIEXPORT jboolean JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoCargarEstado(
        JNIEnv *env, jobject thiz, jbyteArray estado) {
    if (!p_unserialize || !estado) return JNI_FALSE;
    jsize n = (*env)->GetArrayLength(env, estado);
    void *buf = malloc(n);
    (*env)->GetByteArrayRegion(env, estado, 0, n, buf);
    bool ok = p_unserialize(buf, n);
    free(buf);
    return ok;
}

JNIEXPORT void JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoCerrar(
        JNIEnv *env, jobject thiz) {
    if (p_deinit) p_deinit();
    if (nucleo) { dlclose(nucleo); nucleo = NULL; }
    hayDiscos = false;
}

// Estado LED empaquetado para Java: bits 0-7 estado de cada LED,
// bits 8-31 transiciones (tope), para diagnóstico y pintado.
JNIEXPORT jlong JNICALL
Java_es_lencioasimov_exploradorcsdb_EmuActivity_nativoLed(
        JNIEnv *env, jobject thiz) {
    long bits = 0;
    for (int i = 0; i < 8; i++) if (ledEstado[i]) bits |= (1L << i);
    long trans = ledTransiciones > 0xFFFFFF ? 0xFFFFFF : ledTransiciones;
    return (jlong)bits | ((jlong)trans << 8) | ((jlong)(frames - ledUltimoFrame) << 32);
}
