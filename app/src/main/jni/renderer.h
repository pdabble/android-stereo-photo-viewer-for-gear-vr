// Draws a stereo photograph and a text panel for one eye. Plain OpenGL ES 3, no Android or VrApi.
#pragma once
#include <GLES3/gl3.h>
#include <algorithm>
#include <cmath>
#include <vector>

struct Mat4 {  // row-major, column vectors
    float m[4][4];
    static Mat4 identity() { return {{{1, 0, 0, 0}, {0, 1, 0, 0}, {0, 0, 1, 0}, {0, 0, 0, 1}}}; }
    static Mat4 translation(float x, float y, float z) {
        return {{{1, 0, 0, x}, {0, 1, 0, y}, {0, 0, 1, z}, {0, 0, 0, 1}}};
    }
    static Mat4 scale(float x, float y, float z) {
        return {{{x, 0, 0, 0}, {0, y, 0, 0}, {0, 0, z, 0}, {0, 0, 0, 1}}};
    }
    static Mat4 yaw(float a) {
        const float c = cosf(a), s = sinf(a);
        return {{{c, 0, s, 0}, {0, 1, 0, 0}, {-s, 0, c, 0}, {0, 0, 0, 1}}};
    }
    static Mat4 pitch(float a) {
        const float c = cosf(a), s = sinf(a);
        return {{{1, 0, 0, 0}, {0, c, -s, 0}, {0, s, c, 0}, {0, 0, 0, 1}}};
    }
    // World-to-head rotation for a head orientation quaternion.
    static Mat4 viewFromHead(float x, float y, float z, float w) {
        return {{{1 - 2 * (y * y + z * z), 2 * (x * y + w * z), 2 * (x * z - w * y), 0},
                 {2 * (x * y - w * z), 1 - 2 * (x * x + z * z), 2 * (y * z + w * x), 0},
                 {2 * (x * z + w * y), 2 * (y * z - w * x), 1 - 2 * (x * x + y * y), 0},
                 {0, 0, 0, 1}}};
    }
    Mat4 operator*(const Mat4& b) const {
        Mat4 r;
        for (int i = 0; i < 4; i++)
            for (int j = 0; j < 4; j++) {
                r.m[i][j] = 0;
                for (int k = 0; k < 4; k++) r.m[i][j] += m[i][k] * b.m[k][j];
            }
        return r;
    }
};

// What to show. The order of the fields matches VrActivity.refresh().
struct Scene {
    float hasPhoto = 0;
    float uv[2][4] = {};           // per eye: left, top, right, bottom in texture coordinates
    float halfWidth = 1;           // flat photo: half its size at distance 1 (a tangent)
    float halfHeight = 1;
    float shift = 0;               // sideways slide of the left eye; the right eye gets the opposite
    float panoWidth = 0;           // radians; above 0 the photo is wrapped around the viewer
    float panoHeight = 0;
    float panoCenter = 0;
    float brightness = 1;
    float panel = 0;               // text panel: 0 hidden, 1 for reading, 2 for choosing with the pointer
    float strip = 0;               // filmstrip: 0 hidden, else how far down it hangs (a tangent)
};
static const int kSceneFloats = sizeof(Scene) / sizeof(float);

class Renderer {
public:
    static constexpr float kPanelDistance = 1.6f, kPanelHalfWidth = 1.0f, kPanelHalfHeight = 0.75f;
    static constexpr float kEyeOffset = 0.032f;

