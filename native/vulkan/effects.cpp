#include "backend.hpp"
#include <shaderc/shaderc.h>
#include <dlfcn.h>

namespace terrain {
namespace {
template<typename T> T symbol(void *library, const char *name) {
    auto ptr = reinterpret_cast<T>(dlsym(library, name));
    require(ptr, "Incomplete shaderc library");
    return ptr;
}
}

void Renderer::compiler(const char *path) {
    if (compilerLibrary) return;
    compilerLibrary = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!compilerLibrary) throw std::runtime_error(std::string("Cannot load shaderc: ") + dlerror());
}

void Renderer::compile(GLuint id, const char *v, const char *f, const GLint *locations, const GLint *samplers) {
    require(id && compilerLibrary && !programs.count(id), "Bad screen-effect program");
#define API(name) auto name = symbol<decltype(&::shaderc_##name)>(compilerLibrary, "shaderc_" #name)
    API(compiler_initialize);
    API(compiler_release);
    API(compile_into_spv);
    API(result_get_compilation_status);
    API(result_get_error_message);
    API(result_get_length);
    API(result_get_bytes);
    API(result_release);
#undef API
    auto compiler = compiler_initialize();
    require(compiler, "Cannot initialize shaderc");
    auto module = [&](const char *text, shaderc_shader_kind kind, const char *label, VkShaderModule *handle) {
        auto data = compile_into_spv(compiler, text, std::strlen(text), kind, label, "main", nullptr);
        require(data, "No compiler result");
        if (result_get_compilation_status(data) != shaderc_compilation_status_success) {
            std::string message = result_get_error_message(data);
            result_release(data);
            throw std::runtime_error("Cannot translate screen effect: " + message);
        }
        VkShaderModuleCreateInfo info{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO};
        info.codeSize = result_get_length(data);
        info.pCode = reinterpret_cast<const uint32_t *>(result_get_bytes(data));
        VkResult code = vkCreateShaderModule(device, &info, nullptr, handle);
        result_release(data);
        check(code, "Creating screen effect");
    };
    Program result{};
    try {
        module(v, shaderc_vertex_shader, "effect.vert", &result.vertex);
        module(f, shaderc_fragment_shader, "effect.frag", &result.fragment);
        std::copy(locations, locations + 26, result.uniforms);
        std::copy(samplers, samplers + 2, result.samplers);
        programs.emplace(id, result);
    } catch (...) {
        vkDestroyShaderModule(device, result.vertex, nullptr);
        vkDestroyShaderModule(device, result.fragment, nullptr);
        compiler_release(compiler);
        throw;
    }
    compiler_release(compiler);
    std::fprintf(stderr, "[TerrainVK] compiled screen effect %u\n", id);
}

void Renderer::releaseProgram(GLuint id) {
    auto it = programs.find(id);
    if (it == programs.end()) return;
    begin();
    if (id == program) useProgram(0);
    for (auto i = pipelines.begin(); i != pipelines.end();) {
        if (i->first.program != id) {
            ++i;
            continue;
        }
        frame->garbage.push_back([this, old = i->second] { vkDestroyPipeline(device, old, nullptr); });
        i = pipelines.erase(i);
    }
    vkDestroyShaderModule(device, it->second.vertex, nullptr);
    vkDestroyShaderModule(device, it->second.fragment, nullptr);
    programs.erase(it);
}

void Renderer::closeCompiler() {
    for (const auto &entry : programs) {
        vkDestroyShaderModule(device, entry.second.vertex, nullptr);
        vkDestroyShaderModule(device, entry.second.fragment, nullptr);
    }
    programs.clear();
    if (compilerLibrary) dlclose(compilerLibrary);
    compilerLibrary = nullptr;
}
} // namespace terrain
