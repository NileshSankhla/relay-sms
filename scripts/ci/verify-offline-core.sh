#!/usr/bin/env bash
set -eu
project=$(cd "$(dirname "$0")" && pwd)
root=$(cd "$project/../.." && pwd)
cache=${GRADLE_ARTIFACTS:-${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1}
test -d "$cache"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
# Preserve exact Maven coordinates, artifact versions and Gradle variant metadata.
python3 - "$cache" "$work" <<'PY'
import json
from pathlib import Path
import sys
source, temp = map(Path, sys.argv[1:])
repo = temp / 'repo'
for artifact in source.glob('*/*/*/*/*'):
    if artifact.is_file():
        group, name, version, _, filename = artifact.relative_to(source).parts
        link = repo.joinpath(*group.split('.'),name,version,filename)
        link.parent.mkdir(parents=True,exist_ok=True)
        if not link.exists():
            link.symlink_to(artifact.resolve())

# Gradle Module Metadata (.module) stores "name" in cache but resolves "url" in Maven repos.
for mod_path in repo.rglob('*.module'):
    try:
        mod = json.loads(mod_path.read_text(encoding='utf-8'))
    except Exception:
        continue
    parent = mod_path.parent
    for variant in mod.get('variants', []):
        for f in variant.get('files', []):
            fname = f.get('name')
            furl = f.get('url')
            if fname and furl and fname != furl and '/' not in furl:
                cached = parent / fname
                expected = parent / furl
                if cached.exists() and not expected.exists():
                    expected.symlink_to(cached.resolve())
PY
export REVIEW_MAVEN_ROOT="$work/repo"
if [ "$#" -gt 0 ]; then
    tasks=("$@")
else
    tasks=(":jvm-core:clean" ":jvm-core:test")
fi
GRADLE_USER_HOME="$work/user" "${GRADLE_BIN:-$root/gradlew}" --no-daemon --offline --dependency-verification=strict --console=plain \
    -p "$root" "${tasks[@]}"
