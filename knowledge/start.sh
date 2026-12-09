#!/bin/sh
set -eu
cd "$(dirname "$0")"
umask 077
mkdir -p .runtime/data/files
if [ ! -e .runtime/lite.env ]; then
  (set -C; printf 'JWT_SECRET=%s\nSYSTEM_AES_KEY=%s\n' "$(openssl rand -hex 32)" "$(openssl rand -hex 16)" > .runtime/lite.env)
fi
set -a
. ./.runtime/lite.env
set +a
export SERVER_HOST=127.0.0.1 SERVER_PORT=4185 DB_DRIVER=sqlite RETRIEVE_DRIVER=sqlite
export DB_PATH="$PWD/.runtime/data/weknora.db" LOCAL_STORAGE_BASE_DIR="$PWD/.runtime/data/files"
export STORAGE_TYPE=local STREAM_MANAGER_TYPE=memory WEKNORA_SANDBOX_MODE=disabled
export DUCKDB_SKIP_EXTENSION_LOAD=1 LOG_LEVEL=warn GIN_MODE=release CONCURRENCY_POOL_SIZE=2
cd WeKnora
exec ./WeKnora-lite
