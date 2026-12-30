// Connects VrActivity to the Gear VR runtime (VrApi), which Hellmet provides on the phone.
// One render thread owns the OpenGL context and is the only one to enter and leave VR mode.
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <unistd.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <mutex>
#include <thread>

#include "VrApi.h"
#include "VrApi_Helpers.h"
#include "VrApi_Input.h"
#include "VrApi_SystemUtils.h"
#include "renderer.h"

#define LOG(...) __android_log_print(ANDROID_LOG_INFO, "StereoViewer", __VA_ARGS__)

namespace {

const int kEyeSize = 1536;  // about one texel per screen pixel in the middle of the lens

struct Pending {
    jobject left = nullptr, right = nullptr, panel = nullptr, strip = nullptr;  // global references to Bitmaps
    bool photo = false;
};

class App {
public:
    App(JNIEnv* env, jobject activity) : activity_(env->NewGlobalRef(activity)) {
        env->GetJavaVM(&vm_);
        jclass c = env->GetObjectClass(activity);
        onPad_ = env->GetMethodID(c, "onPad", "(ZFFI)V");
        onGaze_ = env->GetMethodID(c, "onGaze", "(FFZ)V");
        onRemote_ = env->GetMethodID(c, "onRemote", "(ZFFZZ)V");
        onProblem_ = env->GetMethodID(c, "onProblem", "(Ljava/lang/String;)V");
        env->DeleteLocalRef(c);
        thread_ = std::thread(&App::run, this);
    }

    void stop(JNIEnv* env) {
        {
            std::lock_guard<std::mutex> l(mutex_);
            quit_ = true;
        }
        changed_.notify_all();
        thread_.join();
        drop(env, pending_);
        if (window_) ANativeWindow_release(window_);
        env->DeleteGlobalRef(activity_);
    }

    // Both return only once the render thread has let go of the window, as Android requires.
    void setResumed(bool r) {
        std::unique_lock<std::mutex> l(mutex_);
        resumed_ = r;
        changed_.notify_all();
        if (!r) changed_.wait(l, [this] { return !inVr_; });
    }

    void setWindow(ANativeWindow* w) {
        std::unique_lock<std::mutex> l(mutex_);
        if (w == window_) {
            if (w) ANativeWindow_release(w);
            return;
        }
        ANativeWindow* old = window_;
        window_ = nullptr;
        changed_.notify_all();
        changed_.wait(l, [this] { return !inVr_; });
        if (old) ANativeWindow_release(old);
        window_ = w;
        changed_.notify_all();
    }

    void update(JNIEnv* env, jobject left, jobject right, bool photo, jobject panel, jobject strip, const Scene& s) {
        Pending old;
        {
            std::lock_guard<std::mutex> l(mutex_);
            if (photo) {
                old.left = pending_.left;
                old.right = pending_.right;
                pending_.left = left ? env->NewGlobalRef(left) : nullptr;
                pending_.right = right ? env->NewGlobalRef(right) : nullptr;
                pending_.photo = true;
            }
            if (panel) {
                old.panel = pending_.panel;
                pending_.panel = env->NewGlobalRef(panel);
            }
            if (strip) {
                old.strip = pending_.strip;
                pending_.strip = env->NewGlobalRef(strip);
            }
            next_ = s;
        }
        drop(env, old);
    }

    void recenter() {
        std::lock_guard<std::mutex> l(mutex_);
        recenter_ = true;
    }

    void pointByLooking() { remotePoints_ = false; }

    void leaveToHome() {
        std::lock_guard<std::mutex> l(mutex_);
        goHome_ = true;
    }

private:
    JavaVM* vm_ = nullptr;
    jobject activity_;
    jmethodID onPad_ = nullptr, onGaze_ = nullptr, onRemote_ = nullptr, onProblem_ = nullptr;
    std::thread thread_;

    std::mutex mutex_;
    std::condition_variable changed_;
    bool quit_ = false, resumed_ = false, inVr_ = false, recenter_ = false, goHome_ = false;
    ANativeWindow* window_ = nullptr;
    Pending pending_;
    Scene next_;

