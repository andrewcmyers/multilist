#!/bin/bash
set -e
exec "$(dirname -- "${BASH_SOURCE[0]}")/Start MultiLists Server.command" --local-debug
