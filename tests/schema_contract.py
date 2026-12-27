import re,subprocess,sys
F='src/server/database/Database/Implementation/CharacterDatabase.cpp'
src=open(F,encoding='utf-8',errors='replace').read()
stmts=re.findall(r'SELECT\s.*?;',src,re.S)
print('TOTAL_SELECTS',len(stmts))
cand=None
for s in stmts:
    if '?' not in s: continue
    m=re.search(r'\bFROM\s+([A-Za-z0-9_]+)\s*(?:WHERE|ORDER|LIMIT|;|$)',s,re.I)
    if not m: continue
    if re.search(r'\bJOIN\b|\(',s,re.I): continue
    cols=s[s.upper().index('SELECT')+6:m.start(1)]
    cols=[c.strip() for c in cols.split(',') if c.strip()]
    if not cols or '*' in cols: continue
    cand=(m.group(1),cols,re.sub(r'\s+',' ',s).strip())
    break
if not cand:
    print('NO_CANDIDATE'); sys.exit(1)
tbl,cols,body=cand
print('TABLE',tbl); print('BODY',body[:200]); print('WANT',','.join(cols))
out=subprocess.run(['qdb','base1',"SELECT COLUMN_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='%s';"%tbl],capture_output=True,text=True)
print('QDB_RC',out.returncode)
print('QDB_OUT',' | '.join(out.stdout.strip().splitlines()[:40]))
if out.returncode!=0:
    print('QDB_ERR',out.stderr.strip()[:200]); sys.exit(2)
have={l.strip() for l in out.stdout.splitlines() if l.strip()}
missing=[c for c in cols if c not in have]
print('HAVE_COUNT',len(have))
if missing:
    print('MISSING',','.join(missing)); sys.exit(3)
print('SCHEMA_CONTRACT_PASS',tbl,len(cols))