    // Render thread only.
    JNIEnv* env_ = nullptr;
    ovrJava java_ = {};
    EGLDisplay display_ = EGL_NO_DISPLAY;
    EGLContext context_ = EGL_NO_CONTEXT;
    EGLSurface surface_ = EGL_NO_SURFACE;
    PFNEGLCREATESYNCKHRPROC createSync_ = nullptr;
    PFNEGLDESTROYSYNCKHRPROC destroySync_ = nullptr;
    Renderer renderer_;
    Scene scene_;
    ovrTextureSwapChain* chain_[2] = {};
    GLuint frameBuffer_ = 0;
    EGLSyncKHR fences_[4] = {};
    long long frame_ = 1;
    Mat4 panelTurn_ = Mat4::identity();
    float panelShown_ = 0, gazeU_ = -9, gazeV_ = -9;
    bool padDown_ = false;
    uint32_t buttons_ = 0;
    ovrDeviceID remoteId_ = 0;
    bool haveRemote_ = false, leftHand_ = false, remoteTouched_ = false, remoteHeld_ = false, remoteBack_ = false;
    double remoteActive_ = -10, aimedAt_ = 0;
    float aimed_[3] = {};
    // Whether the remote or the line of sight does the pointing: whichever was used last.
    std::atomic<bool> remotePoints_{false};
    bool remotePointed_ = false;

    static void drop(JNIEnv* env, Pending& p) {
        for (jobject o : {p.left, p.right, p.panel, p.strip}) if (o) env->DeleteGlobalRef(o);
        p = Pending();
    }

    void problem(const char* text) {
        LOG("%s", text);
        jstring s = env_->NewStringUTF(text);
        env_->CallVoidMethod(activity_, onProblem_, s);
        env_->DeleteLocalRef(s);
        if (env_->ExceptionCheck()) env_->ExceptionClear();
    }

