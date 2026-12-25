#include <jni.h>
#include <android/log.h>
#include <aaudio/AAudio.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>
#include <time.h>
#include <climits>
#include <cstdint>
#include <cstdarg>
#include <cstring>
#include <cmath>
#include <string>
#include <unordered_map>
#include <mutex>

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "PS1HD", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "PS1HD", __VA_ARGS__)

// --- Minimalni Libretro ABI v1 definice ---
#define RETRO_DEVICE_JOYPAD 1
#define RETRO_DEVICE_ANALOG 2
#define RETRO_DEVICE_ID_JOYPAD_MASK 256

#define RETRO_ENVIRONMENT_GET_CAN_DUPE            3
#define RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY    9
#define RETRO_ENVIRONMENT_SET_PIXEL_FORMAT        10
#define RETRO_ENVIRONMENT_SET_HW_RENDER           14
#define RETRO_ENVIRONMENT_GET_VARIABLE            15
#define RETRO_ENVIRONMENT_SET_VARIABLES           16
#define RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE     17
#define RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME     18
#define RETRO_ENVIRONMENT_GET_LOG_INTERFACE       27
#define RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY      31
#define RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER 56

#define RETRO_HW_FRAME_BUFFER_VALID ((void*)-1)

enum retro_pixel_format {
    RETRO_PIXEL_FORMAT_0RGB1555 = 0,
    RETRO_PIXEL_FORMAT_XRGB8888 = 1,
    RETRO_PIXEL_FORMAT_RGB565   = 2,
    RETRO_PIXEL_FORMAT_UNKNOWN  = INT_MAX
};

enum retro_log_level {
    RETRO_LOG_DEBUG = 0, RETRO_LOG_INFO, RETRO_LOG_WARN, RETRO_LOG_ERROR, RETRO_LOG_DUMMY = INT_MAX
};

enum retro_hw_context_type {
    RETRO_HW_CONTEXT_NONE             = 0,
    RETRO_HW_CONTEXT_OPENGL           = 1,
    RETRO_HW_CONTEXT_OPENGLES2        = 2,
    RETRO_HW_CONTEXT_OPENGL_CORE      = 3,
    RETRO_HW_CONTEXT_OPENGLES3        = 4,
    RETRO_HW_CONTEXT_OPENGLES_VERSION = 5,
    RETRO_HW_CONTEXT_VULKAN           = 6,
    RETRO_HW_CONTEXT_DUMMY            = INT_MAX
};

struct retro_variable { const char *key; const char *value; };
struct retro_game_info { const char *path; const void *data; size_t size; const char *meta; };
struct retro_game_geometry { unsigned base_width, base_height, max_width, max_height; float aspect_ratio; };
struct retro_system_timing { double fps; double sample_rate; };
struct retro_system_av_info { struct retro_game_geometry geometry; struct retro_system_timing timing; };

typedef void (*retro_log_printf_t)(enum retro_log_level level, const char *fmt, ...);
struct retro_log_callback { retro_log_printf_t log; };

typedef void (*retro_hw_context_reset_t)(void);
typedef uintptr_t (*retro_hw_get_current_framebuffer_t)(void);
typedef void (*retro_proc_address_t)(void);
typedef retro_proc_address_t (*retro_hw_get_proc_address_t)(const char *sym);

struct retro_hw_render_callback {
    enum retro_hw_context_type context_type;
    retro_hw_context_reset_t context_reset;
    retro_hw_get_current_framebuffer_t get_current_framebuffer;
    retro_hw_get_proc_address_t get_proc_address;
    bool depth;
    bool stencil;
    bool bottom_left_origin;
    unsigned version_major;
    unsigned version_minor;
    bool cache_context;
    retro_hw_context_reset_t context_destroy;
    bool debug_context;
};

