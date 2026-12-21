#ifndef _WIN32
#include "backend.hpp"
#include <dlfcn.h>

namespace terrain {
namespace platform {
const char *const surfaceExtension = VK_KHR_XLIB_SURFACE_EXTENSION_NAME;

void loadVulkan() {}
void loadInstance(VkInstance) {}
void loadDevice(VkDevice) {}
void loadGL() {}

VkSurfaceKHR createSurface(VkInstance instance, uint64_t display, uint64_t window) {
    require(display && window, "No LWJGL X11 window");
    VkXlibSurfaceCreateInfoKHR spec{VK_STRUCTURE_TYPE_XLIB_SURFACE_CREATE_INFO_KHR};
    spec.dpy = reinterpret_cast<Display *>(uintptr_t(display));
    spec.window = Window(window);
    VkSurfaceKHR surface{};
    VK(vkCreateXlibSurfaceKHR(instance, &spec, nullptr, &surface));
    return surface;
}

void *openLibrary(const char *path) {
    void *library = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!library) throw std::runtime_error(std::string("Cannot load shaderc: ") + dlerror());
    return library;
}

void *symbol(void *library, const char *name) { return dlsym(library, name); }

void closeLibrary(void *library) { dlclose(library); }
} // namespace platform
} // namespace terrain
#endif
