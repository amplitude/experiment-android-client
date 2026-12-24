#!/usr/bin/env bash
set -euo pipefail

artifact=experiment-android-client
if [[ "$1" == stage ]]; then
  current="$(sed -n "s/^    PUBLISH_VERSION = '\([0-9.]*\)'$/\1/p" sdk/build.gradle)"
  [[ -n "$current" && "$current" == "${VERSION:-$current}" ]]
  VERSION="$current"
fi
[[ "$VERSION" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]]
base="$artifact-$VERSION"
files=("$base.aar" "$base-javadoc.jar" "$base.pom" "$base.module")

if [[ "$1" == stage ]]; then
  # Copy only the release AAR and its published metadata. Gradle also emits checksums.
  mkdir ../unsigned
  for file in "${files[@]}"; do
    path="build/sdk-publisher/com/amplitude/$artifact/$VERSION/$file"
    [[ -f "$path" && -s "$path" && ! -L "$path" ]]
    cp "$path" ../unsigned/
  done
  cd ..
fi

if [[ "$1" == stage || "$1" == check ]]; then
  cd unsigned
  python3 -I - "$artifact" "$VERSION" <<'PY'
import hashlib, json, sys
from pathlib import Path
from xml.etree import ElementTree
from zipfile import ZipFile

artifact, version = sys.argv[1:]
base = f'{artifact}-{version}'
hashes = {}
for suffix in ('.aar', '-javadoc.jar', '.module', '.pom'):
    path = Path(base + suffix)
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= 64 * 1024 * 1024:
        raise ValueError(f'Invalid payload {path}')
    if suffix in ('.aar', '-javadoc.jar'):
        with ZipFile(path) as archive:
            if not archive.namelist() or archive.testzip():
                raise ValueError(f'Invalid archive {path}')
        hashes[path.name] = hashlib.sha256(path.read_bytes()).hexdigest()

pom = ElementTree.parse(base + '.pom').getroot()
for field, value in dict(groupId='com.amplitude', artifactId=artifact, version=version, packaging='aar').items():
    if [e.text for e in pom.findall('{*}' + field)] != [value]:
        raise ValueError(f'Unexpected POM {field}')
module = json.loads(Path(base + '.module').read_bytes())
if [module['component'][k] for k in ('group', 'module', 'version')] != ['com.amplitude', artifact, version]:
    raise ValueError('Unexpected Gradle coordinates')
artifacts = [f for variant in module['variants'] for f in variant.get('files', [])]
if {f['name'] for f in artifacts} != set(hashes) or any(
        f['name'] != f['url'] or f['sha256'] != hashes[f['name']] for f in artifacts):
    raise ValueError('Gradle metadata does not match the staged files')
PY
  exit 0
fi

# The signing runner has no source checkout or Gradle invocation.
[[ "$1" == sign && "$MODE" == publish && "$GITHUB_RUN_ATTEMPT" == 1 ]]
[[ "$FINGERPRINT" =~ ^[A-Fa-f0-9]{40}$ && -n "$SIGNING_PASSWORD" ]]
export GNUPGHOME
GNUPGHOME="$(mktemp -d)"
trap 'rm -rf -- "$GNUPGHOME"' EXIT
printf '%s\n' "$SIGNING_KEY" | gpg --batch --import
mkdir signed
for file in "${files[@]}"; do
  [[ -f "unsigned/$file" && -s "unsigned/$file" && ! -L "unsigned/$file" ]]
  cp "unsigned/$file" signed/
  printf '%s\n' "$SIGNING_PASSWORD" | gpg --batch --pinentry-mode loopback --passphrase-fd 0 \
    --local-user "$FINGERPRINT" --armor --detach-sign "signed/$file"
  gpg --batch --status-fd 1 --verify "signed/$file.asc" "signed/$file" |
    awk -v key="$FINGERPRINT" '$2 == "VALIDSIG" && ($3 == toupper(key) || $NF == toupper(key)) { valid=1 } END { exit !valid }'
done
cd signed
sha256sum "${files[@]}" "${files[@]/%/.asc}" > SHA256SUMS
echo "digest=$(sha256sum SHA256SUMS | cut -d ' ' -f1)" >> "$GITHUB_OUTPUT"