typedef bool (*retro_environment_t)(unsigned cmd, void *data);
typedef void (*retro_video_refresh_t)(const void *data, unsigned width, unsigned height, size_t pitch);
typedef void (*retro_audio_sample_t)(int16_t left, int16_t right);
typedef size_t (*retro_audio_sample_batch_t)(const int16_t *data, size_t frames);
typedef void (*retro_input_poll_t)(void);
typedef int16_t (*retro_input_state_t)(unsigned port, unsigned device, unsigned index, unsigned id);

// --- Globalni stav emulace ---
static void *g_core_handle = nullptr;
static bool g_game_loaded = false;
static bool g_hw_context_initialized = false;

static void (*p_retro_init)(void) = nullptr;
static void (*p_retro_deinit)(void) = nullptr;
static void (*p_retro_get_system_av_info)(struct retro_system_av_info *) = nullptr;
static void (*p_retro_set_controller_port_device)(unsigned, unsigned) = nullptr;
static bool (*p_retro_load_game)(const struct retro_game_info *) = nullptr;
static void (*p_retro_unload_game)(void) = nullptr;
static void (*p_retro_run)(void) = nullptr;

static std::string g_system_dir;
static std::string g_save_dir;
static std::unordered_map<std::string, std::string> g_variables;
static bool g_vars_dirty = false;
static bool g_widescreen = false;
static float g_core_aspect = 4.0f / 3.0f;

// Rucni kalibrace zobrazeni
static float g_offset_x = 0.0f;
static float g_offset_y = 0.0f;
static float g_zoom = 1.0f;

static enum retro_pixel_format g_pixel_format = RETRO_PIXEL_FORMAT_RGB565;
static bool g_use_hw_render = false;
static struct retro_hw_render_callback g_hw_render = {};

// OpenGL ES 3.0 objekty
static int g_screen_w = 1280, g_screen_h = 720;
static GLuint g_hw_fbo = 0, g_hw_tex = 0, g_hw_rbo = 0;
static unsigned g_fbo_w = 0, g_fbo_h = 0;
static GLuint g_sw_tex = 0;
static GLuint g_blit_prog = 0, g_blit_vao = 0, g_blit_vbo = 0;
static bool g_pipeline_ready = false;

static GLuint g_active_tex = 0;
static float g_uv_x = 1.0f, g_uv_y = 1.0f;
static int g_flip_y = 0, g_swap_rb = 0;

// Casovani a zvuk
static double g_target_fps = 59.94;
static int64_t g_last_ns = 0;
static double g_accum_sec = 0.0;
static AAudioStream *g_audio_stream = nullptr;

// Vstupy
static std::mutex g_input_mutex;
static int16_t g_buttons[16] = {0};
static int16_t g_analog[2][2] = {{0, 0}, {0, 0}};