    bool init() {
        const char* vs = R"(#version 300 es
            in vec2 at; uniform mat4 mvp; uniform vec4 uv; uniform vec4 pano; out vec2 tex; out vec2 pos;
            void main() {
                pos = at;
                tex = vec2(mix(uv.x, uv.z, at.x), mix(uv.y, uv.w, at.y));
                vec3 p;
                if (pano.x > 0.0) {
                    float lon = (at.x - 0.5) * pano.x, lat = pano.z + (0.5 - at.y) * pano.y;
                    p = vec3(sin(lon) * cos(lat), sin(lat), -cos(lon) * cos(lat));
                } else p = vec3(at.x * 2.0 - 1.0, 1.0 - at.y * 2.0, 0.0);
                gl_Position = mvp * vec4(p, 1.0);
            })";
        const char* fs = R"(#version 300 es
            precision highp float;
            in vec2 tex; in vec2 pos; uniform sampler2D image; uniform float brightness; uniform float edge;
            out vec4 color;
            void main() {
                vec4 c = texture(image, tex);
                // Soft border instead of stair steps when the head is tilted.
                vec2 d = min(pos, 1.0 - pos) / max(fwidth(pos), vec2(1e-6));
                float a = mix(1.0, clamp(min(d.x, d.y), 0.0, 1.0), edge);
                color = vec4(c.rgb * brightness, c.a) * a;
            })";
        program_ = glCreateProgram();
        glAttachShader(program_, compile(GL_VERTEX_SHADER, vs));
        glAttachShader(program_, compile(GL_FRAGMENT_SHADER, fs));
        glBindAttribLocation(program_, 0, "at");
        glLinkProgram(program_);
        GLint ok = 0;
        glGetProgramiv(program_, GL_LINK_STATUS, &ok);
        if (!ok) return false;
        uMvp_ = glGetUniformLocation(program_, "mvp");
        uUv_ = glGetUniformLocation(program_, "uv");
        uPano_ = glGetUniformLocation(program_, "pano");
        uBrightness_ = glGetUniformLocation(program_, "brightness");
        uEdge_ = glGetUniformLocation(program_, "edge");

        std::vector<float> v;
        std::vector<GLushort> idx;
        for (int y = 0; y <= kGrid; y++)
            for (int x = 0; x <= kGrid; x++) {
                v.push_back(float(x) / kGrid);
                v.push_back(float(y) / kGrid);
            }
        for (int y = 0; y < kGrid; y++)
            for (int x = 0; x < kGrid; x++) {
                const GLushort a = y * (kGrid + 1) + x, b = a + 1, c = a + kGrid + 1, d = c + 1;
                for (GLushort i : {a, c, b, b, c, d}) idx.push_back(i);
            }
        indices_ = GLsizei(idx.size());
        GLuint buf[2];
        glGenVertexArrays(1, &vao_);
        glBindVertexArray(vao_);
        glGenBuffers(2, buf);
        glBindBuffer(GL_ARRAY_BUFFER, buf[0]);
        glBufferData(GL_ARRAY_BUFFER, v.size() * sizeof(float), v.data(), GL_STATIC_DRAW);
        glEnableVertexAttribArray(0);
        glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, nullptr);
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buf[1]);
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, idx.size() * sizeof(GLushort), idx.data(), GL_STATIC_DRAW);
        glBindVertexArray(0);

        // The pointer: a white disc with a dark rim, visible on any background.
        const int n = 64;
        std::vector<unsigned char> px(n * n * 4);
        for (int y = 0; y < n; y++)
            for (int x = 0; x < n; x++) {
                const float r = hypotf(x - 31.5f, y - 31.5f);
                const float alpha = std::max(0.0f, std::min(1.0f, 30 - r));
                const float white = std::max(0.0f, std::min(1.0f, 21 - r));
                unsigned char* p = &px[(y * n + x) * 4];
                p[0] = p[1] = p[2] = (unsigned char) (255 * white);
                p[3] = (unsigned char) (255 * alpha);
            }
        upload(dot_, px.data(), n, n, n * 4);
        const unsigned char white[4] = {255, 255, 255, 255};
        upload(white_, white, 1, 1, 4);
        return true;
    }

    // Right may be null when both eyes are parts of the left picture. Stride is in bytes.
    void setPhoto(const void* l, int lw, int lh, int ls, const void* r, int rw, int rh, int rs) {
        upload(photo_[0], l, lw, lh, ls);
        shared_ = r == nullptr;
        if (r) upload(photo_[1], r, rw, rh, rs);
        else if (photo_[1]) { glDeleteTextures(1, &photo_[1]); photo_[1] = 0; }
    }
    void setPanel(const void* p, int w, int h, int stride) { upload(panel_, p, w, h, stride); }

    void setStrip(const void* p, int w, int h, int stride) { upload(strip_, p, w, h, stride); }

    // Turns the panel to where the head points, given the world-to-head rotation.
    static Mat4 facing(const Mat4& view, bool withPitch) {
        const float x = -view.m[2][0], y = -view.m[2][1], z = -view.m[2][2];
        const Mat4 turn = Mat4::yaw(atan2f(-x, -z));
        return withPitch ? turn * Mat4::pitch(asinf(std::max(-1.0f, std::min(1.0f, y)))) : turn;
    }

    // Where the user points: from the eyes along the line of sight, or from the remote in the hand.
    // All in the panel's own space, in metres.
    struct Pointer {
        bool remote = false, hits = false;
        float from[3] = {0, 0, 0}, to[3] = {0, 0, -1};
        float u = -1, v = -1;  // on the panel, 0 to 1 from its top left
    };

    // view: world-to-head rotation, or world-to-remote when remote is set.
    static Pointer point(const Mat4& view, const Mat4& panel, bool remote, bool leftHand) {
        Pointer p;
        p.remote = remote;
        if (remote) {
            // The remote knows its direction but not its place, so assume a hand in front of the hip.
            p.from[0] = leftHand ? -0.15f : 0.15f;
            p.from[1] = -0.3f;
            p.from[2] = -0.3f;
        }
        float d[3];
        for (int i = 0; i < 3; i++) {
            d[i] = 0;
            for (int k = 0; k < 3; k++) d[i] += panel.m[k][i] * -view.m[2][k];
        }
        float length = 1.2f;  // of a beam that goes past the panel
        if (d[2] < -0.05f) {
            const float t = (-kPanelDistance - p.from[2]) / d[2];
            const float x = p.from[0] + t * d[0], y = p.from[1] + t * d[1];
            p.u = 0.5f + 0.5f * x / kPanelHalfWidth;
            p.v = 0.5f - 0.5f * y / kPanelHalfHeight;
            p.hits = p.u >= 0 && p.u <= 1 && p.v >= 0 && p.v <= 1;
            if (p.hits || !remote) length = t;
        }
        for (int i = 0; i < 3; i++) p.to[i] = p.from[i] + length * d[i];
        return p;
    }

    // Draws into the bound framebuffer. panelTurn: direction in which the panel stands.
    void draw(int eye, int w, int h, const Mat4& projection, const Mat4& view, const Scene& s, const Mat4& panelTurn,
              const Pointer& pointer) {
        glViewport(0, 0, w, h);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_DEPTH_TEST);
        glDisable(GL_CULL_FACE);
        glClearColor(0, 0, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        // The outermost pixels stay black: the runtime smears them over everything beyond the image.
        glEnable(GL_SCISSOR_TEST);
        glScissor(1, 1, w - 2, h - 2);
        glEnable(GL_BLEND);
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
        glUseProgram(program_);
        glBindVertexArray(vao_);
        glActiveTexture(GL_TEXTURE0);
        const float side = eye == 0 ? 1.0f : -1.0f;
        if (s.hasPhoto > 0 && photo_[0]) {
            // No distance between the eyes here: the camera already put the depth into the photo.
            Mat4 model;
            const bool pano = s.panoWidth > 0;
            if (pano) model = Mat4::yaw(-side * s.shift);
            else model = Mat4::translation(side * s.shift, 0, -1) * Mat4::scale(s.halfWidth, s.halfHeight, 1);
            glUniform4f(uPano_, s.panoWidth, s.panoHeight, s.panoCenter, 0);
            glUniform1f(uEdge_, s.panoWidth > 6.2f ? 0 : 1);  // a full circle has no border
            quad(photo_[shared_ ? 0 : eye], projection * view * model, s.uv[eye], s.brightness);
        }
        const float all[4] = {0, 0, 1, 1};
        if (s.strip > 0 && strip_) {
            // At the distance of the captions, tilted to face the viewer.
            const Mat4 model = Mat4::pitch(-atanf(s.strip)) * Mat4::translation(0, 0, -kPanelDistance)
                    * Mat4::scale(kPanelDistance * 0.51f, kPanelDistance * 0.085f, 1);
            glUniform4f(uPano_, 0, 0, 0, 0);
            glUniform1f(uEdge_, 0);
            quad(strip_, projection * Mat4::translation(side * kEyeOffset, 0, 0) * view * model, all, 1);
        }
        if (s.panel > 0 && panel_) {
            const Mat4 model = panelTurn * Mat4::translation(0, 0, -kPanelDistance)
                    * Mat4::scale(kPanelHalfWidth, kPanelHalfHeight, 1);
            glUniform4f(uPano_, 0, 0, 0, 0);
            glUniform1f(uEdge_, 0);
            const Mat4 eyeSpace = projection * Mat4::translation(side * kEyeOffset, 0, 0);
            quad(panel_, eyeSpace * view * model, all, 1);
            if (s.panel > 1.5f) {
                const Mat4 space = eyeSpace * view * panelTurn;
                if (pointer.remote) {
                    glUniform1f(uEdge_, 1);
                    quad(white_, space * beam(pointer), all, 0.75f);
                    glUniform1f(uEdge_, 0);
                }
                if (pointer.hits || !pointer.remote) {
                    const Mat4 dot = Mat4::translation(pointer.to[0], pointer.to[1], pointer.to[2])
                            * Mat4::scale(0.016f, 0.016f, 1);
                    quad(dot_, space * dot, all, 1);
                }
            }
        }
        glBindVertexArray(0);
        glDisable(GL_SCISSOR_TEST);
        glDisable(GL_BLEND);
    }

