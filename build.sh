#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
sdk=${ANDROID_HOME:-${TERMUX_HOME:-$HOME}/android-sdk/android-sdk}
bt="$sdk/build-tools/35.0.0"
jar="$sdk/platforms/android-34/android.jar"
payload=${MEMORY_PAYLOAD:-payload}
[[ -f core/src/ontology.rs ]] || { echo "Run bash prepare-core.sh first" >&2; exit 1; }
base="$HOME/.local/share/mem0ri4n-android/builds"
mkdir -p "$base"
work=$(mktemp -d "$base/apk.XXXXXXXX")
echo "$work"
lib="$work/package/lib/arm64-v8a"
assets="$work/package/assets"
mkdir -p "$lib" "$assets" "$work/classes" "$work/src"
python3 -I scripts/package.py "$payload" --work "$work"
python3 -I memory/deployment.py "$work"
"$bt/aapt2" compile --dir res -o "$work/res.zip"
"$bt/aapt2" link -I "$jar" --manifest "$work/AndroidManifest.xml" "$work/res.zip" -o "$work/base.apk"
javac -source 1.8 -target 1.8 -bootclasspath "$jar:$bt/core-lambda-stubs.jar" -d "$work/classes" "$work"/src/*.java
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 29 --lib "$jar" --output "$work/package" $(find "$work/classes" -name '*.class')
export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$HOME/.cache/mem0ri4n-android}"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=clang CC_aarch64_linux_android=clang AR_aarch64_linux_android=llvm-ar CFLAGS_aarch64_linux_android=--target=aarch64-linux-android24
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-C link-arg=-fno-termux-rpath -C link-arg=-Wl,-z,max-page-size=16384 --remap-path-prefix=$HOME=/builder --remap-path-prefix=$(dirname "$PWD")=/src"
native() {
  cargo build --locked --target aarch64-linux-android --release -j "${CARGO_BUILD_JOBS:-2}" --manifest-path "$1/Cargo.toml" --bin "$2"
  cp "$CARGO_TARGET_DIR/aarch64-linux-android/release/$2" "$lib/lib$3.so"
}
native memory memory engine
LC_ALL=C grep -aFq 'http://127.0.0.1:17301' "$lib/libengine.so" || { echo 'Unexpected memory port' >&2; exit 1; }
native core mem0ri4n mem0ri4n
python3 -I scripts/notices.py "$assets/NOTICE.txt"
if [[ ! -d "$payload/cpu" ]]; then
  cp "$payload/libllama.so" "$lib/libcpu.so"
fi
if [[ -d "$payload/snapdragon" ]]; then
  for name in fast ggml-base ggml-cpu ggml-hexagon ggml-htp-v81 ggml-opencl ggml-rpc ggml llama-common llama-server-impl llama mtmd; do
    cp "$payload/snapdragon/lib$name.so" "$lib/"
  done
fi
python3 -I graph.py "$assets/graph.html"
cp "$payload/nomic-q8.gguf" "$assets"
if [[ -n ${NANO_SERVER_APK:-} ]]; then
  java -jar "$bt/lib/apksigner.jar" verify --print-certs "$NANO_SERVER_APK" |
    python3 -c 'import re,sys
cert,=re.findall(r"^Signer #1 certificate SHA-256 digest: ([0-9a-f]{64})$",sys.stdin.read(),re.M)
sys.stdout.buffer.write(bytes.fromhex(cert))' >"$assets/nanoSigner"
fi
(cd "$work/package" && zip -q -0 -r "$work/base.apk" .)
"$bt/zipalign" -f -P 16 4 "$work/base.apk" "$work/aligned.apk"
out=${APK_OUTPUT_DIR:-"$work"}
mkdir -p "$out"
if [[ -n ${MEMORY_SIGNING_DIR:-} ]]; then
  java -jar "$bt/lib/apksigner.jar" sign --ks "$MEMORY_SIGNING_DIR/release.p12" --ks-pass "file:$MEMORY_SIGNING_DIR/pass" --out "$work/signed.apk" "$work/aligned.apk"
  java -jar "$bt/lib/apksigner.jar" verify --verbose "$work/signed.apk"
  dest="$out/mem0ri4n.apk"
  candidate="$work/signed.apk"
else
  dest="$out/mem0ri4n-unsigned.apk"
  candidate="$work/aligned.apk"
fi
"$bt/zipalign" -c -P 16 4 "$candidate"
python3 -I scripts/package.py "$payload" --apk "$candidate" --work "$work"
cp "$candidate" "$dest"
sha256sum "$dest"
