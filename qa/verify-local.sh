#!/usr/bin/env bash
# Usage: bash qa/verify-local.sh verifier.jar plugin.zip IDE_HOME [IDE_HOME ...]
set -euo pipefail
if (( $# < 3 )); then
    echo "Expected verifier.jar, plugin.zip and one or more local IDE paths" >&2
    exit 2
fi
verifier=$1
plugin=$2
shift 2
for ide in "$@"; do
    [[ -d "$ide/lib" ]] || { echo "Missing IDE library directory in $ide" >&2; exit 2; }
done
root="$(cd "$(dirname "$0")/.." && pwd)/build/compat"
mkdir -p "$root"/{home,tmp,reports}
reports=$(mktemp -d "$root/reports/check.XXXXXXXX")
echo "$reports"
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -Xmx2600m -Duser.home="$root/home" \
    -Djava.io.tmpdir="$root/tmp" -Dplugin.verifier.home.dir="$root/home" \
    -jar "$verifier" check-plugin "$plugin" "$@" -offline -verification-reports-dir "$reports"
count=0
while IFS= read -r -d '' verdict; do
    grep -H '^Compatible\.' "$verdict" || { cat "$verdict" >&2; exit 1; }
    count=$((count + 1))
done < <(find "$reports" -name verification-verdict.txt -print0)
[[ $count == "$#" ]] || { echo "Expected $# verdicts, found $count" >&2; exit 1; }
