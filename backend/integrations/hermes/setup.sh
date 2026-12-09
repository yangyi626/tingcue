#!/bin/sh
set -eu
here=$(CDPATH='' cd -- "$(dirname -- "$0")" && pwd)
backend=$(cd "$here/../.." && pwd)
git -C "$backend/.." submodule update --init --depth 1 backend/integrations/hermes/source
venv="$backend/.runtime/hermes/venv"
"${PYTHON:-$backend/.venv/bin/python}" -m venv "$venv"
"$venv/bin/python" -m pip install -e "$here/source"