    bool createContext() {
        display_ = eglGetDisplay(EGL_DEFAULT_DISPLAY);
        if (!eglInitialize(display_, nullptr, nullptr)) return false;
        // Not eglChooseConfig: with "force MSAA" set, Android would slip in a multisampled config.
        EGLConfig all[512];
        EGLint n = 0;
        eglGetConfigs(display_, all, 512, &n);
        EGLConfig config = nullptr;
        const EGLint want[][2] = {{EGL_RED_SIZE, 8}, {EGL_GREEN_SIZE, 8}, {EGL_BLUE_SIZE, 8}, {EGL_ALPHA_SIZE, 8},
                                  {EGL_SAMPLES, 0}};
        EGLint least = 1000;
        for (int i = 0; i < n; i++) {
            EGLint v = 0;
            eglGetConfigAttrib(display_, all[i], EGL_RENDERABLE_TYPE, &v);
            if (!(v & EGL_OPENGL_ES3_BIT_KHR)) continue;
            eglGetConfigAttrib(display_, all[i], EGL_SURFACE_TYPE, &v);
            if ((v & (EGL_WINDOW_BIT | EGL_PBUFFER_BIT)) != (EGL_WINDOW_BIT | EGL_PBUFFER_BIT)) continue;
            bool ok = true;
            for (auto& w : want) {
                eglGetConfigAttrib(display_, all[i], w[0], &v);
                ok = ok && v == w[1];
            }
            // Depth and stencil are not used: the less of them, the better.
            EGLint depth = 0, stencil = 0;
            eglGetConfigAttrib(display_, all[i], EGL_DEPTH_SIZE, &depth);
            eglGetConfigAttrib(display_, all[i], EGL_STENCIL_SIZE, &stencil);
            if (ok && depth + stencil < least) {
                least = depth + stencil;
                config = all[i];
            }
        }
        LOG("%d graphics configs, unused bits in the chosen one: %d", n, least);
        if (!config) return false;
        const EGLint version[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
        context_ = eglCreateContext(display_, config, EGL_NO_CONTEXT, version);
        const EGLint tiny[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        surface_ = eglCreatePbufferSurface(display_, config, tiny);
        createSync_ = (PFNEGLCREATESYNCKHRPROC) eglGetProcAddress("eglCreateSyncKHR");
        destroySync_ = (PFNEGLDESTROYSYNCKHRPROC) eglGetProcAddress("eglDestroySyncKHR");
        return context_ != EGL_NO_CONTEXT && eglMakeCurrent(display_, surface_, surface_, context_);
    }

    void run() {
        vm_->AttachCurrentThread(&env_, nullptr);
        java_.Vm = vm_;
        java_.Env = env_;
        java_.ActivityObject = activity_;
        bool started = false;
        if (!createContext() || !renderer_.init()) {
            problem("This phone's graphics driver could not be started");
        } else {
            ovrInitParms init = vrapi_DefaultInitParms(&java_);
            init.GraphicsAPI = VRAPI_GRAPHICS_API_OPENGL_ES_3;
            const ovrInitializeStatus status = vrapi_Initialize(&init);
            LOG("VrApi %s, initialize %d", vrapi_GetVersionString(), status);
            started = status == VRAPI_INITIALIZE_SUCCESS;
            if (!started) problem("Hellmet's VR driver did not start");
        }
        if (started) {
            LOG("device %d, headset %d", vrapi_GetSystemPropertyInt(&java_, VRAPI_SYS_PROP_DEVICE_TYPE),
                vrapi_GetSystemPropertyInt(&java_, VRAPI_SYS_PROP_HEADSET_TYPE));
            for (auto& c : chain_) {
                c = vrapi_CreateTextureSwapChain(VRAPI_TEXTURE_TYPE_2D, VRAPI_TEXTURE_FORMAT_8888, kEyeSize, kEyeSize, 1, true);
            }
            glGenFramebuffers(1, &frameBuffer_);
            if (chain_[0] && chain_[1]) loop();
            else problem("The VR driver gave no picture memory");
            for (auto& c : chain_) if (c) vrapi_DestroyTextureSwapChain(c);
            for (auto& f : fences_) if (f) destroySync_(display_, f);
            vrapi_Shutdown();
        }
        if (display_ != EGL_NO_DISPLAY) {
            eglMakeCurrent(display_, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
            if (surface_ != EGL_NO_SURFACE) eglDestroySurface(display_, surface_);
            if (context_ != EGL_NO_CONTEXT) eglDestroyContext(display_, context_);
        }
        vm_->DetachCurrentThread();
    }

    void loop() {
        ovrMobile* ovr = nullptr;
        int refused = 0;
        for (;;) {
            ANativeWindow* window = nullptr;
            Pending work;
            bool recenter = false, home = false;
            {
                std::unique_lock<std::mutex> l(mutex_);
                const bool wanted = !quit_ && resumed_ && window_;
                if (ovr && !wanted) {
                    l.unlock();
                    vrapi_LeaveVrMode(ovr);
                    LOG("left VR mode");
                    ovr = nullptr;
                    l.lock();
                    inVr_ = false;
                    changed_.notify_all();
                    continue;
                }
                if (quit_) return;
                if (!wanted) {
                    changed_.wait(l);
                    continue;
                }
                inVr_ = true;  // from here on the window may not be taken away
                window = window_;
                std::swap(work, pending_);
                scene_ = next_;
                std::swap(recenter, recenter_);
                std::swap(home, goHome_);
            }
            if (!ovr) {
                ovrModeParms parms = vrapi_DefaultModeParms(&java_);
                parms.Flags |= VRAPI_MODE_FLAG_NATIVE_WINDOW;
                parms.Display = (unsigned long long) display_;
                parms.WindowSurface = (unsigned long long) window;
                parms.ShareContext = (unsigned long long) context_;
                ovr = vrapi_EnterVrMode(&parms);
                LOG("entered VR mode: %s", ovr ? "yes" : "no");
                if (ovr) {
                    refused = 0;
                    vrapi_SetClockLevels(ovr, 2, 2);
                    vrapi_SetPerfThread(ovr, VRAPI_PERF_THREAD_TYPE_MAIN, getpid());
                    vrapi_SetPerfThread(ovr, VRAPI_PERF_THREAD_TYPE_RENDERER, gettid());
                } else if (++refused == 20) {
                    problem("The VR driver refused to start. Is the phone in the headset?");
                }
            }
            take(work);
            if (!ovr) {
                std::unique_lock<std::mutex> l(mutex_);
                inVr_ = false;
                changed_.notify_all();
                changed_.wait_for(l, std::chrono::milliseconds(150));
                continue;
            }
            if (home) {
                vrapi_ReturnToHome(&java_);
                if (env_->ExceptionCheck()) env_->ExceptionClear();
            }
            if (recenter) vrapi_RecenterPose(ovr);
            pollInput(ovr);
            drawFrame(ovr);
        }
    }

    // Moves waiting bitmaps into textures.
    void take(Pending& p) {
        if (p.photo && p.left) {
            AndroidBitmapInfo li = {}, ri = {};
            void *l = nullptr, *r = nullptr;
            AndroidBitmap_getInfo(env_, p.left, &li);
            AndroidBitmap_lockPixels(env_, p.left, &l);
            if (p.right) {
                AndroidBitmap_getInfo(env_, p.right, &ri);
                AndroidBitmap_lockPixels(env_, p.right, &r);
            }
            if (l) renderer_.setPhoto(l, li.width, li.height, li.stride, r, ri.width, ri.height, ri.stride);
            if (r) AndroidBitmap_unlockPixels(env_, p.right);
            if (l) AndroidBitmap_unlockPixels(env_, p.left);
        }
        for (jobject b : {p.panel, p.strip}) {
            if (!b) continue;
            AndroidBitmapInfo i = {};
            void* px = nullptr;
            AndroidBitmap_getInfo(env_, b, &i);
            AndroidBitmap_lockPixels(env_, b, &px);
            if (!px) continue;
            if (b == p.panel) renderer_.setPanel(px, i.width, i.height, i.stride);
            else renderer_.setStrip(px, i.width, i.height, i.stride);
            AndroidBitmap_unlockPixels(env_, b);
        }
        drop(env_, p);
    }

    static double now() {
        return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count();
    }

    void pollInput(ovrMobile* ovr) {
        ovrInputStateHeadset head = {};
        ovrInputStateTrackedRemote remote = {};
        bool haveRemote = false;
        ovrInputCapabilityHeader caps;
        for (uint32_t i = 0; i < 8 && vrapi_EnumerateInputDevices(ovr, i, &caps) >= 0; i++) {
            if (caps.Type == ovrControllerType_Headset) {
                head.Header.ControllerType = caps.Type;
                if (vrapi_GetCurrentInputState(ovr, caps.DeviceID, &head.Header) < 0) head = {};
            } else if (caps.Type == ovrControllerType_TrackedRemote && !haveRemote) {
                remote.Header.ControllerType = caps.Type;
                if (vrapi_GetCurrentInputState(ovr, caps.DeviceID, &remote.Header) < 0) continue;
                haveRemote = true;
                if (!haveRemote_ || caps.DeviceID != remoteId_) {
                    ovrInputTrackedRemoteCapabilities c = {};
                    c.Header = caps;
                    leftHand_ = vrapi_GetInputDeviceCapabilities(ovr, &c.Header) >= 0
                            && (c.ControllerCapabilities & ovrControllerCaps_LeftHand);
                    LOG("remote found, abilities %x, %s hand", c.ControllerCapabilities, leftHand_ ? "left" : "right");
                }
                remoteId_ = caps.DeviceID;
            }
        }
        if (haveRemote_ && !haveRemote) {
            LOG("remote lost");
            remote = {};
        }
        pollRemote(remote, haveRemote);
        // Drivers may pass the remote off as the headset's touchpad as well.
        if (now() - remoteActive_ < 0.4) head = {};
        pollHeadset(head);
    }

    void pollRemote(const ovrInputStateTrackedRemote& s, bool have) {
        const bool touched = s.TrackpadStatus != 0;
        const bool held = (s.Buttons & (ovrButton_A | ovrButton_Enter)) != 0;
        const bool back = (s.Buttons & ovrButton_Back) != 0;
        if (touched || held || back || remoteTouched_ || remoteHeld_) {
            remoteActive_ = now();
            if (have) remotePoints_ = true;
            env_->CallVoidMethod(activity_, onRemote_, (jboolean) touched, s.TrackpadPosition.x, s.TrackpadPosition.y,
                                 (jboolean) held, (jboolean) (back && !remoteBack_));
            if (env_->ExceptionCheck()) env_->ExceptionClear();
        }
        haveRemote_ = have;
        if (!have) remotePoints_ = false;
        remoteTouched_ = touched;
        remoteHeld_ = held;
        remoteBack_ = back;
    }

    // Runtimes normally turn the headset's touchpad into Android touches. Java uses these only if none come.
    void pollHeadset(const ovrInputStateHeadset& s) {
        const bool down = s.TrackpadStatus != 0;
        const uint32_t pressed = s.Buttons & ~buttons_ & (ovrButton_A | ovrButton_Back);
        if (down) remotePoints_ = false;
        if (down || padDown_ || pressed) {
            const int what = (pressed & ovrButton_A ? 1 : 0) | (pressed & ovrButton_Back ? 2 : 0);
            env_->CallVoidMethod(activity_, onPad_, (jboolean) down, s.TrackpadPosition.x, s.TrackpadPosition.y, what);
            if (env_->ExceptionCheck()) env_->ExceptionClear();
        }
        padDown_ = down;
        buttons_ = s.Buttons;
    }

    // The remote's direction as a world-to-remote rotation. False if there is none.
    bool aim(ovrMobile* ovr, double time, Mat4& view) {
        ovrTracking t = {};
        if (!haveRemote_ || vrapi_GetInputTrackingState(ovr, remoteId_, time, &t) < 0) return false;
        const ovrQuatf q = t.HeadPose.Pose.Orientation;
        if (q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w < 0.5f) return false;
        view = Mat4::viewFromHead(q.x, q.y, q.z, q.w);
        // Waving the remote takes the pointer over from the eyes: 10 degrees within half a second.
        const float x = view.m[2][0], y = view.m[2][1], z = view.m[2][2];
        if (x * aimed_[0] + y * aimed_[1] + z * aimed_[2] < 0.985f && aimedAt_ > 0) remotePoints_ = true;
        if (now() - aimedAt_ > 0.5) {
            aimed_[0] = x;
            aimed_[1] = y;
            aimed_[2] = z;
            aimedAt_ = now();
        }
        return true;
    }

    void drawFrame(ovrMobile* ovr) {
        frame_++;
        const double time = vrapi_GetPredictedDisplayTime(ovr, frame_);
        ovrTracking2 tracking = vrapi_GetPredictedTracking2(ovr, time);
        ovrQuatf& q = tracking.HeadPose.Pose.Orientation;
        if (q.x * q.x + q.y * q.y + q.z * q.z + q.w * q.w < 0.5f) q = {0, 0, 0, 1};  // no sensor yet
        const Mat4 view = Mat4::viewFromHead(q.x, q.y, q.z, q.w);

        // Things to choose from appear where the user looks. Captions belong to the photo, which has
        // a fixed place unless it surrounds the user.
        if (scene_.panel != panelShown_) {
            if (scene_.panel > 1.5f) panelTurn_ = Renderer::facing(view, true);
            else if (scene_.panel > 0) panelTurn_ = scene_.panoWidth > 0 ? Renderer::facing(view, false) : Mat4::identity();
            panelShown_ = scene_.panel;
            gazeU_ = gazeV_ = -9;
        }
        Mat4 hand;
        const bool byRemote = aim(ovr, time, hand) && remotePoints_;
        const Renderer::Pointer pointer = Renderer::point(byRemote ? hand : view, panelTurn_, byRemote, leftHand_);
        if (scene_.panel > 1.5f) {
            if (fabsf(pointer.u - gazeU_) + fabsf(pointer.v - gazeV_) > 0.004f || byRemote != remotePointed_) {
                gazeU_ = pointer.u;
                gazeV_ = pointer.v;
                remotePointed_ = byRemote;
                env_->CallVoidMethod(activity_, onGaze_, gazeU_, gazeV_, (jboolean) byRemote);
                if (env_->ExceptionCheck()) env_->ExceptionClear();
            }
        }

        ovrLayerProjection2 layer = vrapi_DefaultLayerProjection2();
        layer.HeadPose = tracking.HeadPose;
        int index = 0;
        for (int eye = 0; eye < 2; eye++) {
            ovrMatrix4f projection = tracking.Eye[eye].ProjectionMatrix;
            if (!(projection.M[0][0] > 0.1f && projection.M[1][1] > 0.1f))
                projection = ovrMatrix4f_CreateProjectionFov(90, 90, 0, 0, 0.1f, 0);
            index = int(frame_ % std::max(1, vrapi_GetTextureSwapChainLength(chain_[eye])));
            const GLuint tex = vrapi_GetTextureSwapChainHandle(chain_[eye], index);
            glBindFramebuffer(GL_FRAMEBUFFER, frameBuffer_);
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
            Mat4 p;
            memcpy(&p, &projection, sizeof p);
            renderer_.draw(eye, kEyeSize, kEyeSize, p, view, scene_, panelTurn_, pointer);
            layer.Textures[eye].ColorSwapChain = chain_[eye];
            layer.Textures[eye].SwapChainIndex = index;
            layer.Textures[eye].TexCoordsFromTanAngles = ovrMatrix4f_TanAngleMatrixFromProjection(&projection);
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0);

        EGLSyncKHR& fence = fences_[index % 4];
        if (createSync_ && destroySync_) {
            if (fence) destroySync_(display_, fence);
            fence = createSync_(display_, EGL_SYNC_FENCE_KHR, nullptr);
        }
        glFlush();

        const ovrLayerHeader2* layers[] = {&layer.Header};
        ovrSubmitFrameDescription2 d = {};
        d.SwapInterval = 1;
        d.FrameIndex = frame_;
        d.DisplayTime = time;
        d.CompletionFence = (unsigned long long) fence;
        d.LayerCount = 1;
        d.Layers = layers;
        vrapi_SubmitFrame2(ovr, &d);
    }
};

App* app(jlong h) { return reinterpret_cast<App*>(h); }

}  // namespace

#define FN(ret, name) extern "C" JNIEXPORT ret JNICALL Java_com_stereoviewer_VrActivity_##name

FN(jlong, nativeCreate)(JNIEnv* env, jobject self) { return reinterpret_cast<jlong>(new App(env, self)); }
FN(void, nativeDestroy)(JNIEnv* env, jobject, jlong h) { app(h)->stop(env); delete app(h); }
FN(void, nativeResumed)(JNIEnv*, jobject, jlong h, jboolean r) {
    LOG("resumed %d", r);
    app(h)->setResumed(r);
}
FN(void, nativeSurface)(JNIEnv* env, jobject, jlong h, jobject s) {
    LOG("surface %s", s ? "ready" : "gone");
    app(h)->setWindow(s ? ANativeWindow_fromSurface(env, s) : nullptr);
}
FN(void, nativeRecenter)(JNIEnv*, jobject, jlong h) { app(h)->recenter(); }
FN(void, nativeLooking)(JNIEnv*, jobject, jlong h) { app(h)->pointByLooking(); }
FN(void, nativeHome)(JNIEnv*, jobject, jlong h) { app(h)->leaveToHome(); }
FN(void, nativeUpdate)(JNIEnv* env, jobject, jlong h, jobject l, jobject r, jboolean photo, jobject panel, jobject strip,
                      jfloatArray a) {
    Scene s;
    if (env->GetArrayLength(a) != kSceneFloats) return;
    env->GetFloatArrayRegion(a, 0, kSceneFloats, reinterpret_cast<float*>(&s));
    app(h)->update(env, l, r, photo, panel, strip, s);
}
