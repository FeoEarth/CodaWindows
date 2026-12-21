#!/usr/bin/env bash
exec "$(dirname "$0")/build.sh" "$1" "$JAVA_HOME" linux