static int64_t now_ns() {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

static void core_log(enum retro_log_level level, const char *fmt, ...) {
    va_list va;
    va_start(va, fmt);
    int prio = (level == RETRO_LOG_ERROR) ? ANDROID_LOG_ERROR : ANDROID_LOG_INFO;
    __android_log_vprint(prio, "SwanStation", fmt, va);
    va_end(va);
}

static uintptr_t hw_get_current_framebuffer() {
    return (uintptr_t)g_hw_fbo;
}

static retro_proc_address_t hw_get_proc_address(const char *sym) {
    return (retro_proc_address_t)eglGetProcAddress(sym);
}

static void ensure_hw_fbo(unsigned req_w, unsigned req_h) {
    if (req_w == 0 || req_h == 0) return;
    if (req_w > 4096) req_w = 4096;
    if (req_h > 4096) req_h = 4096;

    if (g_hw_fbo != 0 && req_w <= g_fbo_w && req_h <= g_fbo_h) return;
    unsigned new_w = (req_w > g_fbo_w) ? req_w : g_fbo_w;
    unsigned new_h = (req_h > g_fbo_h) ? req_h : g_fbo_h;

    if (!g_hw_fbo) glGenFramebuffers(1, &g_hw_fbo);
    if (!g_hw_tex) glGenTextures(1, &g_hw_tex);
    if (!g_hw_rbo) glGenRenderbuffers(1, &g_hw_rbo);

    GLint prev_fbo = 0, prev_tex = 0, prev_rbo = 0;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_fbo);
    glGetIntegerv(GL_TEXTURE_BINDING_2D, &prev_tex);
    glGetIntegerv(GL_RENDERBUFFER_BINDING, &prev_rbo);

    glBindTexture(GL_TEXTURE_2D, g_hw_tex);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, (GLsizei)new_w, (GLsizei)new_h, 0, GL_RGBA, GL_UNSIGNED_BYTE, nullptr);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

    glBindRenderbuffer(GL_RENDERBUFFER, g_hw_rbo);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8, (GLsizei)new_w, (GLsizei)new_h);

    glBindFramebuffer(GL_FRAMEBUFFER, g_hw_fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, g_hw_tex, 0);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_RENDERBUFFER, g_hw_rbo);

    GLenum status = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    if (status == GL_FRAMEBUFFER_COMPLETE) {
        g_fbo_w = new_w;
        g_fbo_h = new_h;
    } else {
        LOGE("HW FBO nekompletni: 0x%x", status);
    }

    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev_fbo);
    glBindTexture(GL_TEXTURE_2D, (GLuint)prev_tex);
    glBindRenderbuffer(GL_RENDERBUFFER, (GLuint)prev_rbo);
}

static void destroy_gl_objects() {
    if (g_hw_fbo) { glDeleteFramebuffers(1, &g_hw_fbo); g_hw_fbo = 0; }
    if (g_hw_tex) { glDeleteTextures(1, &g_hw_tex); g_hw_tex = 0; }
    if (g_hw_rbo) { glDeleteRenderbuffers(1, &g_hw_rbo); g_hw_rbo = 0; }
    if (g_sw_tex) { glDeleteTextures(1, &g_sw_tex); g_sw_tex = 0; }
    if (g_blit_vbo) { glDeleteBuffers(1, &g_blit_vbo); g_blit_vbo = 0; }
    if (g_blit_vao) { glDeleteVertexArrays(1, &g_blit_vao); g_blit_vao = 0; }
    if (g_blit_prog) { glDeleteProgram(g_blit_prog); g_blit_prog = 0; }
    g_fbo_w = 0;
    g_fbo_h = 0;
    g_active_tex = 0;
    g_pipeline_ready = false;
    g_hw_context_initialized = false;
}

