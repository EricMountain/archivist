#!/usr/bin/env bash
# Checks that the Python tools under tools/ still work with exactly what their
# requirements.txt files pin, in fresh venvs. CI runs it (backend-ci.yml, `tools` job),
# which is what lets Dependabot's pip PRs automerge; `make test-tools` runs it locally.
#
#   tools/                    svg-to-android-icon.py converts the icon SVGs it supports
#   tools/gen-vectors         generate.py writes every crypto conformance case and checks
#                             each one (into a scratch copy, never testdata/vectors)
#   tools/geopack             the unittest suite, including build.py on a tiny OSM file
#   tools/import-from-local   the unittest suite
#
# A smoke test, not a full one: the import tool's real-corpus tests and anything needing
# a live instance skip themselves, as they do locally.
#
# PYTHON picks the interpreter (default python3.14, which the tools' own venvs use; tink
# has no wheels for newer versions yet). Venvs and scratch files go in a temporary
# directory that's removed on exit.
set -euo pipefail

PYTHON="${PYTHON:-python3.14}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

venv() { # venv NAME REQUIREMENTS -> prints the venv's python
  "$PYTHON" -m venv "$WORK/venv-$1"
  "$WORK/venv-$1/bin/pip" install --quiet --disable-pip-version-check -r "$2" >&2
  echo "$WORK/venv-$1/bin/python"
}

section() { echo; echo "== $*"; }

section "tools/requirements.txt: svg-to-android-icon.py"
py=$(venv root "$ROOT/tools/requirements.txt")
for svg in "$ROOT"/assets/vanishing-A-icon/*.svg; do
  out="$WORK/icon/$(basename "$svg" .svg)"
  mkdir -p "$out"
  "$py" "$ROOT/tools/svg-to-android-icon.py" "$svg" --center --out "$out" >/dev/null
  "$py" - "$out" <<'EOF'
import pathlib, sys, xml.etree.ElementTree as ET
out = pathlib.Path(sys.argv[1])
for name in ("ic_launcher_foreground.xml", "ic_launcher_monochrome.xml"):
    paths = [e for e in ET.parse(out / name).iter() if e.tag == "path"]
    assert paths, f"{out.name}/{name}: no <path> elements"
print(f"{out.name}: ok")
EOF
done

section "tools/gen-vectors: generate.py"
py=$(venv gen-vectors "$ROOT/tools/gen-vectors/requirements.txt")
# generate.py writes to ../../testdata/vectors relative to itself: run a copy.
mkdir -p "$WORK/copy/tools/gen-vectors"
cp "$ROOT"/tools/gen-vectors/*.py "$WORK/copy/tools/gen-vectors/"
"$py" "$WORK/copy/tools/gen-vectors/generate.py"

section "tools/geopack: unittest"
py=$(venv geopack "$ROOT/tools/geopack/requirements.txt")
(cd "$ROOT/tools/geopack" && "$py" -B -m unittest discover -s tests)

section "tools/import-from-local: unittest"
py=$(venv import-from-local "$ROOT/tools/import-from-local/requirements.txt")
(cd "$ROOT/tools/import-from-local" && "$py" -B -m unittest discover -s tests)

section "all Python tools OK"
