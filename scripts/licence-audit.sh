#!/usr/bin/env bash
# Fails if a build adds a dependency not listed in docs/licenses.md, or a GPL header appears in sources.
set -euo pipefail
cd "$(dirname "$0")/.."
fail=0
while IFS= read -r coord; do
  group="${coord%%:*}"; rest="${coord#*:}"; artifact="${rest%%:*}"
  if ! grep -qF "$group" docs/licenses.md; then echo "::error::dependency $group:$artifact is not in docs/licenses.md"; fail=1; fi
done < <(grep -rhoE '"[a-zA-Z0-9_.\-]+:[a-zA-Z0-9_.\-]+:[^"]*"' --include=build.gradle.kts app windows | tr -d '"' | sort -u)
for crate in $(sed -n '/dependencies\]/,/^\[/p' windows/fidelis-audio/Cargo.toml | grep -oE '^[a-z_-]+ *=' | tr -d ' ='); do
  grep -qE "^\| $crate \(Rust crate\)" docs/licenses.md || { echo "::error::Rust crate $crate is not in docs/licenses.md"; fail=1; }
done
if grep -rIlE "GNU (Lesser |Affero )?General Public License" --include=*.kt --include=*.kts --include=*.c --include=*.h --include=*.rs --include=*.java app windows 2>/dev/null; then
  echo "::error::a GPL licence header appears in the sources above"; fail=1
fi
[ $fail -eq 0 ] && echo "Licence audit: every dependency is listed; no GPL headers in sources."
exit $fail
