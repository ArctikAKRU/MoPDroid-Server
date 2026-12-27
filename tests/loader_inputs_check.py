#!/usr/bin/env python3
"""Reproducible loader-side check: DB2/DBC files the server loads must be
present, non-empty and structurally parseable (magic, record count, size)."""
import os, struct, sys

def chk_db2(p):
    with open(p, 'rb') as f:
        h = f.read(16)
    assert h[:4] == b'WDB2', (p, 'magic', h[:4])
    ver, n, ss = struct.unpack('<III', h[4:16])
    sz = os.path.getsize(p)
    assert n > 0, (p, 'record_count', n)
    assert sz >= 16 + ss, (p, 'size', sz, 'string_block', ss)
    print('DB2 OK %s ver=%d records=%d strblock=%d size=%d' % (os.path.basename(p), ver, n, ss, sz))

def chk_dbc(p):
    with open(p, 'rb') as f:
        h = f.read(16)
    assert h[:4] == b'WDBC', (p, 'magic', h[:4])
    ver, n, rs = struct.unpack('<III', h[4:16])
    sz = os.path.getsize(p)
    assert n > 0, (p, 'record_count', n)
    assert rs > 0, (p, 'record_size', rs)
    assert sz >= 16 + n * rs, (p, 'size', sz, 'need', 16 + n * rs)
    print('DBC OK %s ver=%d records=%d recsize=%d size=%d' % (os.path.basename(p), ver, n, rs, sz))

def main(root):
    assert os.path.isdir(root), ('missing dbc root', root)
    en = os.path.join(root, 'enGB')
    assert os.path.isdir(en), ('missing locale dir', en)
    # DB2 table referenced by DB2Stores.cpp (SpellReagents.db2)
    chk_db2(os.path.join(en, 'SpellReagents.db2'))
    # representative DBC tables
    dbcs = sorted(f for f in os.listdir(root) if f.lower().endswith('.dbc'))
    assert dbcs, ('no .dbc files under', root)
    for name in ('Spell.dbc', 'Item.dbc', 'ItemSparse.dbc'):
        p = os.path.join(root, name)
        if os.path.isfile(p):
            chk_dbc(p)
    chk_dbc(os.path.join(root, dbcs[0]))
    print('PASS loader-input contract')

if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else '/work/data/18414/run1/dbc')
