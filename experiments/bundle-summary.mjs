// experiments/bundle-summary.mjs
// 차분 묶음 구성 집계(결과.md 8장). BundleCompositionExperiment가 만든 pair-bundles.csv·bundle-parts.csv와
// run-storage.mjs의 versions.csv(서버 실측)를 합쳐, 문서 파일 계열의 버전마다 묶음 안에 무엇이 얼마나 들었는지 표로 만든다.
//
// 실행 (Back-End/ 에서):
//   node experiments/bundle-summary.mjs --bundles ../docs/experiments/raw-rsync --xor ../docs/experiments/raw-scenarios/versions.csv \
//        --out ../docs/experiments/raw-scenarios [--only docx-img,pptx-img]
//
// 결과 (--out 폴더):
//   bundle-versions.csv  버전마다: 서버의 저장 방식·저장 크기, 이 버전을 차분으로 만든 묶음의 크기, op별 개수·크기,
//                        FULL 중 그림(media) 파트 크기를 "새 그림"과 "이름만 바뀐 그림"(앞 버전의 다른 이름 파트와 내용이 같음)으로 나눈 값
//   bundle-summary.md    계열별 버전 표와 합계, 서버 실측과의 대조
//
// "(계산) 이름 바뀜 인식": 이름만 바뀐 파트를 묶음에 다시 넣지 않고 앞 버전의 파트를 가리키게 했다면(가리키는 기록의 크기는 0으로 침)
// 묶음이 얼마였을지와, 그 크기로 서버의 스냅샷 규칙(K=5 + 누적 크기 규칙)을 다시 따랐을 때의 저장량. 구현하지 않은 계산값이다.
import fs from 'node:fs';
import path from 'node:path';