static void init_blit_pipeline() {
    if (g_pipeline_ready) return;

    const char *vs_src =
        "#version 300 es\n"
        "layout(location = 0) in vec2 aPos;\n"
        "layout(location = 1) in vec2 aTex;\n"
        "uniform vec2 uUvScale;\n"
        "uniform int uFlipY;\n"
        "out vec2 vTex;\n"
        "void main() {\n"
        "    gl_Position = vec4(aPos, 0.0, 1.0);\n"
        "    float ty = (uFlipY == 1) ? (1.0 - aTex.y) : aTex.y;\n"
        "    vTex = vec2(aTex.x * uUvScale.x, ty * uUvScale.y);\n"
        "}\n";

    const char *fs_src =
        "#version 300 es\n"
        "precision mediump float;\n"
        "in vec2 vTex;\n"
        "uniform sampler2D uTex;\n"
        "uniform int uSwapRB;\n"
        "out vec4 fragColor;\n"
        "void main() {\n"
        "    vec4 c = texture(uTex, vTex);\n"
        "    fragColor = (uSwapRB == 1) ? vec4(c.b, c.g, c.r, 1.0) : vec4(c.rgb, 1.0);\n"
        "}\n";

    auto compile = [](GLenum type, const char *src) -> GLuint {
        GLuint s = glCreateShader(type);
        glShaderSource(s, 1, &src, nullptr);
        glCompileShader(s);
        GLint ok = 0;
        glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
        if (!ok) {
            char buf[512];
            glGetShaderInfoLog(s, sizeof(buf), nullptr, buf);
            LOGE("Shader compile error: %s", buf);
        }
        return s;
    };

    GLuint vs = compile(GL_VERTEX_SHADER, vs_src);
    GLuint fs = compile(GL_FRAGMENT_SHADER, fs_src);
    g_blit_prog = glCreateProgram();
    glAttachShader(g_blit_prog, vs);
    glAttachShader(g_blit_prog, fs);
    glLinkProgram(g_blit_prog);
    glDeleteShader(vs);
    glDeleteShader(fs);

    const float quad[] = {
        -1.0f, -1.0f,  0.0f, 1.0f,
         1.0f, -1.0f,  1.0f, 1.0f,
        -1.0f,  1.0f,  0.0f, 0.0f,
         1.0f,  1.0f,  1.0f, 0.0f
    };

    glGenVertexArrays(1, &g_blit_vao);
    glGenBuffers(1, &g_blit_vbo);
    glBindVertexArray(g_blit_vao);
    glBindBuffer(GL_ARRAY_BUFFER, g_blit_vbo);
    glBufferData(GL_ARRAY_BUFFER, sizeof(quad), quad, GL_STATIC_DRAW);
    glEnableVertexAttribArray(0);
    glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), (void*)0);
    glEnableVertexAttribArray(1);
    glVertexAttribPointer(1, 2, GL_FLOAT, GL_FALSE, 4 * sizeof(float), (void*)(2 * sizeof(float)));
    glBindVertexArray(0);

    glGenTextures(1, &g_sw_tex);
    glBindTexture(GL_TEXTURE_2D, g_sw_tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

    g_pipeline_ready = true;
}

static bool cb_environment(unsigned cmd, void *data) {
    switch (cmd) {
        case RETRO_ENVIRONMENT_GET_CAN_DUPE:
            *(bool*)data = true;
            return true;
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY:
            *(const char**)data = g_system_dir.c_str();
            return true;
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY:
            *(const char**)data = g_save_dir.c_str();
            return true;
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT:
            g_pixel_format = *(const enum retro_pixel_format*)data;
            return true;
        case RETRO_ENVIRONMENT_GET_LOG_INTERFACE:
            ((struct retro_log_callback*)data)->log = core_log;
            return true;
        case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
        case RETRO_ENVIRONMENT_SET_VARIABLES:
            return true;
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            auto *var = (struct retro_variable*)data;
            if (!var || !var->key) return false;
            auto it = g_variables.find(var->key);
            if (it != g_variables.end()) {
                var->value = it->second.c_str();
                return true;
            }
            var->value = nullptr;
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE:
            *(bool*)data = g_vars_dirty;
            g_vars_dirty = false;
            return true;
        case RETRO_ENVIRONMENT_GET_PREFERRED_HW_RENDER:
            *(unsigned*)data = RETRO_HW_CONTEXT_OPENGLES3;
            return true;
        case RETRO_ENVIRONMENT_SET_HW_RENDER: {
            auto *hw = (struct retro_hw_render_callback*)data;
            if (hw->context_type == RETRO_HW_CONTEXT_OPENGLES3 ||
                hw->context_type == RETRO_HW_CONTEXT_OPENGLES2 ||
                hw->context_type == RETRO_HW_CONTEXT_OPENGLES_VERSION) {
                hw->get_current_framebuffer = hw_get_current_framebuffer;
                hw->get_proc_address = hw_get_proc_address;
                g_hw_render = *hw;
                g_use_hw_render = true;
                return true;
            }
            return false;
        }
        default:
            return false;
    }
}

