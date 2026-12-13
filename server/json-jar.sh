# Sourced by run.sh and test.sh. Locates the pinned JSON-java JAR, downloading it if needed.

json_version=20250517
json_hash=3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796

# Print the per-user cache directory for downloaded dependencies.
multilist_cache_dir() {
    if [[ $(uname) == Darwin ]]; then
        printf '%s\n' "$HOME/Library/Caches/MultiLists"
    else
        printf '%s\n' "${XDG_CACHE_HOME:-$HOME/.cache}/multilist"
    fi
}

# Check a file against the pinned JSON-java checksum.
json_jar_ok() {
    local actual
    if command -v sha256sum >/dev/null; then
        actual=$(sha256sum < "$1")
    else
        actual=$(shasum -a 256 < "$1")
    fi
    [[ ${actual%% *} == "$json_hash" ]]
}

# Print the path of a verified JSON-java JAR in the cache, downloading it on first use.
json_jar() {
    local dir jar partial
    dir=$(multilist_cache_dir)
    jar="$dir/json-$json_version.jar"
    if [[ ! -f "$jar" ]]; then
        mkdir -p "$dir"
        partial=$(mktemp "$dir/.json.XXXXXX")
        printf 'Downloading JSON-java %s…\n' "$json_version" >&2
        if ! curl --fail --silent --show-error --proto '=https' -o "$partial" \
            "https://repo.maven.apache.org/maven2/org/json/json/$json_version/json-$json_version.jar"; then
            rm -f -- "$partial"
            return 1
        fi
        mv -- "$partial" "$jar"
    fi
    if ! json_jar_ok "$jar"; then
        rm -f -- "$jar"
        printf 'Error: JSON-java failed its checksum and was removed from the cache. Try again.\n' >&2
        return 1
    fi
    printf '%s\n' "$jar"
}