const args = process.argv.slice(2);
const many = (name) => args.flatMap((a, i) => (a === `--${name}` ? [args[i + 1]] : []));
const opt = (name, fallback) => { const i = args.indexOf(`--${name}`); return i >= 0 ? args[i + 1] : fallback; };
const BUNDLES = opt('bundles');
const OUT = opt('out');
const ONLY = opt('only', '').split(',').filter(Boolean);
const K = Number(opt('k', 5));
if (!BUNDLES || !OUT) {
  console.error('사용법: node experiments/bundle-summary.mjs --bundles <pair-bundles.csv가 있는 폴더> --xor <versions.csv> --out <폴더>');
  process.exit(2);
}
function readCsv(file) {
  const lines = fs.readFileSync(file, 'utf8').replace(/^﻿/, '').split(/\r?\n/).filter(Boolean);
  const split = (line) => {
    const out = []; let cur = ''; let q = false;
    for (let i = 0; i < line.length; i++) {
      const c = line[i];
      if (q) { if (c === '"' && line[i + 1] === '"') { cur += '"'; i++; } else if (c === '"') q = false; else cur += c; }
      else if (c === '"') q = true; else if (c === ',') { out.push(cur); cur = ''; } else cur += c;
    }
    out.push(cur); return out;
  };
  const header = split(lines[0]);
  return lines.slice(1).map((l) => Object.fromEntries(split(l).map((v, i) => [header[i], v])));
}
const csvCell = (v) => (v == null ? '' : /[",\n]/.test(String(v)) ? `"${String(v).replace(/"/g, '""')}"` : String(v));

const actual = new Map();
for (const f of many('xor')) for (const r of readCsv(f)) actual.set(`${r.series}#${r.version}`, r);
const seriesNames = [...new Set([...actual.keys()].map((k) => k.split('#')[0]))]
  .filter((s) => !ONLY.length || ONLY.some((p) => s.startsWith(p)));
const pairs = readCsv(path.join(BUNDLES, 'pair-bundles.csv')).filter((r) => seriesNames.includes(r.series));
const parts = readCsv(path.join(BUNDLES, 'bundle-parts.csv')).filter((r) => seriesNames.includes(r.series));

const rows = [];
for (const p of pairs) {
  const version = Number(p.to);
  const a = actual.get(`${p.series}#${version}`);
  const mine = parts.filter((x) => x.series === p.series && Number(x.to) === version);
  const sum = (filter) => mine.filter(filter).reduce((acc, x) => acc + Number(x.stored_bytes), 0);
  const count = (filter) => mine.filter(filter).length;
  const isMedia = (x) => x.category === 'media';
  const renamed = (x) => x.renamed_from !== '';
  const bundle = p.bundle_size === '' ? null : Number(p.bundle_size);
  const renamedBytes = sum((x) => x.op === 'FULL' && renamed(x));
  rows.push({
    series: p.series, version, type: a?.version_type ?? '', stored: a ? Number(a.stored_size) : null, original: Number(p.original_size),
    snapshot: Number(p.snapshot_size), bundle, verified: p.verified,
    patchN: count((x) => x.op === 'PATCH'), patchB: sum((x) => x.op === 'PATCH'),
    fullN: count((x) => x.op === 'FULL'), fullB: sum((x) => x.op === 'FULL'),
    fullMediaNewN: count((x) => x.op === 'FULL' && isMedia(x) && !renamed(x)), fullMediaNewB: sum((x) => x.op === 'FULL' && isMedia(x) && !renamed(x)),
    fullRenamedN: count((x) => x.op === 'FULL' && renamed(x)), fullRenamedB: renamedBytes,
    fullOtherB: sum((x) => x.op === 'FULL' && !isMedia(x) && !renamed(x)),
    bytesN: count((x) => x.op === 'BYTES'), bytesB: sum((x) => x.op === 'BYTES'),
    deleteN: count((x) => x.op === 'DELETE'), deleteMediaN: count((x) => x.op === 'DELETE' && isMedia(x)),
    overhead: bundle == null ? null : bundle - mine.reduce((acc, x) => acc + Number(x.stored_bytes), 0),
    renameAware: bundle == null ? null : bundle - renamedBytes,
  });
}
rows.sort((x, y) => (x.series < y.series ? -1 : x.series > y.series ? 1 : x.version - y.version));
const header = Object.keys(rows[0] ?? { series: '' });
fs.writeFileSync(path.join(OUT, 'bundle-versions.csv'), '﻿' + [header, ...rows.map((r) => header.map((h) => r[h]))]
  .map((r) => r.map(csvCell).join(',')).join('\n') + '\n');

// 서버 규칙(K + 누적 크기 규칙)을 따라 저장량 계산
function storageOf(deltas, snaps) {
  let total = 0, since = 0, accumulated = 0, snapshots = 0;
  for (let i = 0; i < snaps.length; i++) {
    if (i === 0 || deltas[i] == null || (K > 0 && since >= K - 1) || accumulated + deltas[i] >= snaps[i]) {
      total += snaps[i]; since = 0; accumulated = 0; snapshots++;
    } else { total += deltas[i]; since++; accumulated += deltas[i]; }
  }
  return { total, snapshots };
}

const KB = (b) => (b == null ? '—' : (b / 1024).toFixed(b < 10240 ? 1 : 0));
const md = ['# 차분 묶음 구성 (bundle-summary.mjs가 만듦)', '',
  '크기는 KB, 묶음(zip) 안에서 압축된 크기. "저장"은 서버가 실제로 저장한 방식(S=스냅샷, D=변경분)과 크기. 묶음 열은 서버의 저장 방식과 상관없이 그 버전을 직전 버전에 대한 변경분으로 만들었을 때의 크기다.',
  'FULL 그림(새) = 이번에 처음 들어온 그림, FULL 이름만 바뀜 = 앞 버전에 다른 이름으로 있던 파트(Office가 번호를 다시 매김), DELETE = 빠진 파트 수(그중 그림).', ''];
let mismatches = 0;
for (const s of seriesNames) {
  const list = rows.filter((r) => r.series === s);
  if (!list.length) continue;
  md.push(`## ${s}`, '', '| 버전 | 저장 | 원본 | 묶음 | PATCH 개/KB | FULL 그림(새) 개/KB | FULL 이름만 바뀜 개/KB | FULL 기타 KB | BYTES 개/KB | DELETE 개(그림) |',
    '|---|---|---|---|---|---|---|---|---|---|');
  for (const r of list) {
    if (r.type === 'DIFF' && r.stored !== r.bundle) mismatches++;
    md.push(`| v${r.version} | ${r.type[0] ?? '?'} ${KB(r.stored)} | ${KB(r.original)} | ${KB(r.bundle)} | ${r.patchN}/${KB(r.patchB)} | ${r.fullMediaNewN}/${KB(r.fullMediaNewB)} | ${r.fullRenamedN}/${KB(r.fullRenamedB)} | ${KB(r.fullOtherB)} | ${r.bytesN}/${KB(r.bytesB)} | ${r.deleteN}(${r.deleteMediaN}) |`);
  }
  // list에는 v1 행(pair-bundles.csv의 from=0, 묶음 없음)부터 들어 있다
  const snaps = list.map((r) => r.snapshot), deltas = list.map((r) => r.bundle), aware = list.map((r) => r.renameAware);
  const actualSum = [...actual.values()].filter((x) => x.series === s).reduce((acc, x) => acc + Number(x.stored_size), 0);
  const full = [...actual.values()].filter((x) => x.series === s).reduce((acc, x) => acc + Number(x.original_size), 0);
  const sim = storageOf(deltas, snaps), simAware = storageOf(aware, snaps);
  const tot = (k) => list.reduce((acc, r) => acc + (r[k] ?? 0), 0);
  md.push('', `- 19개 쌍 합계: PATCH ${KB(tot('patchB'))}KB, FULL 그림(새) ${KB(tot('fullMediaNewB'))}KB, FULL 이름만 바뀜 ${KB(tot('fullRenamedB'))}KB, FULL 기타 ${KB(tot('fullOtherB'))}KB, DELETE ${tot('deleteN')}개`,
    `- 저장량: 원본 통째 ${KB(full)}KB, 서버 실측 ${KB(actualSum)}KB(절감 ${((1 - actualSum / full) * 100).toFixed(1)}%), 같은 규칙의 모의 계산 ${KB(sim.total)}KB(스냅샷 ${sim.snapshots}개)`,
    `- (계산) 이름 바뀜 인식: ${KB(simAware.total)}KB(절감 ${((1 - simAware.total / full) * 100).toFixed(1)}%, 스냅샷 ${simAware.snapshots}개)`, '');
}
md.splice(4, 0, `서버 실측의 변경분 버전 크기와 이 묶음 크기가 다른 버전: ${mismatches}개`, '');
fs.writeFileSync(path.join(OUT, 'bundle-summary.md'), md.join('\n') + '\n');
console.log(`계열 ${seriesNames.length}개, 버전 ${rows.length}개, 서버 실측과 크기가 다른 변경분 ${mismatches}개 → ${OUT}`);
