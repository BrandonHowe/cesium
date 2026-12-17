#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
if [[ -z "${JAVA_HOME:-}" ]]; then
    JAVA_HOME=$(nix-build '<nixpkgs>' -A jdk8 --no-out-link)
fi
mkdir -p build/{classes,include}
"$JAVA_HOME/bin/javac" -h build/include -d build/classes java/terrain/Section.java tests/SectionTest.java
"${CXX:-g++}" -std=c++17 -O2 -Wall -Wextra -fPIC -shared \
    -Ibuild/include -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    native/section.cpp -o build/libterrain.so
"$JAVA_HOME/bin/java" -Xcheck:jni -Djava.library.path="$PWD/build" -cp build/classes SectionTest
