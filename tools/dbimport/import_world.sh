#!/bin/bash
# Resumable chunked import of world.sql into acore_world. Runs INSIDE qdb.
set -u
SRC=/work/build/dbimport/world.sql
CH=/work/build/import/chunks
ST=/work/build/import/wstate
LOG=/work/build/import
BUDGET=${BUDGET:-240}
MY="mariadb --no-defaults -uroot"
ts(){ date -u +%H:%M:%S; }
log(){ echo "[$(ts)] $*"; }
mkdir -p "$CH" "$ST"
$MY -e "CREATE DATABASE IF NOT EXISTS \`acore_world\` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;" || { log 'FAIL create db'; exit 1; }
if [[ ! -f $ST/split.done ]]; then
  log 'splitting world.sql at statement boundaries'
  # FIX(cycle 117): previous version did close(f); n++; f=sprintf(++n) which
  # skipped every even-numbered part (only part_001,003,...,019 existed).
  awk -v out="$CH" -v max=$((48*1024*1024)) 'BEGIN{n=0;size=0;f=sprintf("%s/part_%03d.sql",out,++n)}
    { print > f; size+=length($0)+1;
      if (size>max && $0 ~ /;$/) { close(f); f=sprintf("%s/part_%03d.sql",out,++n); size=0 } }
    END{ close(f); print n > (out "/parts.txt") }' "$SRC" || { log 'FAIL split'; exit 1; }
  npart=$(ls "$CH"/part_*.sql | wc -l)
  declared=$(cat "$CH/parts.txt")
  src_lines=$(wc -l < "$SRC")
  chunk_lines=$(cat "$CH"/part_*.sql | wc -l)
  log "split parts=$npart declared=$declared src_lines=$src_lines chunk_lines=$chunk_lines"
  # coverage assertion: every source line must land in exactly one part
  if [[ $npart -ne $declared || $src_lines -ne $chunk_lines ]]; then
    log "FAIL coverage parts=$npart declared=$declared src=$src_lines chunks=$chunk_lines"; exit 1
  fi
  touch $ST/split.done
fi
if [[ ${SPLIT_ONLY:-0} == 1 ]]; then log "SPLIT_ONLY_OK parts=$npart"; exit 0; fi
log "parts=$(ls "$CH"/part_*.sql | wc -l) done=$(ls "$ST"/part_*.done 2>/dev/null | wc -l)"
start=$SECONDS
for p in $(ls "$CH"/part_*.sql | sort); do
  b=$(basename "$p")
  [[ -f $ST/$b.done ]] && continue
  if (( SECONDS - start > BUDGET )); then log "BUDGET_REACHED after $((SECONDS-start))s at $b"; exit 3; fi
  t0=$SECONDS
  sed 's/utf8mb4_0900_ai_ci/utf8mb4_general_ci/g' "$p" | $MY --force --database=acore_world 2>"$LOG/err_$b.log"
  rc=$?
  el=$((SECONDS-t0))
  log "$b rc=$rc elapsed=${el}s errlines=$(wc -l < "$LOG/err_$b.log")"
  if [[ $rc -ne 0 ]]; then sed -n 1,5p "$LOG/err_$b.log"; log "ABORT at $b"; exit 1; fi
  touch $ST/$b.done
done
tc=$($MY -N -B -e "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='acore_world';")
log "DONE parts_done=$(ls "$ST"/part_*.done 2>/dev/null | wc -l) acore_world_tables=$tc elapsed=$((SECONDS-start))s"
