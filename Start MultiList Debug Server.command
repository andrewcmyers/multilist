#!/bin/bash
set -e
exec "$(dirname -- "${BASH_SOURCE[0]}")/Start MultiList Server.command" --local-debug
