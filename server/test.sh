#!/usr/bin/env bash
set -euo pipefail

usage() {
    printf 'Usage: ./server/test.sh [--mysql CONFIG_FILE] [--histories COUNT]\n'
    printf 'Run COUNT seeded convergence histories per topology (default: 24).\n'
    printf 'Use --mysql to run the HTTP, restart, and convergence scenarios in the empty MySQL test database\n'
    printf 'named by the mysql settings of CONFIG_FILE.\n'
}

properties=()
while [[ $# -gt 0 ]]; do
    case "$1" in
        --mysql)
            [[ -f ${2:-} ]] || { usage >&2; exit 2; }
            properties+=("-PmysqlConfig=$(cd -- "$(dirname -- "$2")" && pwd)/$(basename -- "$2")")
            shift 2
            ;;
        --histories)
            [[ ${2:-} =~ ^[1-9][0-9]*$ ]] || { usage >&2; exit 2; }
            properties+=("-Phistories=$2")
            shift 2
            ;;
        --help|-h)
            usage
            exit 0
            ;;
        *)
            usage >&2
            exit 2
            ;;
    esac
done

cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
exec ./gradlew --quiet ${properties[@]+"${properties[@]}"} :tests:check
