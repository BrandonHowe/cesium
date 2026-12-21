#ifdef _WIN32
#include "backend.hpp"
#include <cstdio>

#define CESIUM_VK_DEFINE(name) PFN_##name name;
CESIUM_VK_INSTANCE_FUNCTIONS(CESIUM_VK_DEFINE)
CESIUM_VK_DEVICE_FUNCTIONS(CESIUM_VK_DEFINE)
#undef CESIUM_VK_DEFINE
PFN_vkCreateInstance vkCreateInstance;
#define CESIUM_GL_DEFINE(type, name) type cesium_##name;
CESIUM_GL_FUNCTIONS(CESIUM_GL_DEFINE)
#undef CESIUM_GL_DEFINE

namespace terrain {
namespace platform {
namespace {
HMODULE vulkanLibrary;
PFN_vkGetInstanceProcAddr instanceProc;

template<class T> T entry(FARPROC address) { return reinterpret_cast<T>(reinterpret_cast<void (*)()>(address)); }

std::string lastError() {
    DWORD code = GetLastError();
    char text[256];
    if (!FormatMessageA(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS, nullptr, code, 0,
                        text, sizeof text, nullptr))
        std::snprintf(text, sizeof text, "error %lu", static_cast<unsigned long>(code));
    return text;
}
}

const char *const surfaceExtension = VK_KHR_WIN32_SURFACE_EXTENSION_NAME;

void loadVulkan() {
    // The loader is a system DLL. Don't pick up a stray copy from the game directory.
    if (!vulkanLibrary) vulkanLibrary = LoadLibraryExW(L"vulkan-1.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!vulkanLibrary) vulkanLibrary = LoadLibraryW(L"vulkan-1.dll");
    if (!vulkanLibrary) throw std::runtime_error("No Vulkan loader (vulkan-1.dll): " + lastError());
    instanceProc = entry<PFN_vkGetInstanceProcAddr>(GetProcAddress(vulkanLibrary, "vkGetInstanceProcAddr"));
    require(instanceProc, "Incomplete Vulkan loader");
    vkCreateInstance = reinterpret_cast<PFN_vkCreateInstance>(instanceProc(nullptr, "vkCreateInstance"));
    require(vkCreateInstance, "Incomplete Vulkan loader");
}

// Loader trampolines for the device commands keep cleanup safe if loadDevice fails.
void loadInstance(VkInstance instance) {
#define CESIUM_VK_LOAD(name) \
    name = reinterpret_cast<PFN_##name>(instanceProc(instance, #name)); \
    require(name, "Vulkan loader lacks " #name);
    CESIUM_VK_INSTANCE_FUNCTIONS(CESIUM_VK_LOAD)
#undef CESIUM_VK_LOAD
#define CESIUM_VK_LOAD(name) name = reinterpret_cast<PFN_##name>(instanceProc(instance, #name));
    CESIUM_VK_DEVICE_FUNCTIONS(CESIUM_VK_LOAD)
#undef CESIUM_VK_LOAD
}

void loadDevice(VkDevice device) {
#define CESIUM_VK_LOAD(name) \
    if (auto address = vkGetDeviceProcAddr(device, #name)) name = reinterpret_cast<PFN_##name>(address); \
    require(name, "Vulkan device lacks " #name);
    CESIUM_VK_DEVICE_FUNCTIONS(CESIUM_VK_LOAD)
#undef CESIUM_VK_LOAD
}

void loadGL() {
    // Some drivers return small integers instead of null for a missing function.
#define CESIUM_GL_LOAD(type, name) { \
        auto address = reinterpret_cast<intptr_t>(wglGetProcAddress(#name)); \
        require(address > 3 && address != -1, "OpenGL lacks " #name); \
        cesium_##name = reinterpret_cast<type>(address); }
    CESIUM_GL_FUNCTIONS(CESIUM_GL_LOAD)
#undef CESIUM_GL_LOAD
}

VkSurfaceKHR createSurface(VkInstance instance, uint64_t display, uint64_t window) {
    require(window, "No LWJGL Win32 window");
    VkWin32SurfaceCreateInfoKHR spec{VK_STRUCTURE_TYPE_WIN32_SURFACE_CREATE_INFO_KHR};
    spec.hinstance = display ? reinterpret_cast<HINSTANCE>(uintptr_t(display)) : GetModuleHandleW(nullptr);
    spec.hwnd = reinterpret_cast<HWND>(uintptr_t(window));
    VkSurfaceKHR surface{};
    VK(vkCreateWin32SurfaceKHR(instance, &spec, nullptr, &surface));
    return surface;
}

void *openLibrary(const char *path) {
    // Java passes UTF-8. The temporary directory may contain any user name.
    int length = MultiByteToWideChar(CP_UTF8, 0, path, -1, nullptr, 0);
    require(length > 0, "Invalid shaderc path");
    std::wstring wide(size_t(length), L'\0');
    MultiByteToWideChar(CP_UTF8, 0, path, -1, &wide[0], length);
    HMODULE library = LoadLibraryExW(wide.c_str(), nullptr, LOAD_WITH_ALTERED_SEARCH_PATH);
    if (!library) throw std::runtime_error("Cannot load shaderc: " + lastError());
    return reinterpret_cast<void *>(library);
}

void *symbol(void *library, const char *name) {
    return entry<void *>(GetProcAddress(reinterpret_cast<HMODULE>(library), name));
}

void closeLibrary(void *library) { FreeLibrary(reinterpret_cast<HMODULE>(library)); }
} // namespace platform
} // namespace terrain
#endif
