#pragma once
// The parts of the backend that differ between Linux (Xlib, dlopen) and
// Windows (Win32 surface, LoadLibrary, runtime Vulkan and GL entry points).
#include "vk.hpp"
#include <cstdint>

#ifdef _WIN32
// opengl32.dll exports only OpenGL 1.1. Newer entry points belong to the context.
#define CESIUM_GL_FUNCTIONS(X) \
    X(PFNGLACTIVETEXTUREPROC, glActiveTexture) X(PFNGLCLIENTACTIVETEXTUREPROC, glClientActiveTexture) \
    X(PFNGLBINDBUFFERPROC, glBindBuffer) X(PFNGLGETBUFFERPARAMETERIVPROC, glGetBufferParameteriv) \
    X(PFNGLGETBUFFERSUBDATAPROC, glGetBufferSubData) X(PFNGLGETUNIFORMFVPROC, glGetUniformfv) \
    X(PFNGLGETUNIFORMIVPROC, glGetUniformiv)
#define CESIUM_GL_DECLARE(type, name) extern type cesium_##name;
CESIUM_GL_FUNCTIONS(CESIUM_GL_DECLARE)
#undef CESIUM_GL_DECLARE
#define glActiveTexture cesium_glActiveTexture
#define glClientActiveTexture cesium_glClientActiveTexture
#define glBindBuffer cesium_glBindBuffer
#define glGetBufferParameteriv cesium_glGetBufferParameteriv
#define glGetBufferSubData cesium_glGetBufferSubData
#define glGetUniformfv cesium_glGetUniformfv
#define glGetUniformiv cesium_glGetUniformiv
#endif

namespace terrain {
namespace platform {
extern const char *const surfaceExtension;
// Windows resolves the loader and its entry points here. Linux links them.
void loadVulkan();
void loadInstance(VkInstance instance);
void loadDevice(VkDevice device);
// Needs the game's GL context to be current.
void loadGL();
// display is the X11 Display* or the window's HINSTANCE; window the X11 Window or HWND.
VkSurfaceKHR createSurface(VkInstance instance, uint64_t display, uint64_t window);
void *openLibrary(const char *path);
void *symbol(void *library, const char *name);
void closeLibrary(void *library);
} // namespace platform
} // namespace terrain
