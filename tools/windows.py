"""Cross-compile the Windows x86-64 natives with MinGW-w64."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import zipfile

from native import build_library

TRIPLE = "x86_64-w64-mingw32"
# Matches the OpenJDK Windows header. A Linux jni_md.h would neither export
# the JNI functions nor keep jint 32-bit, as Windows long is.
JNI_MD = """#ifndef _JAVASOFT_JNI_MD_H_
#define _JAVASOFT_JNI_MD_H_
#define JNIEXPORT __declspec(dllexport)
#define JNIIMPORT __declspec(dllimport)
#define JNICALL __stdcall
typedef long jint;
typedef __int64 jlong;
typedef signed char jbyte;
#endif
"""
# No MinGW runtime DLLs. The libraries import only system DLLs.
SYSTEM = {"kernel32.dll", "msvcrt.dll", "ntdll.dll", "opengl32.dll"}
STATIC = ["-static", "-static-libgcc", "-static-libstdc++", "-s", "-Wl,--exclude-all-symbols,--exclude-libs,ALL"]


def nix(attrs, required):
    # Without --windows, never start a source build of a cross compiler.
    cmd = ["nix-build", "<nixpkgs>", "--no-out-link"] + ([] if required else ["--max-jobs", "0"])
    for attr in attrs:
        cmd.extend(["-A", attr])
    result = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    return [Path(p) for p in result.stdout.split()] if result.returncode == 0 else None


def toolchain(required):
    """Returns (g++, extra flags) or None. MINGW_CXX overrides discovery."""
    cxx = os.environ.get("MINGW_CXX") or shutil.which(TRIPLE + "-g++")
    flags = []
    if not cxx and shutil.which("nix-build"):
        for cross in ("mingw-msvcrt-x86_64", "mingwW64"):
            paths = nix(["pkgsCross.%s.buildPackages.gcc" % cross], required)
            if paths:
                cxx = str(paths[0] / "bin" / (TRIPLE + "-g++"))
                break
        if cxx and b"Thread model: mcf" in subprocess.run([cxx, "-v"], stderr=subprocess.PIPE).stderr:
            # GCC's mcf thread model needs the mcfgthread headers and static library.
            threads = nix(["pkgsCross.%s.windows.mcfgthreads" % cross,
                           "pkgsCross.%s.windows.mcfgthreads.dev" % cross], required)
            if not threads:
                return None
            flags = ["-I" + str(p / "include") for p in threads if (p / "include").is_dir()]
            flags += ["-L" + str(p / "lib") for p in threads if (p / "lib").is_dir()]
    if not cxx or not Path(cxx).exists() and not shutil.which(cxx):
        return None
    return cxx, flags


def headers(root, jdk):
    """Windows JNI and Vulkan headers. Some JDKs keep a Linux jni_md.h next to jni.h, so copy jni.h."""
    (root / "win32").mkdir(exist_ok=True)
    (root / "win32/jni_md.h").write_text(JNI_MD)
    shutil.copyfile(jdk / "include/jni.h", root / "win32/jni.h")
    if (root / "win32/vulkan").is_dir():
        return
    include = None
    if shutil.which("nix-build"):
        found = nix(["vulkan-headers"], True)
        include = found[0] / "include" if found else None
    if include is None:
        include = Path(subprocess.check_output(["pkg-config", "--variable=includedir", "vulkan"], text=True).strip())
    for folder in ("vulkan", "vk_video"):
        if (include / folder).is_dir():
            shutil.copytree(include / folder, root / "win32" / folder)


def compile_library(cxx, flags, sources, target, headers_dir, *options):
    # PE exports only the dllexport JNI entry points, not every global as with -fvisibility.
    includes = [flag for flag in flags if flag.startswith("-I")]
    build_library(cxx, ["-std=c++17", "-O3", "-Wall", "-Wextra", *options,
                        "-I" + str(headers_dir / "win32"), "-I" + str(headers_dir), *includes],
                  sources, target, *flags, *STATIC)


def verify(cxx, target, header):
    """Only system imports, and exactly the JNI functions that javac -h declared."""
    objdump = shutil.which(str(Path(cxx).with_name(Path(cxx).name.replace("g++", "objdump")))) \
        or shutil.which(TRIPLE + "-objdump")
    if not objdump:
        print("Warning: no MinGW objdump, not checking", target.name, flush=True)
        return
    dump = subprocess.check_output([objdump, "-p", str(target)], text=True)
    imports = {name.lower() for name in re.findall(r"DLL Name: (\S+)", dump)}
    table = dump.split("[Ordinal/Name Pointer] Table", 1)[-1].split("\n\n", 1)[0]
    exports = set(re.findall(r"^\s*\[.*\s(\S+)$", table, re.M))
    declared = set(re.findall(r"JNIEXPORT [^\n]*\n?\s*JNICALL (Java_\w+)", header.read_text()))
    if not imports <= SYSTEM or exports != declared:
        raise SystemExit("%s: imports %s, exports %s, missing %s" % (
            target.name, sorted(imports - SYSTEM), sorted(exports - declared), sorted(declared - exports)))


def build_terrain(chain, root, headers_dir, jdk, target):
    cxx, flags = chain
    headers(headers_dir, jdk)
    target.parent.mkdir(parents=True, exist_ok=True)
    compile_library(cxx, flags + ["-lopengl32"], [root / "native/terrain.cpp", root / "native/walk.cpp"],
                    target, headers_dir, "-fno-exceptions", "-fno-rtti")
    verify(cxx, target, headers_dir / "terrain_client_NativeBridge.h")


def build_vulkan(chain, root, headers_dir, jdk, target, files):
    """Shaders were already compiled to headers by the Linux backend build."""
    cxx, flags = chain
    headers(headers_dir, jdk)
    compile_library(cxx, flags + ["-lopengl32"], sorted((root / "native/vulkan").glob("*.cpp")), target,
                    headers_dir, "-fno-rtti", "-Wno-missing-field-initializers")
    verify(cxx, target, headers_dir / "terrain_vulkan_Vulkan.h")
    with zipfile.ZipFile(files["lwjgl-shaderc-3.3.6-natives-windows.jar"]) as z:
        target.with_name("shaderc.dll").write_bytes(z.read("windows/x64/org/lwjgl/shaderc/shaderc.dll"))
