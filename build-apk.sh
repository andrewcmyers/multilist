#!/usr/bin/env bash
set -euo pipefail

usage() {
    printf 'Usage: %s [--core-built] [VERSION_CODE VERSION_NAME]\n' "${0##*/}"
    printf 'Example: %s 10 1.0.9\n' "${0##*/}"
    printf 'Without a version, use multilist.versionCode and multilist.versionName from gradle.properties.\n'
    printf 'With --core-built, use the core that Gradle has already built instead of building it.\n'
}

fail() {
    printf 'Error: %s\n' "$*" >&2
    exit 1
}

if [[ "${1:-}" == "--help" ]]; then
    usage
    exit 0
fi
build_core=true
if [[ "${1:-}" == "--core-built" ]]; then
    build_core=false
    shift
fi
cd -- "$(dirname -- "${BASH_SOURCE[0]}")"
if [[ $# -eq 2 ]]; then
    version_code=$1
    version_name=$2
elif [[ $# -eq 0 ]]; then
    version_code=$(sed -n 's/^multilist\.versionCode=//p' gradle.properties)
    version_name=$(sed -n 's/^multilist\.versionName=//p' gradle.properties)
else
    usage >&2
    exit 2
fi
[[ "$version_code" =~ ^[1-9][0-9]*$ ]] || fail "VERSION_CODE must be a positive integer."
[[ "$version_name" =~ ^[[:alnum:]][[:alnum:]._-]*$ ]] || fail "VERSION_NAME must be safe to use in a filename."

sdk_dir=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-"$HOME/Library/Android/sdk"}}
build_tools="$sdk_dir/build-tools/${ANDROID_BUILD_TOOLS_VERSION:-37.0.0}"
platform=$(sed -n 's/^target=//p' project.properties)
android_jar="$sdk_dir/platforms/$platform/android.jar"
signing_dir=${MULTILIST_SIGNING_DIR:-"$HOME/.android/multilist-local-signing"}
keystore="$signing_dir/multilist-local.p12"
password_file="$signing_dir/password"
output_path="build/MultiLists-$version_name-$version_code.apk"

for command in javac jar zip; do
    command -v "$command" >/dev/null || fail "$command is required on PATH."
done
for tool in aapt2 d8 zipalign apksigner; do
    [[ -x "$build_tools/$tool" ]] || fail "Cannot find $tool in $build_tools."
done
[[ -r "$android_jar" ]] || fail "Cannot find $android_jar. Install the SDK platform from project.properties."
[[ -f "$keystore" && -r "$keystore" ]] || fail "Cannot read the signing keystore at $keystore."
[[ -f "$password_file" && -r "$password_file" ]] || fail "Cannot read the signing password file at $password_file."

if $build_core; then
    ./gradlew --quiet :core:androidLibs || fail "Could not build the shared core."
fi
libraries=(core/build/android-libs/*.jar)
classpath="$android_jar"
for library in "${libraries[@]}"; do classpath+=":$library"; done

stage=$(mktemp -d "${TMPDIR:-/tmp}/multilist-apk.XXXXXX")
trap 'rm -rf -- "$stage"' EXIT
mkdir -p "$stage/classes" "$stage/dex" build

sources=()
while IFS= read -r -d '' source; do
    sources+=("$source")
done < <(find src -type f -name '*.java' -print0)

"$build_tools/aapt2" compile --dir res -o "$stage/resources.zip"
"$build_tools/aapt2" link -I "$android_jar" --manifest AndroidManifest.xml \
    --replace-version --version-code "$version_code" --version-name "$version_name" \
    -o "$stage/unsigned.apk" "$stage/resources.zip"

javac --release 8 -Xlint:-options -cp "$classpath" -d "$stage/classes" "${sources[@]}"
jar cf "$stage/classes.jar" -C "$stage/classes" .
"$build_tools/d8" --min-api 26 --lib "$android_jar" --output "$stage/dex" "$stage/classes.jar" "${libraries[@]}"
zip -jq "$stage/unsigned.apk" "$stage"/dex/*.dex
"$build_tools/zipalign" -f 4 "$stage/unsigned.apk" "$stage/aligned.apk"

# apksigner's crypto library loads native code, which newer JDKs warn about unless it is allowed.
signer=("$build_tools/apksigner" -J-enable-native-access=ALL-UNNAMED)  # The wrapper adds a "-".
"${signer[@]}" sign --ks "$keystore" --ks-key-alias multilist-local \
    --ks-pass "file:$password_file" --v4-signing-enabled false \
    --out "$stage/signed.apk" "$stage/aligned.apk"
"${signer[@]}" verify "$stage/signed.apk"
mv -- "$stage/signed.apk" "$output_path"
printf 'Signed APK: %s/%s\n' "$PWD" "$output_path"
