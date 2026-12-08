// Headless Linux test host for libnhupscale_native.so (no game, no window, no GPU needed).
//
// 1. Makes an OpenGL 4.5 core context current with EGL on Mesa's "surfaceless" platform (llvmpipe), so the bridge
//    finds GL_EXT_memory_object_fd / GL_EXT_semaphore_fd and the GL device UUID exactly as in the game.
// 2. Starts a JVM on THIS thread (the GL context stays current) and runs BridgeHeadlessTest, which drives the real
//    JNI bridge (NativeBridge) through create -> resize -> FSR library chain -> createFsr -> evaluateFsr.
// 3. Registers three GL helpers for the Java side (fill the shared inputs, read the output back, renderer string).
//
// Build/run: native/test-linux/run.sh (WSL Ubuntu 22.04: Mesa llvmpipe + lavapipe, openjdk-17).
#include <dlfcn.h>
#include <jni.h>

#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

typedef void *EGLDisplay;
typedef void *EGLConfig;
typedef void *EGLContext;
typedef void *EGLSurface;
typedef int EGLint;
typedef unsigned int EGLBoolean;
typedef unsigned int EGLenum;

typedef unsigned int GLenum;
typedef unsigned int GLuint;
typedef int GLint;
typedef int GLsizei;
typedef float GLfloat;

namespace {

void *(*eglGetProcAddress)(const char *);
GLenum (*glGetError)();
const unsigned char *(*glGetString)(GLenum);
void (*glBindFramebuffer)(GLenum, GLuint);
void (*glClearBufferfv)(GLenum, GLint, const GLfloat *);
void (*glScissor)(GLint, GLint, GLsizei, GLsizei);
void (*glEnable)(GLenum);
void (*glDisable)(GLenum);
void (*glReadPixels)(GLint, GLint, GLsizei, GLsizei, GLenum, GLenum, void *);
void (*glReadBuffer)(GLenum);
void (*glFinish)();
void (*glDrawBuffers)(GLsizei, const GLenum *);

template <typename T> void load(T &fn, const char *name) {
    fn = reinterpret_cast<T>(eglGetProcAddress(name));
    if (!fn) std::fprintf(stderr, "HOST missing GL function %s\n", name);
}

constexpr GLenum GL_FRAMEBUFFER = 0x8D40, GL_COLOR = 0x1800, GL_SCISSOR_TEST = 0x0C11, GL_RGBA = 0x1908,
                 GL_FLOAT = 0x1406, GL_COLOR_ATTACHMENT0 = 0x8CE0, GL_RENDERER = 0x1F01, GL_VERSION = 0x1F02;

// Fills the prepare FBO's attachments: colour = 16x16 px checkerboard (black / orange), depth (R32F) = 0.5, motion = 0.
void JNICALL fillInputs(JNIEnv *, jclass, jint fbo, jint w, jint h) {
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    GLenum bufs[3] = {GL_COLOR_ATTACHMENT0, GL_COLOR_ATTACHMENT0 + 1, GL_COLOR_ATTACHMENT0 + 2};
    glDrawBuffers(3, bufs);
    const GLfloat black[4] = {0, 0, 0, 1}, orange[4] = {1.0F, 0.5F, 0.0F, 1}, depth[4] = {0.5F, 0, 0, 0}, zero[4] = {0, 0, 0, 0};
    glClearBufferfv(GL_COLOR, 0, black);
    glClearBufferfv(GL_COLOR, 1, depth);
    glClearBufferfv(GL_COLOR, 2, zero);
    glEnable(GL_SCISSOR_TEST);
    for (int y = 0; y < h; y += 16)
        for (int x = (y / 16 % 2) * 16; x < w; x += 32) {
            glScissor(x, y, 16, 16);
            glClearBufferfv(GL_COLOR, 0, orange);
        }
    glDisable(GL_SCISSOR_TEST);
    glFinish();
}

// Reads the output FBO back: {mean R, mean G, mean B, share of pixels with R > 0.5, share with R < 0.1, GL error}.
jdoubleArray JNICALL readOutput(JNIEnv *env, jclass, jint fbo, jint w, jint h) {
    std::vector<float> px(static_cast<size_t>(w) * h * 4);
    glBindFramebuffer(GL_FRAMEBUFFER, fbo);
    glReadBuffer(GL_COLOR_ATTACHMENT0);
    glReadPixels(0, 0, w, h, GL_RGBA, GL_FLOAT, px.data());
    double s[3] = {}, bright = 0, dark = 0;
    for (size_t i = 0; i < px.size(); i += 4) {
        for (int c = 0; c < 3; c++) s[c] += px[i + c];
        if (px[i] > 0.5F) bright++;
        if (px[i] < 0.1F) dark++;
    }
    double n = static_cast<double>(w) * h;
    jdouble out[6] = {s[0] / n, s[1] / n, s[2] / n, bright / n, dark / n, static_cast<double>(glGetError())};
    jdoubleArray a = env->NewDoubleArray(6);
    env->SetDoubleArrayRegion(a, 0, 6, out);
    return a;
}

jstring JNICALL renderer(JNIEnv *env, jclass) {
    std::string r = std::string(reinterpret_cast<const char *>(glGetString(GL_RENDERER))) + " | "
        + reinterpret_cast<const char *>(glGetString(GL_VERSION));
    return env->NewStringUTF(r.c_str());
}

} // namespace

