#!/usr/bin/env bash
set -euo pipefail

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
usage() {
    printf 'Usage: ./server/test.sh [--mysql CONFIG_FILE] [--histories COUNT] [PATH_TO_ORG_JSON_JAR]\n'
    printf 'Run COUNT seeded convergence histories per topology (default: 24).\n'
    printf 'Use --mysql to run the HTTP, restart, and convergence scenarios in the empty MySQL test database\n'
    printf 'named by the mysql settings of CONFIG_FILE.\n'
}

history_arg=
jar_arg=
mysql_config=
while [[ $# -gt 0 ]]; do
    case "$1" in
        --mysql)
            if [[ ! -f ${2:-} ]] || [[ -n "$mysql_config" ]]; then
                usage >&2
                exit 2
            fi
            mysql_config=$2
            shift 2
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
if [[ -n "$jar_arg" ]]; then
    json_jar=$jar_arg
else
    source server/json-jar.sh
    json_jar=$(json_jar) || exit 1
fi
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
for test_class in IOTest FixtureTest model.CompletionTest model.SharingTest sharing.WireTest; do
    java -ea -cp "$classpath" "edu.cornell.cs.multilist.$test_class"
done
args=("$stage/state.json")
if [[ -n "$mysql_config" ]]; then
    args+=("${history_arg:-24}" --mysql "$mysql_config")
elif [[ -n "$history_arg" ]]; then
    args+=("$history_arg")
fi
java -ea -Djava.io.tmpdir="$stage" -cp "$classpath" edu.cornell.cs.multilist.sharing.ConcurrentSyncTest "${args[@]}"
