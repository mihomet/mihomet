#!/usr/bin/env python3
"""Fail-closed inventory of AndroidJUnit4 methods, without compiling or starting Android."""
import argparse
import hashlib
import json
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
AUTOMATIC = {'platform', 'client', 'native'}
EXTERNAL = {'direct', 'profile', 'xray', 'recreation'}


def code_only(text):
    """Keep Kotlin tokens/newlines, remove strings and nested comments before finding annotations."""
    result = list(text)
    i = 0
    while i < len(text):
        start = i
        if text.startswith('//', i):
            end = text.find('\n', i)
            i = len(text) if end < 0 else end
        elif text.startswith('/*', i):
            i += 2
            depth = 1
            while depth and i < len(text):
                if text.startswith('/*', i):
                    depth += 1
                    i += 2
                elif text.startswith('*/', i):
                    depth -= 1
                    i += 2
                else:
                    i += 1
            if depth:
                raise ValueError('Unclosed Kotlin comment')
        elif text.startswith('"""', i):
            end = text.find('"""', i + 3)
            if end < 0:
                raise ValueError('Unclosed Kotlin raw string')
            i = end + 3
        elif text[i] in "\"'":
            quote = text[i]
            i += 1
            while i < len(text):
                if text[i] == '\\':
                    i += 2
                elif text[i] == quote:
                    i += 1
                    break
                else:
                    i += 1
            else:
                raise ValueError('Unclosed Kotlin string')
        else:
            i += 1
            continue
        for n in range(start, i):
            if result[n] != '\n':
                result[n] = ' '
    return ''.join(result)


def discover(root=ROOT):
    found = {}
    for path in sorted((root / 'app/src/androidTest').rglob('*')):
        if path.suffix not in {'.kt', '.java'}:
            continue
        text = code_only(path.read_text())
        if re.search(r'import\s+org\.junit\.Test\s+as\b|@(?:org\.junit\.)?Ignore\b', text):
            raise ValueError(f'Explicit inventory policy needed for aliased/ignored tests: {path}')
        annotations = list(re.finditer(r'@(?:org\.junit\.)?Test\b', text))
        if not annotations:
            continue
        if path.suffix != '.kt':
            raise ValueError(f'Add explicit Java discovery before using @Test: {path}')
        package = re.search(r'(?m)^package\s+([\w.]+)', text)
        if not package or not re.search(r'\bclass\s+' + re.escape(path.stem) + r'\b', text):
            raise ValueError(f'One named test class per Kotlin file required: {path}')
        for annotation in annotations:
            method = re.match(r'(?:\([^)]*\))?\s*(?:@[\w.]+(?:\([^)]*\))?\s*)*(?:public\s+)?fun\s+(\w+)\s*\(', text[annotation.end():])
            if not method:
                raise ValueError(f'Unrecognized @Test declaration: {path}:{text[:annotation.start()].count(chr(10))+1}')
            name = package[1] + '.' + path.stem + '#' + method[1]
            if name in found:
                raise ValueError('Duplicate Android test: ' + name)
            found[name] = {'source': str(path.relative_to(root)), 'line': text[:annotation.start()].count('\n') + 1}
    return found


def load(root=ROOT):
    path = root / 'scripts/ci/android-tests.json'
    data = json.loads(path.read_text())
    if data['schema'] != 1:
        raise ValueError('Unsupported Android inventory schema')
    found = discover(root)
    rows = data['tests']
    if len({row['test'] for row in rows}) != len(rows):
        raise ValueError('Duplicate inventory entry')
    declared = {row['test'] for row in rows}
    if declared != set(found):
        raise ValueError(f'Android inventory drift: unclassified={sorted(set(found)-declared)} stale={sorted(declared-set(found))}')
    for row in rows:
        if row['lane'] not in AUTOMATIC | EXTERNAL or not row['apis'] or set(row['apis']) - {26, 35}:
            raise ValueError('Invalid lane/API policy: ' + row['test'])
        if row['lane'] == 'native' and (not row.get('coreLanes') or set(row['coreLanes']) - {'old', 'new'}):
            raise ValueError('Native applicability must be explicit: ' + row['test'])
        if row['lane'] in EXTERNAL and not (row.get('runner') and row.get('gate')):
            raise ValueError('External test needs a runner and gate: ' + row['test'])
    return data, found


def plan(data, lane, api, core_lane=None):
    if lane not in AUTOMATIC:
        raise ValueError('Use the documented owned fixture runner for external gates')
    if lane == 'native' and core_lane not in {'old', 'new'}:
        raise ValueError('Native lane must select old/new from the verified pinned image')
    selected = []
    outside = []
    for row in data['tests']:
        if row['lane'] != lane:
            reason = 'separate-' + row['lane'] + '-lane'
        elif api not in row['apis']:
            reason = row.get('platformReason', 'API not applicable')
        elif lane == 'native' and core_lane not in row['coreLanes']:
            reason = 'different-core-contract-' + ','.join(row['coreLanes'])
        else:
            selected.append(row['test'])
            continue
        outside.append({'test': row['test'], 'reason': reason})
    if not selected:
        raise ValueError('Empty Android lane')
    return {'lane': lane, 'api': api, 'coreLane': core_lane, 'selected': selected, 'notExecuted': outside,
            'inventoryTotal': len(data['tests']), 'claim': 'Only the exact selected methods; not a full Android qualification'}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=Path)
    args = parser.parse_args()
    data, found = load()
    result = {'status': 'PASS', 'scope': 'inventory only; no tests executed', 'methods': found,
              'inventorySha256': hashlib.sha256((ROOT/'scripts/ci/android-tests.json').read_bytes()).hexdigest(),
              'lanes': {lane: sum(row['lane'] == lane for row in data['tests']) for lane in sorted(AUTOMATIC | EXTERNAL)}}
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(json.dumps(result, indent=2) + '\n')
    print(json.dumps(result['lanes'], sort_keys=True))