static void cb_video_refresh(const void *data, unsigned width, unsigned height, size_t pitch) {
    if (!data || width == 0 || height == 0) return;

    if (data == RETRO_HW_FRAME_BUFFER_VALID) {
        ensure_hw_fbo(width, height);
        if (g_hw_fbo != 0 && g_fbo_w > 0 && g_fbo_h > 0) {
            g_active_tex = g_hw_tex;
            g_uv_x = (float)width / (float)g_fbo_w;
            if (g_uv_x > 1.0f) g_uv_x = 1.0f;
            g_uv_y = (float)height / (float)g_fbo_h;
            if (g_uv_y > 1.0f) g_uv_y = 1.0f;
            g_flip_y = g_hw_render.bottom_left_origin ? 1 : 0;
            g_swap_rb = 0;
        }
    } else {
        glBindTexture(GL_TEXTURE_2D, g_sw_tex);
        if (g_pixel_format == RETRO_PIXEL_FORMAT_XRGB8888) {
            glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, (GLint)(pitch / 4));
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, (GLsizei)width, (GLsizei)height, 0, GL_RGBA, GL_UNSIGNED_BYTE, data);
            g_swap_rb = 1;
        } else {
            glPixelStorei(GL_UNPACK_ALIGNMENT, 2);
            glPixelStorei(GL_UNPACK_ROW_LENGTH, (GLint)(pitch / 2));
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGB565, (GLsizei)width, (GLsizei)height, 0, GL_RGB, GL_UNSIGNED_SHORT_5_6_5, data);
            g_swap_rb = 0;
        }
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        g_active_tex = g_sw_tex;
        g_uv_x = 1.0f;
        g_uv_y = 1.0f;
        g_flip_y = 0;
    }
}

static size_t cb_audio_batch(const int16_t *data, size_t frames) {
    if (g_audio_stream && data && frames > 0) {
        AAudioStream_write(g_audio_stream, data, (int32_t)frames, 0);
    }
    return frames;
}

static void cb_audio_single(int16_t left, int16_t right) {
    int16_t pair[2] = {left, right};
    cb_audio_batch(pair, 1);
}

static void cb_input_poll(void) {}

static int16_t cb_input_state(unsigned port, unsigned device, unsigned index, unsigned id) {
    if (port != 0) return 0;
    std::lock_guard<std::mutex> lock(g_input_mutex);

    if (device == RETRO_DEVICE_JOYPAD) {
        if (id == RETRO_DEVICE_ID_JOYPAD_MASK) {
            int16_t mask = 0;
            for (int i = 0; i < 16; ++i) {
                if (g_buttons[i]) mask |= (1 << i);
            }
            return mask;
        }
        return (id < 16) ? g_buttons[id] : 0;
    }
    if (device == RETRO_DEVICE_ANALOG && index < 2 && id < 2) {
        return g_analog[index][id];
    }
    return 0;
}

static void start_audio(int32_t sample_rate) {
    if (g_audio_stream) {
        AAudioStream_requestStop(g_audio_stream);
        AAudioStream_close(g_audio_stream);
        g_audio_stream = nullptr;
    }
    AAudioStreamBuilder *builder = nullptr;
    if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return;
    AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
    AAudioStreamBuilder_setChannelCount(builder, 2);
    AAudioStreamBuilder_setSampleRate(builder, sample_rate > 0 ? sample_rate : 44100);
    AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
    if (AAudioStreamBuilder_openStream(builder, &g_audio_stream) == AAUDIO_OK) {
        AAudioStream_requestStart(g_audio_stream);
    }
    AAudioStreamBuilder_delete(builder);
}

