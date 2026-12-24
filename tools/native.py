"""Compile C++ into shared libraries, reusing objects whose preprocessed source is unchanged."""
from concurrent.futures import ThreadPoolExecutor
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import time

CACHE = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")).resolve() / "cesium" / "objects"
JOBS = min(4, os.cpu_count() or 1)
KEEP_DAYS = 14


def identity(cxx):
    """The compiler and the Nix wrapper settings that affect generated code."""
    path = os.path.realpath(shutil.which(str(cxx)) or str(cxx))
    version = subprocess.run([str(cxx), "-v"], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, check=True).stdout
    env = sorted(k + "=" + v for k, v in os.environ.items() if k.startswith(("NIX_CFLAGS", "NIX_HARDENING")))
    return "\0".join([path, *env]).encode() + version


def compile_object(cxx, compiler, flags, source, work):
    # The key covers every header and macro through the preprocessed text. Line markers name
    # the temporary header directory, so they are left out of the key.
    text = work / (source.stem + ".ii")
    subprocess.run([str(cxx), *flags, "-E", str(source), "-o", str(text)], check=True)
    options = [flag for flag in flags if not flag.startswith("-I")]
    key = hashlib.sha256(compiler + "\0".join(options).encode() + b"\0")
    key.update(re.sub(rb"(?m)^# \d+ .*\n", b"", text.read_bytes()))
    saved = CACHE / (key.hexdigest() + ".o")
    if saved.is_file():
        os.utime(saved)
        return saved
    # Compiling the text that was hashed keeps an edit made during the build out of the cache.
    output = work / (source.stem + ".o")
    result = subprocess.run([str(cxx), *flags, "-c", str(text), "-o", str(output)], stderr=subprocess.PIPE)
    sys.stderr.write(result.stderr.decode(errors="replace"))
    result.check_returncode()
    if result.stderr:
        return output  # Not saved, so the warning is shown again by the next build.
    with tempfile.NamedTemporaryFile(dir=CACHE, delete=False) as stream:
        stream.write(output.read_bytes())
    os.replace(stream.name, saved)
    return saved


def build_library(cxx, flags, sources, target, *link):
    CACHE.mkdir(parents=True, exist_ok=True)
    for old in CACHE.iterdir():
        if time.time() - old.stat().st_mtime > KEEP_DAYS * 86400:
            old.unlink(missing_ok=True)
    compiler = identity(cxx)
    with tempfile.TemporaryDirectory(dir=target.parent) as work, ThreadPoolExecutor(JOBS) as pool:
        objects = list(pool.map(lambda source: compile_object(cxx, compiler, flags, Path(source), Path(work)), sources))
        subprocess.run([str(cxx), *flags, "-shared", *map(str, objects), *link, "-o", str(target)], check=True)
