#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'EOF'
Usage: ./server/run.sh [--data-dir DIR] [--local-debug] [--in-memory]
       ./server/run.sh [--data-dir DIR] --print-sharing-key
       ./server/run.sh [--local-debug] CONFIG_FILE

With no CONFIG_FILE, run locally on port 8765 and connect a USB Android phone
automatically. Local data is stored in DIR, by default
~/Library/Application Support/MultiLists/sharing.
Use --local-debug to require no sharing key and allow larger lists.
Use --in-memory to start empty and discard checklist data when the server exits.

With CONFIG_FILE, run the server described by that properties file, for example
behind an HTTPS reverse proxy or with MySQL storage. See server/server.properties.example.
With --local-debug, the configured sharing key is ignored and a USB phone is
connected as in local mode. Never use it with a server that others can reach.
EOF
}

fail() {
    printf 'Error: %s\n' "$*" >&2
    exit 1
}

find_adb() {
    local sdk
    if command -v adb >/dev/null; then
        command -v adb
        return
    fi
    for sdk in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/Library/Android/sdk"; do
        if [[ -n "$sdk" && -x "$sdk/platform-tools/adb" ]]; then
            printf '%s\n' "$sdk/platform-tools/adb"
            return
        fi
    done
    return 1
}

connect_phone() {
    local adb=$1 endpoint="tcp:$port" serial linked_serial="" notice=""
    printf 'Connect one Android phone over USB and approve USB debugging on the phone.\n'
    while :; do
        serial=$("$adb" -d get-serialno 2>/dev/null) || serial=""
        if [[ -z "$serial" ]]; then
            if [[ -n "$linked_serial" ]]; then
                printf 'Phone disconnected. Waiting for USB.\n'
                linked_serial=""
            fi
            notice=""
        elif [[ "$serial" != "$linked_serial" ]]; then
            if "$adb" -s "$serial" reverse --no-rebind "$endpoint" "$endpoint" >/dev/null 2>&1 ||
                "$adb" -s "$serial" reverse --list 2>/dev/null |
                    awk -v endpoint="$endpoint" '$2 == endpoint && $3 == endpoint { found = 1 } END { exit !found }'; then
                linked_serial=$serial
                notice=""
                printf 'Phone connected. Use http://127.0.0.1:%s in MultiLists.\n' "$port"
            elif [[ "$notice" != "$serial" ]]; then
                notice=$serial
                printf 'Waiting for USB forwarding. Unlock the phone and approve USB debugging if prompted.\n'
            fi
        fi
        sleep 2
    done
}

cleanup() {
    if [[ -n "$phone_pid" ]]; then
        kill "$phone_pid" 2>/dev/null || true
        wait "$phone_pid" 2>/dev/null || true
    fi
    if [[ -n "$server_pid" ]]; then
        kill "$server_pid" 2>/dev/null || true
        wait "$server_pid" 2>/dev/null || true
    fi
    rm -rf -- "$stage"
}

# Write one setting of a Java properties file.
property() {
    printf '%s=%s\n' "$1" "${2//\\/\\\\}"
}

data_dir="$HOME/Library/Application Support/MultiLists/sharing"
config_file=
local_debug=false
in_memory=false
print_key=false

while [[ $# -gt 0 ]]; do
    case $1 in
        --data-dir)
            [[ $# -ge 2 && -n $2 ]] || { usage >&2; exit 2; }
            data_dir=$2
            shift
            ;;
        --local-debug) local_debug=true ;;
        --in-memory) in_memory=true ;;
        --print-sharing-key|--print-publishing-key) print_key=true ;;
        --help|-h) usage; exit 0 ;;
        -*) usage >&2; exit 2 ;;
        *)
            [[ -z "$config_file" ]] || { usage >&2; exit 2; }
            config_file=$1
            ;;
    esac
    shift