int main(int argc, char **argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: headless_host <classpath> [test args...]\n");
        return 2;
    }
    void *egl = dlopen("libEGL.so.1", RTLD_NOW | RTLD_GLOBAL);
    if (!egl) {
        std::fprintf(stderr, "HOST no libEGL.so.1: %s\n", dlerror());
        return 3;
    }
    eglGetProcAddress = reinterpret_cast<void *(*)(const char *)>(dlsym(egl, "eglGetProcAddress"));
    auto getPlatformDisplay = reinterpret_cast<EGLDisplay (*)(EGLenum, void *, const EGLint *)>(eglGetProcAddress("eglGetPlatformDisplayEXT"));
    auto initialize = reinterpret_cast<EGLBoolean (*)(EGLDisplay, EGLint *, EGLint *)>(dlsym(egl, "eglInitialize"));
    auto bindApi = reinterpret_cast<EGLBoolean (*)(EGLenum)>(dlsym(egl, "eglBindAPI"));
    auto chooseConfig = reinterpret_cast<EGLBoolean (*)(EGLDisplay, const EGLint *, EGLConfig *, EGLint, EGLint *)>(dlsym(egl, "eglChooseConfig"));
    auto createContext = reinterpret_cast<EGLContext (*)(EGLDisplay, EGLConfig, EGLContext, const EGLint *)>(dlsym(egl, "eglCreateContext"));
    auto makeCurrent = reinterpret_cast<EGLBoolean (*)(EGLDisplay, EGLSurface, EGLSurface, EGLContext)>(dlsym(egl, "eglMakeCurrent"));
    auto getError = reinterpret_cast<EGLint (*)()>(dlsym(egl, "eglGetError"));
    if (!getPlatformDisplay) {
        std::fprintf(stderr, "HOST no eglGetPlatformDisplayEXT\n");
        return 3;
    }
    EGLDisplay dpy = getPlatformDisplay(0x31DD /* EGL_PLATFORM_SURFACELESS_MESA */, nullptr, nullptr);
    EGLint major = 0, minor = 0;
    if (!dpy || !initialize(dpy, &major, &minor)) {
        std::fprintf(stderr, "HOST eglInitialize failed 0x%x\n", getError());
        return 3;
    }
    bindApi(0x30A2 /* EGL_OPENGL_API */);
    const EGLint cfgAttr[] = {0x3040 /* EGL_RENDERABLE_TYPE */, 0x0008 /* EGL_OPENGL_BIT */, 0x3038 /* EGL_NONE */};
    EGLConfig cfg = nullptr;
    EGLint n = 0;
    if (!chooseConfig(dpy, cfgAttr, &cfg, 1, &n) || n < 1) {
        // Mesa's surfaceless platform may list no GL configs: a context without a config (EGL_KHR_no_config_context).
        std::printf("HOST no EGL config with EGL_OPENGL_BIT (0x%x): using EGL_NO_CONFIG_KHR\n", getError());
        cfg = nullptr;
    }
    const EGLint ctxAttr[] = {0x3098, 4, 0x30FB, 5, 0x30FD, 1 /* core */, 0x3038};
    EGLContext glc = createContext(dpy, cfg, nullptr, ctxAttr);
    if (!glc || !makeCurrent(dpy, nullptr, nullptr, glc)) {
        std::fprintf(stderr, "HOST GL 4.5 core context failed 0x%x\n", getError());
        return 3;
    }
    load(glGetError, "glGetError");
    load(glGetString, "glGetString");
    load(glBindFramebuffer, "glBindFramebuffer");
    load(glClearBufferfv, "glClearBufferfv");
    load(glScissor, "glScissor");
    load(glEnable, "glEnable");
    load(glDisable, "glDisable");
    load(glReadPixels, "glReadPixels");
    load(glReadBuffer, "glReadBuffer");
    load(glFinish, "glFinish");
    load(glDrawBuffers, "glDrawBuffers");
    std::printf("HOST EGL %d.%d, GL: %s | %s\n", major, minor, glGetString(GL_RENDERER), glGetString(GL_VERSION));
    std::fflush(stdout);

    std::string cp = std::string("-Djava.class.path=") + argv[1];
    JavaVMOption opt[1];
    opt[0].optionString = const_cast<char *>(cp.c_str());
    JavaVMInitArgs vmArgs{};
    vmArgs.version = JNI_VERSION_1_8;
    vmArgs.nOptions = 1;
    vmArgs.options = opt;
    JavaVM *vm = nullptr;
    JNIEnv *env = nullptr;
    if (JNI_CreateJavaVM(&vm, reinterpret_cast<void **>(&env), &vmArgs) != JNI_OK) {
        std::fprintf(stderr, "HOST JNI_CreateJavaVM failed\n");
        return 4;
    }
    jclass test = env->FindClass("dev/whalestorm/nhupscale/bridge/BridgeHeadlessTest");
    if (!test) {
        env->ExceptionDescribe();
        return 4;
    }
    JNINativeMethod natives[] = {
        {const_cast<char *>("fillInputs"), const_cast<char *>("(III)V"), reinterpret_cast<void *>(fillInputs)},
        {const_cast<char *>("readOutput"), const_cast<char *>("(III)[D"), reinterpret_cast<void *>(readOutput)},
        {const_cast<char *>("renderer"), const_cast<char *>("()Ljava/lang/String;"), reinterpret_cast<void *>(renderer)},
    };
    env->RegisterNatives(test, natives, 3);
    jmethodID run = env->GetStaticMethodID(test, "run", "([Ljava/lang/String;)I");
    jobjectArray args = env->NewObjectArray(argc - 2, env->FindClass("java/lang/String"), nullptr);
    for (int i = 2; i < argc; i++) env->SetObjectArrayElement(args, i - 2, env->NewStringUTF(argv[i]));
    jint rc = env->CallStaticIntMethod(test, run, args);
    if (env->ExceptionCheck()) {
        env->ExceptionDescribe();
        rc = 5;
    }
    std::printf("HOST exit %d\n", rc);
    std::fflush(stdout);
    return rc;
}