private:
    static const int kGrid = 64;
    GLuint program_ = 0, vao_ = 0, photo_[2] = {0, 0}, panel_ = 0, strip_ = 0, dot_ = 0, white_ = 0;
    GLint uMvp_ = 0, uUv_ = 0, uPano_ = 0, uBrightness_ = 0, uEdge_ = 0;
    GLsizei indices_ = 0;
    bool shared_ = true;

    // A thin strip from the hand to the end of the pointer, turned to face the viewer at the origin.
    static Mat4 beam(const Pointer& p) {
        const float *a = p.from, *b = p.to;
        float side[3] = {a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0]};
        const float n = std::max(1e-4f, sqrtf(side[0] * side[0] + side[1] * side[1] + side[2] * side[2]));
        Mat4 m = Mat4::identity();
        for (int i = 0; i < 3; i++) {
            m.m[i][0] = side[i] / n * 0.003f;
            m.m[i][1] = (b[i] - a[i]) / 2;
            m.m[i][2] = 0;
            m.m[i][3] = (a[i] + b[i]) / 2;
        }
        return m;
    }

    static GLuint compile(GLenum type, const char* src) {
        const GLuint s = glCreateShader(type);
        glShaderSource(s, 1, &src, nullptr);
        glCompileShader(s);
        return s;
    }

    void quad(GLuint tex, const Mat4& mvp, const float* uv, float brightness) {
        glBindTexture(GL_TEXTURE_2D, tex);
        glUniformMatrix4fv(uMvp_, 1, GL_TRUE, &mvp.m[0][0]);
        glUniform4fv(uUv_, 1, uv);
        glUniform1f(uBrightness_, brightness);
        glDrawElements(GL_TRIANGLES, indices_, GL_UNSIGNED_SHORT, nullptr);
    }

    static void upload(GLuint& tex, const void* px, int w, int h, int stride) {
        // A new texture each time: storage sizes differ, and the old one may still be in use.
        if (tex) glDeleteTextures(1, &tex);
        glGenTextures(1, &tex);
        glBindTexture(GL_TEXTURE_2D, tex);
        glPixelStorei(GL_UNPACK_ALIGNMENT, 4);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, stride / 4);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, px);
        glPixelStorei(GL_UNPACK_ROW_LENGTH, 0);
        glGenerateMipmap(GL_TEXTURE_2D);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
        float most = 0;
        glGetFloatv(0x84FF /* GL_MAX_TEXTURE_MAX_ANISOTROPY_EXT */, &most);
        if (glGetError() == GL_NO_ERROR && most > 1) glTexParameterf(GL_TEXTURE_2D, 0x84FE, std::min(most, 4.0f));
    }
};
