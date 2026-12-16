#!/usr/bin/env bash
#
# Builds HotSpot's disassembler plugin from OpenJDK's LLVM backend against a local LLVM, so that
# -XX:CompileCommand=print and -XX:+PrintAssembly decode instructions instead of printing raw words.
# Checks the library on the given JDK and prints the directory that holds it.
#
# usage: build-hsdis.sh <java-home> <out-dir> [openjdk-ref, default master]
set -euo pipefail

home=${1:?usage: build-hsdis.sh <java-home> <out-dir> [openjdk-ref]}
out=${2:?usage: build-hsdis.sh <java-home> <out-dir> [openjdk-ref]}
ref=${3:-master}

llvm_config=$(command -v llvm-config || true)
if [ -z "$llvm_config" ] && command -v brew > /dev/null; then
  llvm_config="$(brew --prefix llvm)/bin/llvm-config"
fi
[ -x "$llvm_config" ] || { echo "llvm-config not found; install LLVM" >&2; exit 1; }
cxx="$("$llvm_config" --bindir)/clang++"

case "$(uname -s)" in
  Darwin) triple_os=apple-darwin; ext=dylib; jni_os=darwin ;;
  Linux) triple_os=pc-linux-gnu; ext=so; jni_os=linux ;;
  *) echo "unsupported OS: $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
  # LLVM's aarch64 baseline lacks the atomics of ARMv8.1, which C2 uses, and prints them as blanks
  arm64|aarch64) cpu=arm64e; lib_arch=aarch64 ;;
  x86_64|amd64) cpu=x86_64; lib_arch=amd64 ;;
  *) echo "unsupported CPU: $(uname -m)" >&2; exit 1 ;;
esac

mkdir -p "$out/src"
for f in hsdis.h llvm/hsdis-llvm.cpp; do
  curl -fsSL -o "$out/src/${f##*/}" "https://raw.githubusercontent.com/openjdk/jdk/$ref/src/utils/hsdis/$f"
done

lib="$out/hsdis-$lib_arch.$ext"
# shellcheck disable=SC2046  # llvm-config prints several flags
"$cxx" -std=c++17 -O2 -shared -fPIC "-DLLVM_DEFAULT_TRIPLET=\"$cpu-$triple_os\"" \
  -I"$out/src" -I"$home/include" -I"$home/include/$jni_os" $("$llvm_config" --cflags) \
  "$out/src/hsdis-llvm.cpp" -o "$lib" \
  -L"$("$llvm_config" --libdir)" -lLLVM -Wl,-rpath,"$("$llvm_config" --libdir)"

# The VM also searches <java-home>/lib; a library path reaches it only when java is run directly,
# since macOS removes DYLD_* variables when it starts /bin/sh, /usr/bin/env or ./gradlew.
check=$(DYLD_LIBRARY_PATH="$out" LD_LIBRARY_PATH="$out" "$home/bin/java" \
  -XX:+UnlockDiagnosticVMOptions -XX:+PrintStubCode -version 2>&1 || true)
if grep -q 'Loading hsdis library failed' <<< "$check" || ! grep -qE '^ +0x[0-9a-f]+:[[:space:]]+[a-z]' <<< "$check"; then
  echo "built $lib, but $home did not decode with it" >&2
  exit 1
fi
echo "$out"
