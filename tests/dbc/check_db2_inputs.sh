#!/usr/bin/env bash
# Assert every DB2 file referenced by the server loader source exists and is
# non-empty in a generated data directory. Usage: check_db2_inputs.sh <dataDir> [srcDir]
set -u
DATA=${1:?usage: $0 <dataDir> [srcDir]}
SRC=${2:-/work/server/src}
[ -d "$DATA" ] || { echo "NO_DATADIR $DATA"; exit 2; }
[ -d "$SRC" ] || { echo "NO_SRCDIR $SRC"; exit 2; }
names=$(grep -rhoE '"[A-Za-z0-9_]+\.db2"' "$SRC" | tr -d '"' | sort -u | tr '\n' ' ')
n=0; fail=0
for f in $names; do
  n=$((n+1))
  if [ -s "$DATA/dbc/enGB/$f" ]; then continue; fi
  echo "MISSING_OR_EMPTY $f"; fail=1
done
[ "$n" -gt 0 ] || { echo "NO_NAMES_FOUND"; exit 2; }
case " $names " in *" SpellReagents.db2 "*) echo "SPELLREAGENTS_REFERENCED";; *) echo "SPELLREAGENTS_NOT_REFERENCED"; exit 3;; esac
if [ "$fail" -eq 0 ]; then echo "DB2_INPUTS_PASS count=$n"; else echo "DB2_INPUTS_FAIL"; exit 1; fi
