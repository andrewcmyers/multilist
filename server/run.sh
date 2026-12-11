#!/usr/bin/env bash
set -euo pipefail

usage() {
    cat <<'EOF'
Usage: ./server/run.sh [--local-debug] [--in-memory | --mysql]
       ./server/run.sh --print-publishing-key
       ./server/run.sh PORT (STATE_FILE | --in-memory | --mysql) JSON_JAR

With no arguments, run locally on port 8765 and connect a USB Android phone
automatically. Set MULTILIST_SERVER_DIR to choose where local data is stored.
Use --local-debug for a temporary two-digit hex publishing key.
Use --in-memory to start empty and discard checklist data when the server exits.
Use --mysql for a database configured with MULTILIST_MYSQL_URL, MULTILIST_MYSQL_USER,
MULTILIST_MYSQL_PASSWORD, and MULTILIST_MYSQL_JAR.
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
    unset MULTILIST_PUBLISH_TOKEN MULTILIST_MYSQL_PASSWORD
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

data_dir=${MULTILIST_SERVER_DIR:-"$HOME/Library/Application Support/MultiLists/sharing"}
publishing_key="$data_dir/publishing-key"
json_version=20250517
json_hash=3ea61b2a06e31edf1c91134fe9106b0ebb16628be169f3db75bc7a2b06b45796
local_setup=false
local_debug=false
storage_mode=

while [[ $# -gt 0 ]]; do
    case $1 in
        --local-debug) local_debug=true ;;
        --in-memory|--mysql)
            if [[ -n "$storage_mode" && "$storage_mode" != "$1" ]]; then usage >&2; exit 2; fi
            storage_mode=$1
            ;;
        *) break ;;
    esac
    shift
done

case $# in
    0)
        local_setup=true
        port=8765
        state_file=${storage_mode:-"$data_dir/state.json"}
        json_jar="$data_dir/json-$json_version.jar"
        ;;
    1)
        case $1 in
            --help|-h) usage; exit 0 ;;
            --print-publishing-key)
                [[ -s "$publishing_key" ]] || fail "Start the local server once to create its publishing key."
                cat "$publishing_key"
                exit
                ;;
            *) usage >&2; exit 2 ;;
        esac
        ;;
    3)
        if $local_debug || [[ -n "$storage_mode" ]]; then usage >&2; exit 2; fi
        port=$1
        state_file=$2
        json_jar=$3
        ;;
    *) usage >&2; exit 2 ;;
esac

command -v javac >/dev/null && command -v java >/dev/null || fail "Install JDK 17 or newer."
if [[ "$state_file" == --mysql && ! -f ${MULTILIST_MYSQL_JAR:-} ]]; then
    fail "Set MULTILIST_MYSQL_JAR to the MySQL Connector/J JAR."
fi
repo=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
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
    if $local_debug; then
        publishing_token=$(openssl rand -hex 1)
    else
        if [[ ! -e "$publishing_key" ]]; then
            openssl rand -hex 24 > "$stage/publishing-key"
            ln "$stage/publishing-key" "$publishing_key" 2>/dev/null ||
                [[ -s "$publishing_key" ]] || fail "Could not save the publishing key."
        fi
        [[ -s "$publishing_key" ]] || fail "The publishing key file is empty: $publishing_key"
        publishing_token=$(cat "$publishing_key")
    fi

    dependency="$json_jar"
    if [[ ! -f "$dependency" ]]; then
        dependency="$stage/json.jar"
        printf 'Downloading JSON-java %s…\n' "$json_version"
        curl --fail --silent --show-error --proto '=https' \
            -o "$dependency" \
            "https://repo.maven.apache.org/maven2/org/json/json/$json_version/json-$json_version.jar"
    fi
    printf '%s  %s\n' "$json_hash" "$dependency" | shasum -a 256 -c >/dev/null ||
        fail "JSON-java failed its checksum: $dependency"
    if [[ "$dependency" != "$json_jar" ]]; then
        mv "$dependency" "$json_jar"
    fi
    if [[ "$state_file" == --in-memory ]]; then
        printf 'Server data: in memory (discarded when the server exits).\n'
    elif [[ "$state_file" == --mysql ]]; then
        printf 'Server data: MySQL.\n'
    else
        printf 'Server data: %s\n' "$data_dir"
    fi
fi

classes="$stage/classes"
mkdir "$classes"
javac --release 17 -cp "$json_jar" -d "$classes" \
    "$repo"/src/edu/cornell/cs/multilist/model/*.java \
    "$repo"/src/edu/cornell/cs/multilist/sharing/Wire.java \
    "$repo"/server/src/edu/cornell/cs/multilist/server/*.java
classpath="$classes:$json_jar"
if [[ "$state_file" == --mysql ]]; then classpath+=":$MULTILIST_MYSQL_JAR"; fi
if ! $local_setup; then
    java -cp "$classpath" edu.cornell.cs.multilist.server.SharingServer "$port" "$state_file"
    exit
fi

server_args=("$port" "$state_file")
if $local_debug; then
    server_args+=(--local-debug)
fi
MULTILIST_PUBLISH_TOKEN="$publishing_token" \
    java -cp "$classpath" edu.cornell.cs.multilist.server.SharingServer "${server_args[@]}" &
server_pid=$!

if adb=$(find_adb); then
    # Only forward the phone's port once this server owns the Mac's listener.
    until /usr/sbin/lsof -a -p "$server_pid" -iTCP:"$port" -sTCP:LISTEN >/dev/null 2>&1; do
        if ! kill -0 "$server_pid" 2>/dev/null; then
            wait "$server_pid"
            exit
        fi
        sleep 0.2
    done
    connect_phone "$adb" &
    phone_pid=$!
else
    printf 'Android Platform-Tools (adb) is needed for automatic USB connection.\n'
fi

printf 'Phone server address: http://127.0.0.1:%s\n' "$port"
if $local_debug; then
    printf 'Local debug publishing key: %s\n' "$publishing_token"
elif [[ -t 1 ]]; then
    printf 'Publishing key: %s\n' "$publishing_token"
else
    printf 'Run ./server/run.sh --print-publishing-key to read the publishing key.\n'
fi
printf 'Leave this window open while testing. Press Ctrl+C to stop.\n'
wait "$server_pid"
