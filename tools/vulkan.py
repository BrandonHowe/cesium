"""Build the optional Linux Vulkan backend and compile shaders offline."""
import functools
import os
from pathlib import Path
import shlex
import shutil
import subprocess
import zipfile

from native import build_library


@functools.cache  # The build and the tests both need these, and each Nix lookup takes seconds.
def packages():
    attrs = ("vulkan-headers", "vulkan-loader", "libglvnd.dev", "libglvnd", "libx11.dev",
             "libx11", "xorgproto", "glslang")
    if shutil.which("nix-build"):
        cmd = ["nix-build", "<nixpkgs>", "--no-out-link"]
        for attr in attrs:
            cmd.extend(["-A", attr])
        paths = [Path(p) for p in subprocess.check_output(cmd, text=True).splitlines()]
        args = ["-I" + str(p / "include") for p in paths if (p / "include").is_dir()]
        args += ["-L" + str(p / "lib") for p in paths if (p / "lib").is_dir()]
        compiler = next(p / "bin/glslangValidator" for p in paths if (p / "bin/glslangValidator").exists())
        return compiler, args + ["-lvulkan", "-lGL", "-lX11"]
    flags = subprocess.check_output(["pkg-config", "--cflags", "--libs", "x11", "gl", "vulkan"], text=True)
    return "glslangValidator", shlex.split(flags)


def shader_compiler(files, headers, classes):
    """The runtime compiler only sees shader text loaded by the game."""
    notices = classes / "META-INF/licenses"
    notices.mkdir(parents=True)
    (headers / "shaderc").mkdir()
    for name, path in files.items():
        if name.endswith(".h"):
            shutil.copyfile(path, headers / "shaderc" / name[len("shaderc-"):])
        elif name.endswith("-license.txt"):
            shutil.copyfile(path, notices / name)
        elif name.endswith(".jar"):
            with zipfile.ZipFile(path) as z:
                lib = z.read("linux/x64/org/lwjgl/shaderc/libshaderc.so")
                (classes / "natives/linux-x86_64/libshaderc.so").write_bytes(lib)


def compile_backend(root, headers, jdk, target):
    folder = root / "native/vulkan"
    compiler, flags = packages()
    for source in ("fixed.vert", "packed.vert", "fixed.frag",
                   "entity.vert", "entity.frag", "entity_fixed.frag",
                   "clear.vert", "clear.frag"):
        stage = (source[6:] if source.startswith("fixed.") else source).replace(".", "_")
        binary = headers / (stage + ".spv")
        defines = []
        if source == "packed.vert":
            source = "fixed.vert"
            defines = ["-DPACKED=1"]
        elif source == "entity_fixed.frag":
            source = "entity.frag"
            defines = ["-DFIXED_MATERIALS=512"]
        subprocess.run([compiler, "--quiet", "--target-env", "vulkan1.2", "-V",
                        *defines, str(folder / source), "-o", str(binary)], check=True)
        words = binary.read_bytes()
        assert len(words) % 4 == 0
        code = ",".join(hex(int.from_bytes(words[i:i+4], "little")) for i in range(0, len(words), 4))
        (headers / (stage + ".inc")).write_text("static const uint32_t " + stage + "Code[] = {" + code + "};\n")
    includes = [flag for flag in flags if flag.startswith("-I")]
    build_library(os.environ.get("CXX", "g++"),
                  ["-std=c++17", "-O3", "-fPIC", "-pthread",
                   "-fvisibility=hidden", "-fvisibility-inlines-hidden", "-fno-rtti",
                   "-Wall", "-Wextra", "-Wno-missing-field-initializers",
                   "-I" + str(headers), "-I" + str(jdk / "include"), "-I" + str(jdk / "include/linux"), *includes],
                  sorted(folder.glob("*.cpp")), target, "-Wl,-z,defs", "-Wl,--as-needed", *flags, "-ldl")
    if Path("/nix/store").is_dir():
        patch = shutil.which("patchelf") or next(Path("/nix/store").glob("*-patchelf-*/bin/patchelf"), None)
        if patch:
            subprocess.run([str(patch), "--remove-rpath", str(target)], check=True)