static void draw_current_frame() {
    int sw = (g_screen_w > 0) ? g_screen_w : 1280;
    int sh = (g_screen_h > 0) ? g_screen_h : 720;

    // Pojistka: vzdy vychozi framebuffer, vypnuty scissor a cisty viewport
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glDisable(GL_SCISSOR_TEST);
    glScissor(0, 0, sw, sh);
    glDisable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
    glDisable(GL_BLEND);
    glDisable(GL_CULL_FACE);
    glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);

    glViewport(0, 0, sw, sh);
    glClearColor(0.03f, 0.04f, 0.06f, 1.0f);
    glClear(GL_COLOR_BUFFER_BIT);

    if (!g_active_tex || !g_blit_prog) return;

    float target_aspect = g_widescreen ? (16.0f / 9.0f) : g_core_aspect;
    if (target_aspect <= 0.1f) target_aspect = 4.0f / 3.0f;

    float screen_aspect = (float)sw / (float)sh;
    int vp_w = sw;
    int vp_h = sh;
    if (screen_aspect > target_aspect) {
        vp_w = (int)std::round((float)sh * target_aspect);
    } else {
        vp_h = (int)std::round((float)sw / target_aspect);
    }

    float z = g_zoom;
    if (z < 0.5f) z = 0.5f;
    if (z > 1.35f) z = 1.35f;
    vp_w = (int)std::round((float)vp_w * z);
    vp_h = (int)std::round((float)vp_h * z);

    if (vp_w > sw) vp_w = sw;
    if (vp_h > sh) vp_h = sh;
    if (vp_w < 1) vp_w = 1;
    if (vp_h < 1) vp_h = 1;

    float ox = g_offset_x;
    float oy = g_offset_y;
    if (ox < -0.5f) ox = -0.5f;
    if (ox > 0.5f) ox = 0.5f;
    if (oy < -0.5f) oy = -0.5f;
    if (oy > 0.5f) oy = 0.5f;

    int vp_x = (sw - vp_w) / 2 + (int)std::round(ox * (float)sw);
    int vp_y = (sh - vp_h) / 2 + (int)std::round(oy * (float)sh);
    if (vp_x < 0) vp_x = 0;
    if (vp_y < 0) vp_y = 0;
    if (vp_x + vp_w > sw) vp_x = sw - vp_w;
    if (vp_y + vp_h > sh) vp_y = sh - vp_h;

    glViewport(vp_x, vp_y, vp_w, vp_h);

    glUseProgram(g_blit_prog);
    glUniform2f(glGetUniformLocation(g_blit_prog, "uUvScale"), g_uv_x, g_uv_y);
    glUniform1i(glGetUniformLocation(g_blit_prog, "uFlipY"), g_flip_y);
    glUniform1i(glGetUniformLocation(g_blit_prog, "uSwapRB"), g_swap_rb);
    glUniform1i(glGetUniformLocation(g_blit_prog, "uTex"), 0);

    glActiveTexture(GL_TEXTURE0);
    glBindTexture(GL_TEXTURE_2D, g_active_tex);

    glBindVertexArray(g_blit_vao);
    glBindBuffer(GL_ARRAY_BUFFER, g_blit_vbo);
    glDrawArrays(GL_TRIANGLE_STRIP, 0, 4);
    glBindVertexArray(0);
    glUseProgram(0);
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_example_ps1hd_NativeEmulator_startGame(
        JNIEnv *env, jobject,
        jstring jCorePath, jstring jGamePath, jstring jSysDir, jstring jSaveDir,
        jint resScale, jboolean pgxp, jboolean smoothTex, jboolean widescreen, jboolean analogPad) {

    const char *corePath = env->GetStringUTFChars(jCorePath, nullptr);
    const char *gamePath = env->GetStringUTFChars(jGamePath, nullptr);
    const char *sysDir   = env->GetStringUTFChars(jSysDir, nullptr);
    const char *saveDir  = env->GetStringUTFChars(jSaveDir, nullptr);

    g_system_dir = sysDir;
    g_save_dir = saveDir;
    g_widescreen = widescreen;
    g_use_hw_render = false;
    g_active_tex = 0;
    g_core_aspect = 4.0f / 3.0f;

    g_variables.clear();
    g_variables["swanstation_GPU_Renderer"] = "OpenGL";
    g_variables["swanstation_GPU_ResolutionScale"] = std::to_string(resScale);
    g_variables["swanstation_GPU_PGXPEnable"] = pgxp ? "true" : "false";
    g_variables["swanstation_GPU_PGXPDepthBuffer"] = pgxp ? "true" : "false";
    g_variables["swanstation_GPU_TrueColor"] = "true";
    g_variables["swanstation_GPU_TextureFilter"] = smoothTex ? "Bilinear" : "Nearest";
    g_variables["swanstation_Display_AspectRatio"] = widescreen ? "16:9" : "4:3";
    g_variables["swanstation_GPU_WidescreenHack"] = widescreen ? "true" : "false";
    g_variables["swanstation_Controller1_Type"] = analogPad ? "AnalogController" : "DigitalController";
    g_vars_dirty = true;

    init_blit_pipeline();
    ensure_hw_fbo(1280, 960);

    g_core_handle = dlopen(corePath, RTLD_NOW);
    if (!g_core_handle) {
        LOGE("Chyba dlopen: %s", dlerror());
        env->ReleaseStringUTFChars(jCorePath, corePath);
        env->ReleaseStringUTFChars(jGamePath, gamePath);
        env->ReleaseStringUTFChars(jSysDir, sysDir);
        env->ReleaseStringUTFChars(jSaveDir, saveDir);
        return JNI_FALSE;
    }

    auto set_env   = (void(*)(retro_environment_t))dlsym(g_core_handle, "retro_set_environment");
    auto set_video = (void(*)(retro_video_refresh_t))dlsym(g_core_handle, "retro_set_video_refresh");
    auto set_aud_s = (void(*)(retro_audio_sample_t))dlsym(g_core_handle, "retro_set_audio_sample");
    auto set_aud_b = (void(*)(retro_audio_sample_batch_t))dlsym(g_core_handle, "retro_set_audio_sample_batch");
    auto set_poll  = (void(*)(retro_input_poll_t))dlsym(g_core_handle, "retro_set_input_poll");
    auto set_state = (void(*)(retro_input_state_t))dlsym(g_core_handle, "retro_set_input_state");

    p_retro_init      = (void(*)(void))dlsym(g_core_handle, "retro_init");
    p_retro_deinit    = (void(*)(void))dlsym(g_core_handle, "retro_deinit");
    p_retro_get_system_av_info = (void(*)(struct retro_system_av_info*))dlsym(g_core_handle, "retro_get_system_av_info");
    p_retro_set_controller_port_device = (void(*)(unsigned, unsigned))dlsym(g_core_handle, "retro_set_controller_port_device");
    p_retro_load_game = (bool(*)(const struct retro_game_info*))dlsym(g_core_handle, "retro_load_game");
    p_retro_unload_game = (void(*)(void))dlsym(g_core_handle, "retro_unload_game");
    p_retro_run       = (void(*)(void))dlsym(g_core_handle, "retro_run");

    set_env(cb_environment);
    set_video(cb_video_refresh);
    set_aud_s(cb_audio_single);
    set_aud_b(cb_audio_batch);
    set_poll(cb_input_poll);
    set_state(cb_input_state);

    p_retro_init();

    struct retro_game_info info = {};
    info.path = gamePath;
    g_game_loaded = p_retro_load_game(&info);

    if (g_game_loaded) {
        if (p_retro_set_controller_port_device) {
            p_retro_set_controller_port_device(0, analogPad ? RETRO_DEVICE_ANALOG : RETRO_DEVICE_JOYPAD);
        }
        struct retro_system_av_info av = {};
        p_retro_get_system_av_info(&av);
        g_target_fps = (av.timing.fps > 10.0) ? av.timing.fps : 59.94;
        if (av.geometry.aspect_ratio > 0.2f) {
            g_core_aspect = av.geometry.aspect_ratio;
        }
        start_audio((int32_t)av.timing.sample_rate);

        if (g_use_hw_render && g_hw_render.context_reset) {
            glBindFramebuffer(GL_FRAMEBUFFER, g_hw_fbo);
            g_hw_render.context_reset();
            glBindFramebuffer(GL_FRAMEBUFFER, 0);
            g_hw_context_initialized = true;
        }
        g_last_ns = now_ns();
        g_accum_sec = 0.0;
    } else {
        LOGE("Nepodarilo se nacist PS1 hru.");
        p_retro_deinit();
        dlclose(g_core_handle);
        g_core_handle = nullptr;
    }

    env->ReleaseStringUTFChars(jCorePath, corePath);
    env->ReleaseStringUTFChars(jGamePath, gamePath);
    env->ReleaseStringUTFChars(jSysDir, sysDir);
    env->ReleaseStringUTFChars(jSaveDir, saveDir);
    return g_game_loaded ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_example_ps1hd_NativeEmulator_onSurfaceChangedNative(JNIEnv *, jobject, jint w, jint h) {
    g_screen_w = (w > 0) ? w : 1280;
    g_screen_h = (h > 0) ? h : 720;
    glDisable(GL_SCISSOR_TEST);
    glViewport(0, 0, g_screen_w, g_screen_h);
}

JNIEXPORT void JNICALL
Java_com_example_ps1hd_NativeEmulator_setDisplayAdjust(JNIEnv *, jobject, jfloat offsetX, jfloat offsetY, jfloat zoom) {
    g_offset_x = offsetX;
    g_offset_y = offsetY;
    g_zoom = zoom;
}

JNIEXPORT void JNICALL
Java_com_example_ps1hd_NativeEmulator_stepFrame(JNIEnv *, jobject) {
    if (!g_game_loaded || !p_retro_run) {
        glBindFramebuffer(GL_FRAMEBUFFER, 0);
        glDisable(GL_SCISSOR_TEST);
        glViewport(0, 0, g_screen_w, g_screen_h);
        glClearColor(0.03f, 0.04f, 0.06f, 1.0f);
        glClear(GL_COLOR_BUFFER_BIT);
        return;
    }

    int64_t cur = now_ns();
    double dt = (cur - g_last_ns) / 1e9;
    g_last_ns = cur;
    if (dt > 0.1) dt = 0.1;
    g_accum_sec += dt;

    double frame_dur = 1.0 / g_target_fps;
    int steps = 0;
    while (g_accum_sec >= frame_dur && steps < 2) {
        p_retro_run();
        g_accum_sec -= frame_dur;
        steps++;
    }
    draw_current_frame();
}

JNIEXPORT void JNICALL
Java_com_example_ps1hd_NativeEmulator_stopGame(JNIEnv *, jobject) {
    if (g_audio_stream) {
        AAudioStream_requestStop(g_audio_stream);
        AAudioStream_close(g_audio_stream);
        g_audio_stream = nullptr;
    }
    if (g_game_loaded) {
        if (g_use_hw_render && g_hw_context_initialized && g_hw_render.context_destroy) {
            g_hw_render.context_destroy();
            g_hw_context_initialized = false;
        }
        if (p_retro_unload_game) p_retro_unload_game();
        g_game_loaded = false;
    }
    if (g_core_handle) {
        if (p_retro_deinit) p_retro_deinit();
        dlclose(g_core_handle);
        g_core_handle = nullptr;
    }
    destroy_gl_objects();
}

JNIEXPORT void JNICALL
Java_com_example_ps1hd_NativeEmulator_setButton(JNIEnv *, jobject, jint id, jboolean pressed) {
    if (id < 0 || id >= 16) return;
    std::lock_guard<std::mutex> lock(g_input_mutex);
    g_buttons[id] = pressed ? 1 : 0;
}

JNIEXPORT void JNICALL
Java_com_example_ps1hd_NativeEmulator_setAnalog(JNIEnv *, jobject, jint stick, jint axis, jshort val) {
    if (stick < 0 || stick > 1 || axis < 0 || axis > 1) return;
    std::lock_guard<std::mutex> lock(g_input_mutex);
    g_analog[stick][axis] = val;
}

} // extern "C"
