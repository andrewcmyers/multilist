#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
usage() {
    printf 'Usage: ./server/test.sh [--mysql] [--histories COUNT] [PATH_TO_ORG_JSON_JAR]\n'
    printf 'Run COUNT seeded convergence histories per topology (default: 24).\n'
    printf 'Use --mysql to run the HTTP, restart, and convergence scenarios in an empty MySQL test database.\n'
}

history_arg=
jar_arg=
mysql=false
while [[ $# -gt 0 ]]; do
    case "$1" in
        --mysql)
            mysql=true
            shift
            ;;
        --histories)
            if [[ ! ${2:-} =~ ^[1-9][0-9]*$ ]] || [[ -n "$history_arg" ]]; then
                usage >&2
                exit 2
            fi
            history_arg=$2
            shift 2
            ;;
        --help|-h)
            usage
            exit 0
            ;;
        -*)
            usage >&2
            exit 2
            ;;
        *)
            if [[ -n "$jar_arg" ]]; then
                usage >&2
                exit 2
            fi
            jar_arg=$1
            shift
            ;;
    esac
done
json_jar=${jar_arg:-${MULTILIST_JSON_JAR:-"$HOME/Library/Application Support/MultiLists/sharing/json-20250517.jar"}}
if [[ ! -f "$json_jar" ]]; then
    usage >&2
    exit 2
fi

stage=$(mktemp -d "${TMPDIR:-/tmp}/multilist-tests.XXXXXX")
trap 'rm -rf -- "$stage"' EXIT
mkdir "$stage/classes"

sources=(src/edu/cornell/cs/multilist/IO.java)
while IFS= read -r -d '' source; do
    sources+=("$source")
done < <(find src/edu/cornell/cs/multilist/model src/edu/cornell/cs/multilist/sharing server/src test \
    -type f -name '*.java' -print0)

javac --release 17 -cp "$json_jar" -d "$stage/classes" "${sources[@]}"
classpath="$stage/classes:$json_jar"
if $mysql; then
    if [[ ! -f ${MULTILIST_MYSQL_JAR:-} ]]; then
        printf 'Set MULTILIST_MYSQL_JAR to the MySQL Connector/J JAR.\n' >&2
        exit 2
    fi
    classpath+=":$MULTILIST_MYSQL_JAR"
fi
for test_class in IOTest model.CompletionTest model.SharingTest sharing.WireTest; do
    java -ea -cp "$classpath" "edu.cornell.cs.multilist.$test_class"
done
args=("$stage/state.json")
if $mysql; then
    args+=("${history_arg:-24}" --mysql)
elif [[ -n "$history_arg" ]]; then
    args+=("$history_arg")
fi
java -ea -cp "$classpath" edu.cornell.cs.multilist.sharing.ConcurrentSyncTest "${args[@]}"