done
[[ "$data_dir" == /* ]] || data_dir="$PWD/$data_dir"
publishing_key="$data_dir/publishing-key"
local_setup=true
if [[ -n "$config_file" ]]; then
    if $in_memory || $print_key; then usage >&2; exit 2; fi
    [[ -f "$config_file" ]] || fail "No such configuration file: $config_file"
    local_setup=false
fi
if $print_key; then
    [[ -s "$publishing_key" ]] || fail "Start the local server once to create its sharing key."
    cat "$publishing_key"
    exit
fi
port=8765

command -v java >/dev/null || fail "Install JDK 17 or newer."
repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
"$repo/gradlew" --quiet -p "$repo" :server:installDist || fail "Could not build the server."
umask 077
if $local_setup; then
    mkdir -p "$data_dir"
    stage=$(mktemp -d "$data_dir/.run.XXXXXX")
else
    stage=$(mktemp -d "${TMPDIR:-/tmp}/multilist-server.XXXXXX")
fi
server_pid=""
phone_pid=""
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if $local_setup; then
    if ! $local_debug; then
        if [[ ! -e "$publishing_key" ]]; then
            openssl rand -hex 24 > "$stage/publishing-key"
            ln "$stage/publishing-key" "$publishing_key" 2>/dev/null ||
                [[ -s "$publishing_key" ]] || fail "Could not save the sharing key."
        fi
        [[ -s "$publishing_key" ]] || fail "The sharing key file is empty: $publishing_key"
        chmod 600 "$publishing_key"
        publishing_token=$(cat "$publishing_key")
    fi
    config_file="$stage/server.properties"
    {
        property port "$port"
        if ! $local_debug; then property publishing.key.file "$publishing_key"; fi
        # Offer the newest Android app built in this checkout, if any, from the web app's menu.
        newest_apk=""
        for apk in "$repo"/build/MultiLists-*.apk; do
            if [[ -f "$apk" && ( -z "$newest_apk" || "$apk" -nt "$newest_apk" ) ]]; then newest_apk=$apk; fi
        done
        if [[ -n "$newest_apk" ]]; then property android.apk.file "$newest_apk"; fi
        if $in_memory; then
            property storage memory
        else
            property storage file
            property state.file "$data_dir/state.json"
        fi
    } > "$config_file"
    if $in_memory; then
        printf 'Server data: in memory (discarded when the server exits).\n'
    else
        printf 'Server data: %s\n' "$data_dir"
    fi
fi

# Run from a private copy, so that a later build cannot replace the JARs of a running server.
cp -R "$repo/server/build/install/server/lib" "$stage/lib"
classpath="$stage/lib/*"
server_args=("$config_file")
if $local_debug; then server_args+=(--local-debug); fi
if ! $local_setup && ! $local_debug; then
    java -cp "$classpath" edu.cornell.cs.multilist.server.SharingServer "${server_args[@]}"
    exit
fi

java -cp "$classpath" edu.cornell.cs.multilist.server.SharingServer "${server_args[@]}" &
server_pid=$!

# Find the port this server listens on, which a configuration file may choose.
# Only forward the phone's port once this server owns the Mac's listener.
port=
until [[ -n "$port" ]]; do
    if ! kill -0 "$server_pid" 2>/dev/null; then
        wait "$server_pid"
        exit
    fi
    sleep 0.2
    # lsof fails until the server listens, which can take a while with MySQL.
    port=$(/usr/sbin/lsof -a -p "$server_pid" -iTCP -sTCP:LISTEN -nP -Fn 2>/dev/null |
        sed -n 's/^n.*:\([0-9][0-9]*\)$/\1/p' | head -n 1) || port=
done

if adb=$(find_adb); then
    connect_phone "$adb" &
    phone_pid=$!
else
    printf 'Android Platform-Tools (adb) is needed for automatic USB connection.\n'
fi

printf 'Phone server address: http://127.0.0.1:%s\n' "$port"
printf 'Web app: http://127.0.0.1:%s/multilist/app/\n' "$port"
if $local_debug; then
    printf 'Sharing key: none (local debug). Leave the key field empty.\n'
elif [[ -t 1 ]]; then
    printf 'Sharing key: %s\n' "$publishing_token"
else
    printf 'Run ./server/run.sh --print-sharing-key to read the sharing key.\n'
fi
printf 'Leave this window open while testing. Press Ctrl+C to stop.\n'
wait "$server_pid"
