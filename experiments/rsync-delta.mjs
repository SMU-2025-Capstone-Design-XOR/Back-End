// experiments/rsync-delta.mjs
// block 단위 delta(rsync 방식)와 이 시스템(파트 단위 차분)의 비교 (결과.md 9장). 서버 없이 오프라인으로 돈다.
//
// 실행 (Back-End/ 에서):
//   node experiments/rsync-delta.mjs --dataset ../docs/experiments/dataset --dataset ../docs/experiments/dataset-scenarios \
//        --xor ../docs/experiments/raw/versions.csv --xor ../docs/experiments/raw-scenarios/versions.csv \
//        --pairs ../docs/experiments/raw-rsync/pair-bundles.csv --out ../docs/experiments/raw-rsync
//   선택: --only <계열 이름 앞부분>  --blocks sqrt,512,2048,8192  --k 5
//   (--pairs는 BundleCompositionExperiment가 만든 pair-bundles.csv. 연속한 모든 버전 쌍의 이 시스템 차분 묶음 크기와 스냅샷 크기)
//
// rsync 알고리즘(Tridgell & Mackerras 1996)을 그대로 구현한다:
//   받는 쪽(이전 본 v(n-1)을 가진 쪽)이 이전 본을 고정 크기 블록으로 나눠 블록마다 약한 체크섬(rsync의 롤링 합 s1, s2)과
//   강한 해시(MD5)를 보내면, 보내는 쪽이 새 본 v(n)을 한 바이트씩 굴리며 약한 체크섬 → 강한 해시 순으로 일치 블록을 찾고,
//   일치하면 블록 번호를, 아니면 리터럴 바이트를 보낸다. 같은 약한 체크섬 후보가 여럿이면 직전 일치 블록의 다음 블록을 먼저 고른다.
//   이전 본의 마지막 짧은 블록은 새 본의 끝부분과 길이가 같을 때만 비교한다(rsync와 같다).
//   delta로 v(n)을 다시 만들어 원본과 바이트 단위로 같은지 확인하고, 다르면 그 결과는 쓰지 않는다(verified=false로 남기고 집계에서 뺀다).
//
// 크기 계산(rsync 3.x 프로토콜을 따름):
//   delta_raw  = 리터럴 바이트 + 리터럴 조각(최대 32KB)마다 4바이트 + 일치 블록마다 4바이트 + 끝 표시 4바이트 + 파일 전체 MD5 16바이트
//   delta_z    = 리터럴 전체를 deflate(수준 6)한 크기 + 압축 리터럴 16KB마다 2바이트 + 연속 일치 구간마다 3바이트 + 끝 1바이트 + MD5 16바이트
//                (rsync -z의 토큰 형식을 따른 근사. 실제 rsync는 일치한 블록의 내용도 압축기 사전에 넣으므로 리터럴이 이보다 조금 더 줄 수 있다)
//   signature  = 블록마다 약한 체크섬 4바이트 + 강한 해시 s2length 바이트(rsync의 sum_sizes_sqroot 공식, 2~16바이트) — 받는 쪽이 보내는 양
//   블록 크기 sqrt = rsync 기본값(이전 본 크기의 제곱근 근처를 8의 배수로 내림, 최소 700바이트, 최대 128KB)
//
// 결과 (--out 폴더):
//   rsync-pairs.csv           쌍 × 블록 크기마다 리터럴, 일치 수, delta_raw, delta_z, signature, 검증 결과
//   rsync-regions.csv         문서 파일(OOXML) 쌍마다(블록 sqrt) 새 본의 zip 영역별 크기와 그중 리터럴(= rsync가 못 찾은) 바이트
//   ooxml-stability.csv       문서 파일 쌍마다 파트가 "내용 그대로 / 압축 바이트까지 그대로 / 위치까지 그대로"인 개수
//   rsync-storage.csv         계열 × 블록 크기마다 저장량(같은 스냅샷 규칙)과 전송량 비교
//   rsync-tables.md           유형 묶음별 표
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';
import { createHash } from 'node:crypto';

const args = process.argv.slice(2);
const many = (name) => args.flatMap((a, i) => (a === `--${name}` ? [args[i + 1]] : []));
const opt = (name, fallback) => { const i = args.indexOf(`--${name}`); return i >= 0 ? args[i + 1] : fallback; };
const DATASETS = many('dataset');
const XOR_CSVS = many('xor');
const PAIRS_CSVS = many('pairs');
const OUT = opt('out');
const ONLY = opt('only', '');
const BLOCKS = opt('blocks', 'sqrt,512,2048,8192').split(',');
const K = Number(opt('k', 5));
if (!DATASETS.length || !OUT) {
  console.error('사용법: node experiments/rsync-delta.mjs --dataset <폴더> [--dataset …] --xor <versions.csv> [--xor …] --pairs <pair-bundles.csv> --out <폴더>');
  process.exit(2);
}
fs.mkdirSync(OUT, { recursive: true });

const md5 = (buf) => createHash('md5').update(buf).digest();
const csvCell = (v) => (v == null ? '' : /[",\n]/.test(String(v)) ? `"${String(v).replace(/"/g, '""')}"` : String(v));
const writeCsv = (file, header, rows) => fs.writeFileSync(path.join(OUT, file),
  '﻿' + [header, ...rows].map((r) => r.map(csvCell).join(',')).join('\n') + '\n');
function readCsv(file) {
  const lines = fs.readFileSync(file, 'utf8').replace(/^﻿/, '').split(/\r?\n/).filter(Boolean);
  const split = (line) => { // 따옴표 칸 지원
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

// ───────── rsync ─────────
const MAX_BLOCK = 1 << 17; // 프로토콜 30 이상의 MAX_BLOCK_SIZE
const BLOCK_SIZE = 700;
// rsync generator.c sum_sizes_sqroot
function rsyncSizes(len, fixed) {
  let blength;
  if (fixed) blength = fixed;
  else if (len <= BLOCK_SIZE * BLOCK_SIZE) blength = BLOCK_SIZE;
  else {
    let c = 1, l = len;
    while ((l = Math.floor(l / 4)) > 0) c *= 2;
    if (c >= MAX_BLOCK) blength = MAX_BLOCK;
    else {
      blength = 0;
      do { blength |= c; if (len < blength * blength) blength &= ~c; c >>= 1; } while (c >= 8);
      blength = Math.max(blength, BLOCK_SIZE);
    }
  }
  let b = 10; // BLOCKSUM_BIAS
  for (let l = len; (l = Math.floor(l / 2)) > 0;) b += 2;
  for (let c = blength; (c >>= 1) && b;) b--;
  const s2length = Math.min(16, Math.max(2, Math.floor((b + 1 - 32 + 7) / 8)));
  return { blength, s2length };
}

// 이전 본의 블록 서명
function signature(old, blength) {
  const count = Math.ceil(old.length / blength);
  const weak = new Uint32Array(count), strong = new Array(count), lens = new Int32Array(count);
  const heads = new Int32Array(1 << 16).fill(-1), next = new Int32Array(count).fill(-1);
  for (let i = 0; i < count; i++) {
    const start = i * blength, end = Math.min(old.length, start + blength);
    let s1 = 0, s2 = 0;
    for (let p = start; p < end; p++) { s1 = (s1 + old[p]) & 0xFFFF; s2 = (s2 + s1) & 0xFFFF; }
    weak[i] = (s1 | (s2 << 16)) >>> 0;
    strong[i] = md5(old.subarray(start, end));
    lens[i] = end - start;
    const tag = (s1 + s2) & 0xFFFF;
    next[i] = heads[tag]; heads[tag] = i; // 같은 꼬리표의 블록 목록 (앞 번호가 뒤에 오지만 아래에서 직전+1을 먼저 찾는다)
  }
  return { count, weak, strong, lens, heads, next };
}

// 새 본에 대한 delta: ops = [{ lit: [start, end] } | { block: i }]
function makeDelta(old, neu, blength) {
  const sig = signature(old, blength);
  const ops = [];
  let litStart = 0, pos = 0, lastMatch = -2;
  const n = neu.length;
  const findBlock = (s1, s2, at, len) => {
    const weak = (s1 | (s2 << 16)) >>> 0;
    let best = -1, strongHere = null;
    for (let i = sig.heads[(s1 + s2) & 0xFFFF]; i !== -1; i = sig.next[i]) {
      if (sig.weak[i] !== weak || sig.lens[i] !== len) continue;
      strongHere ??= md5(neu.subarray(at, at + len));
      if (!strongHere.equals(sig.strong[i])) continue;
      if (i === lastMatch + 1) return i;
      if (best === -1 || i < best) best = i;
    }
    return best;
  };
  if (sig.count && n >= blength) {
    let s1 = 0, s2 = 0;
    for (let p = 0; p < blength; p++) { s1 = (s1 + neu[p]) & 0xFFFF; s2 = (s2 + s1) & 0xFFFF; }
    while (pos + blength <= n) {
      const hit = findBlock(s1, s2, pos, blength);
      if (hit >= 0) {
        if (litStart < pos) ops.push({ lit: [litStart, pos] });
        ops.push({ block: hit });
        lastMatch = hit;
        pos += blength; litStart = pos;
        if (pos + blength <= n) {
          s1 = 0; s2 = 0;
          for (let p = pos; p < pos + blength; p++) { s1 = (s1 + neu[p]) & 0xFFFF; s2 = (s2 + s1) & 0xFFFF; }
        }
        continue;
      }
      if (pos + blength >= n) { pos++; break; }
      const out = neu[pos], inn = neu[pos + blength];
      s1 = (s1 - out + inn) & 0xFFFF;
      s2 = (s2 - blength * out + s1) & 0xFFFF;
      pos++;
    }
  }
  // 끝부분: 이전 본의 마지막 짧은 블록과 길이가 같으면 비교한다
  const last = sig.count - 1;
  if (last >= 0 && sig.lens[last] < blength) {
    const len = sig.lens[last], at = n - len;
    if (at >= litStart && at >= 0 && md5(neu.subarray(at, n)).equals(sig.strong[last])) {
      if (litStart < at) ops.push({ lit: [litStart, at] });
      ops.push({ block: last });
      litStart = n;
    }
  }
  if (litStart < n) ops.push({ lit: [litStart, n] });
  return { ops, sig };
}

function applyDelta(old, neu, ops, blength) {
  const pieces = ops.map((o) => (o.lit ? neu.subarray(o.lit[0], o.lit[1]) // 리터럴은 보낸 바이트 그대로
    : old.subarray(o.block * blength, Math.min(old.length, (o.block + 1) * blength))));
  return Buffer.concat(pieces);
}

function deltaSizes(neu, ops, sig, s2length) {
  let literal = 0, litChunks = 0, matches = 0, runs = 0, prev = -2;
  const litParts = [];
  for (const o of ops) {
    if (o.lit) {
      const len = o.lit[1] - o.lit[0];
      literal += len; litChunks += Math.ceil(len / 32768);
      litParts.push(neu.subarray(o.lit[0], o.lit[1]));
      prev = -2;
    } else {
      matches++;
      if (o.block !== prev + 1) runs++;
      prev = o.block;
    }
  }
  const deflated = literal ? zlib.deflateRawSync(Buffer.concat(litParts), { level: 6 }).length : 0;
  return {
    literal, litChunks, matches, runs,
    raw: literal + 4 * litChunks + 4 * matches + 4 + 16,
    z: deflated + 2 * Math.ceil(deflated / 16384) + 3 * runs + 1 + 16,
    signature: sig.count * (4 + s2length),
  };
}

// ───────── zip 구조 (원인 분석용) ─────────
function zipLayout(buf) {
  let eocd = buf.length - 22;
  while (eocd >= 0 && buf.readUInt32LE(eocd) !== 0x06054b50) eocd--;
  if (eocd < 0) return null;
  const count = buf.readUInt16LE(eocd + 10);
  const cdStart = buf.readUInt32LE(eocd + 16);
  let p = cdStart;
  const parts = [];
  for (let i = 0; i < count; i++) {
    const method = buf.readUInt16LE(p + 10), compSize = buf.readUInt32LE(p + 20);
    const nameLen = buf.readUInt16LE(p + 28), extraLen = buf.readUInt16LE(p + 30), commentLen = buf.readUInt16LE(p + 32);
    const local = buf.readUInt32LE(p + 42);
    const name = buf.toString('utf8', p + 46, p + 46 + nameLen);
    p += 46 + nameLen + extraLen + commentLen;
    const dataStart = local + 30 + buf.readUInt16LE(local + 26) + buf.readUInt16LE(local + 28);
    const data = buf.subarray(dataStart, dataStart + compSize);
    const raw = method === 0 ? data : zlib.inflateRawSync(data);
    parts.push({ name, local, dataStart, dataEnd: dataStart + compSize, compHash: md5(data).toString('hex'), rawHash: md5(raw).toString('hex') });
  }
  return { parts, cdStart, end: buf.length };
}

// ───────── 데이터셋 ─────────
const seriesList = DATASETS.flatMap((ds) => fs.readdirSync(ds, { withFileTypes: true })
  .filter((d) => d.isDirectory() && !d.name.startsWith('_') && fs.existsSync(path.join(ds, d.name, 'meta.json')))
  .map((d) => {
    const meta = JSON.parse(fs.readFileSync(path.join(ds, d.name, 'meta.json'), 'utf8').replace(/^﻿/, ''));
    const files = fs.readdirSync(path.join(ds, d.name)).filter((n) => /^v\d+\./.test(n)).sort().map((n) => path.join(ds, d.name, n));
    return { name: d.name, meta, files };
  }))
  .filter((s) => !ONLY || s.name.startsWith(ONLY));

const IMAGE_SERIES = /^(docx-img|pptx-img)/;
function groupOf(s) {
  const t = s.meta.type;
  if (['txt', 'csv', 'json'].includes(t)) return '일반 텍스트 파일';
  if (t === 'git') return '일반 텍스트 파일(git 이력)';
  if (['png', 'pdf'].includes(t)) return '바이너리(png, pdf)';
  if (s.meta.group === 'scenario') return IMAGE_SERIES.test(s.name) ? '문서 파일: 그림 넣기·빼기·바꾸기(8장)' : '문서 파일: 표·도형·차트·시트(8장)';
  return IMAGE_SERIES.test(s.name) ? '문서 파일: 그림 든 문서의 글 수정' : '문서 파일: 글 수정';
}
const GROUP_ORDER = ['일반 텍스트 파일', '일반 텍스트 파일(git 이력)', '문서 파일: 글 수정', '문서 파일: 그림 든 문서의 글 수정',
  '문서 파일: 그림 넣기·빼기·바꾸기(8장)', '문서 파일: 표·도형·차트·시트(8장)', '바이너리(png, pdf)'];

// 이 시스템의 실측(versions.csv)과 쌍별 묶음 크기(pair-bundles.csv)
const xorActual = new Map(); // series → [{ version, type, stored, original }]
for (const f of XOR_CSVS) for (const r of readCsv(f)) {
  if (!xorActual.has(r.series)) xorActual.set(r.series, []);
  xorActual.get(r.series)[Number(r.version) - 1] = { type: r.version_type, stored: Number(r.stored_size), original: Number(r.original_size) };
}
const pairInfo = new Map(); // series → [index(=to-1)] = { snapshot, bundle|null }
for (const f of PAIRS_CSVS) for (const r of readCsv(f)) {
  if (!pairInfo.has(r.series)) pairInfo.set(r.series, []);
  pairInfo.get(r.series)[Number(r.to) - 1] = {
    snapshot: Number(r.snapshot_size),
    bundle: r.bundle_size && r.verified === 'true' ? Number(r.bundle_size) : null,
  };
}

// 같은 스냅샷 규칙으로 저장량 계산. deltas[i] = 버전 i(0부터)를 차분으로 저장할 때의 크기(null = 만들 수 없음), snaps[i] = 스냅샷 크기
// rule2 = 이 시스템의 누적 크기 규칙(마지막 스냅샷 이후 차분 합 + 이번 차분 ≥ 스냅샷 크기 → 스냅샷)
function storageOf(deltas, snaps, k, rule2) {
  let total = 0, sinceSnap = 0, accumulated = 0, snapshots = 0;
  for (let i = 0; i < snaps.length; i++) {
    const forced = i === 0 || deltas[i] == null || (k > 0 && sinceSnap >= k - 1)
      || (rule2 && accumulated + deltas[i] >= snaps[i]);
    if (forced) { total += snaps[i]; sinceSnap = 0; accumulated = 0; snapshots++; }
    else { total += deltas[i]; sinceSnap++; accumulated += deltas[i]; }
  }
  return { total, snapshots };
}

// ───────── 실행 ─────────
const pairRows = [], regionRows = [], stabilityRows = [], storageRows = [];
const started = Date.now();
let failed = 0;
for (const s of seriesList) {
  const t0 = Date.now();
  const bufs = s.files.map((f) => fs.readFileSync(f));
  const isZip = ['docx', 'xlsx', 'pptx'].includes(s.meta.ext);
  const perBlock = new Map(BLOCKS.map((b) => [b, { raw: [null], z: [null], sig: [0], ok: true }]));
  for (let i = 1; i < bufs.length; i++) {
    const old = bufs[i - 1], neu = bufs[i];
    for (const b of BLOCKS) {
      const { blength, s2length } = rsyncSizes(old.length, b === 'sqrt' ? 0 : Number(b));
      const { ops, sig } = makeDelta(old, neu, blength);
      const verified = applyDelta(old, neu, ops, blength).equals(neu);
      if (!verified) { failed++; console.log(`  검증 실패: ${s.name} v${i}→v${i + 1} 블록 ${b}`); }
      const d = deltaSizes(neu, ops, sig, s2length);
      pairRows.push([s.name, s.meta.type, groupOf(s), i, i + 1, b, blength, old.length, neu.length, d.literal, d.matches, d.runs,
        d.litChunks, d.raw, d.z, d.signature, verified]);
      const acc = perBlock.get(b);
      acc.raw.push(verified ? d.raw : null); acc.z.push(verified ? d.z : null); acc.sig.push(d.signature);
      if (!verified) acc.ok = false;

      // 원인 분석: 문서 파일, rsync 기본 블록 크기에서 리터럴이 zip의 어느 영역에서 나왔는가
      if (isZip && b === 'sqrt') {
        const lo = zipLayout(old), ln = zipLayout(neu);
        const prevByName = new Map(lo.parts.map((p) => [p.name, p]));
        const regions = []; // [start, end, region]
        let cursor = 0;
        for (const p of [...ln.parts].sort((a, c) => a.local - c.local)) {
          if (p.local > cursor) regions.push([cursor, p.local, '기타']);
          regions.push([p.local, p.dataStart, '파트 머리글']);
          const before = prevByName.get(p.name);
          // 같은 이름·같은 내용 / 이전 본의 다른 이름 파트와 내용이 같음(Office가 그림 번호를 다시 매긴 경우) / 이름은 있었는데 내용이 새것 / 이름도 내용도 새것
          const region = before && before.rawHash === p.rawHash ? '안 바뀐 파트'
            : lo.parts.some((q) => q.rawHash === p.rawHash) ? '이름만 바뀐 파트'
              : before ? '바뀐 파트' : '새 파트';
          regions.push([p.dataStart, p.dataEnd, region]);
          cursor = p.dataEnd;
        }
        if (ln.cdStart > cursor) regions.push([cursor, ln.cdStart, '기타']);
        regions.push([ln.cdStart, ln.end, '중앙 디렉터리']);
        const totals = new Map();
        const add = (region, key, n) => { if (!totals.has(region)) totals.set(region, { bytes: 0, literal: 0 }); totals.get(region)[key] += n; };
        for (const [a, c, region] of regions) add(region, 'bytes', c - a);
        // 리터럴 구간과 영역의 겹침
        let ri = 0;
        for (const o of ops) {
          if (!o.lit) continue;
          let [a, c] = o.lit;
          while (ri > 0 && regions[ri][0] > a) ri--;
          for (let j = ri; j < regions.length && a < c; j++) {
            const [ra, rc, region] = regions[j];
            if (rc <= a) { ri = j + 1; continue; }
            const overlap = Math.min(c, rc) - Math.max(a, ra);
            if (overlap > 0) add(region, 'literal', overlap);
            if (rc >= c) break;
          }
        }
        for (const [region, v] of totals) regionRows.push([s.name, groupOf(s), i, i + 1, region, v.bytes, v.literal]);

        const unchanged = ln.parts.filter((p) => prevByName.get(p.name)?.rawHash === p.rawHash);
        stabilityRows.push([s.name, groupOf(s), i, i + 1, ln.parts.length, unchanged.length,
          unchanged.filter((p) => prevByName.get(p.name).compHash === p.compHash).length,
          unchanged.filter((p) => prevByName.get(p.name).local === p.local).length,
          ln.parts.filter((p) => prevByName.has(p.name) && prevByName.get(p.name).rawHash !== p.rawHash).length,
          ln.parts.filter((p) => !prevByName.has(p.name)).length,
          lo.parts.filter((p) => !ln.parts.some((q) => q.name === p.name)).length]);
      }
    }
  }

  // 저장량·전송량 (같은 스냅샷 규칙)
  const actual = xorActual.get(s.name);
  const pinfo = pairInfo.get(s.name);
  if (!actual || !pinfo || actual.length !== bufs.length || pinfo.length !== bufs.length) {
    console.log(`  ${s.name}: 이 시스템의 실측 또는 쌍별 묶음 자료가 없어 저장량 비교를 건너뜀`);
  } else {
    const snaps = pinfo.map((p) => p.snapshot);
    const xorDeltas = pinfo.map((p, i) => (i === 0 ? null : p.bundle));
    const full = bufs.reduce((a, b) => a + b.length, 0);
    const xorActualSum = actual.reduce((a, r) => a + r.stored, 0);
    const xorK = storageOf(xorDeltas, snaps, K, false);
    const xorR = storageOf(xorDeltas, snaps, K, true);
    const upload = bufs.slice(1).reduce((a, b) => a + b.length, 0); // v2…v20: 이 시스템은 파일 전체를 올린다
    for (const b of BLOCKS) {
      const acc = perBlock.get(b);
      const rK = storageOf(acc.z, snaps, K, false), rR = storageOf(acc.z, snaps, K, true);
      const rRawK = storageOf(acc.raw, snaps, K, false);
      const sum = (list) => list.slice(1).reduce((a, x) => a + (x ?? 0), 0);
      storageRows.push([s.name, s.meta.type, groupOf(s), b, bufs.length, full, xorActualSum, actual.filter((r) => r.type === 'SNAPSHOT').length,
        xorR.total, xorR.snapshots, xorK.total, xorK.snapshots, rRawK.total, rK.total, rK.snapshots, rR.total, rR.snapshots,
        upload, sum(acc.raw), sum(acc.z), sum(acc.sig), acc.ok]);
    }
  }
  console.log(`${s.name}: ${bufs.length - 1}쌍 × 블록 ${BLOCKS.length}가지 (${((Date.now() - t0) / 1000).toFixed(1)}초)`);
}

writeCsv('rsync-pairs.csv', ['series', 'type', 'group', 'from', 'to', 'block', 'block_size', 'old_size', 'new_size', 'literal', 'matches',
  'match_runs', 'literal_chunks', 'delta_raw', 'delta_z', 'signature', 'verified'], pairRows);
writeCsv('rsync-regions.csv', ['series', 'group', 'from', 'to', 'region', 'bytes_in_new', 'literal_bytes'], regionRows);
writeCsv('ooxml-stability.csv', ['series', 'group', 'from', 'to', 'parts', 'unchanged_content', 'unchanged_same_compressed_bytes',
  'unchanged_same_offset', 'changed', 'added', 'removed'], stabilityRows);
writeCsv('rsync-storage.csv', ['series', 'type', 'group', 'block', 'versions', 'full_sum', 'xor_actual', 'xor_actual_snapshots',
  'xor_sim_rule2', 'xor_sim_rule2_snapshots', 'xor_sim_k_only', 'xor_sim_k_only_snapshots', 'rsync_raw_k_only', 'rsync_z_k_only',
  'rsync_z_k_only_snapshots', 'rsync_z_rule2', 'rsync_z_rule2_snapshots', 'xor_upload_bytes', 'rsync_upload_raw', 'rsync_upload_z',
  'rsync_signature_bytes', 'all_verified'], storageRows);

// ───────── 표 ─────────
const pct = (x) => `${(x * 100).toFixed(1)}%`;
const kb = (x) => Math.round(x / 1024).toLocaleString('en-US');
const md = [];
md.push('# rsync 방식과의 비교 표 (rsync-delta.mjs가 만듦)', '', `검증 실패 ${failed}쌍. K=${K}. 절감률 = 1 − 저장량 ÷ 버전마다 원본 통째 저장.`, '');
for (const b of BLOCKS) {
  md.push(`## 블록 ${b}: 저장량(같은 스냅샷 규칙)`, '',
    '| 묶음 | 계열 | 원본 통째 KB | 이 시스템 실측 KB | 이 시스템 K만 KB | rsync K만 KB | rsync K+누적 규칙 KB | 절감률: 이 시스템 실측 / rsync K+누적 | 절감률: 이 시스템 K만 / rsync K만 |',
    '|---|---|---|---|---|---|---|---|---|');
  const rows = storageRows.filter((r) => r[3] === b);
  for (const g of GROUP_ORDER) {
    const list = rows.filter((r) => r[2] === g);
    if (!list.length) continue;
    const S = (i) => list.reduce((a, r) => a + r[i], 0);
    md.push(`| ${g} | ${list.length} | ${kb(S(5))} | ${kb(S(6))} | ${kb(S(10))} | ${kb(S(13))} | ${kb(S(15))} | ${pct(1 - S(6) / S(5))} / ${pct(1 - S(15) / S(5))} | ${pct(1 - S(10) / S(5))} / ${pct(1 - S(13) / S(5))} |`);
  }
  md.push('');
}
md.push('## 계열별 (블록 sqrt)', '', '| 계열 | 묶음 | 원본 통째 KB | 이 시스템 실측 KB (스냅샷 수) | rsync K+누적 KB (스냅샷 수) | rsync K만 KB | 이 시스템 K만 KB |', '|---|---|---|---|---|---|---|');
for (const r of storageRows.filter((x) => x[3] === 'sqrt')) {
  md.push(`| ${r[0]} | ${r[2]} | ${kb(r[5])} | ${kb(r[6])} (${r[7]}) | ${kb(r[15])} (${r[16]}) | ${kb(r[13])} | ${kb(r[10])} |`);
}
// 변경분 하나끼리: 스냅샷 규칙과 무관하게, 이 시스템이 묶음을 만들 수 있는 모든 쌍에서 묶음 크기와 rsync delta 크기를 더한다
md.push('', '## 변경분 하나끼리 비교 (스냅샷 규칙 없이, 이 시스템이 묶음을 만든 모든 쌍)', '',
  '| 묶음 | 쌍 | 새 본 크기 합 KB | 이 시스템 묶음 KB | rsync -z KB (sqrt) | rsync -z KB (512) | rsync 압축 안 함 KB (sqrt) | rsync −z ÷ 이 시스템 (sqrt) |', '|---|---|---|---|---|---|---|---|');
for (const g of GROUP_ORDER) {
  let n = 0, size = 0, xor = 0, zs = 0, z512 = 0, raw = 0;
  for (const r of pairRows.filter((x) => x[2] === g && x[5] === 'sqrt')) {
    const bundle = pairInfo.get(r[0])?.[r[4] - 1]?.bundle;
    if (bundle == null) continue;
    const r512 = pairRows.find((x) => x[0] === r[0] && x[4] === r[4] && x[5] === '512');
    n++; size += r[8]; xor += bundle; zs += r[14]; raw += r[13]; z512 += r512 ? r512[14] : 0;
  }
  if (n) md.push(`| ${g} | ${n} | ${kb(size)} | ${kb(xor)} | ${kb(zs)} | ${kb(z512)} | ${kb(raw)} | ${(zs / xor).toFixed(2)}배 |`);
}
md.push('', '바이너리(png, pdf)는 이 시스템이 묶음을 만들지 않으므로(늘 스냅샷) 이 표에 없다.');

// 원인: 문서 파일에서 rsync가 일치 블록을 못 찾은 바이트(리터럴)가 zip의 어느 영역에 있었나
md.push('', '## 원인 1: 문서 파일에서 rsync의 리터럴 바이트가 zip의 어디서 나왔나 (블록 sqrt, 모든 쌍 합)', '',
  '| 묶음 | 영역 | 새 본에서의 크기 KB | 그중 리터럴 KB | 리터럴 비율 | 전체 리터럴 중 비중 |', '|---|---|---|---|---|---|');
for (const g of GROUP_ORDER) {
  const list = regionRows.filter((r) => r[1] === g);
  if (!list.length) continue;
  const byRegion = new Map();
  for (const r of list) { const v = byRegion.get(r[4]) ?? [0, 0]; v[0] += r[5]; v[1] += r[6]; byRegion.set(r[4], v); }
  const litTotal = [...byRegion.values()].reduce((a, v) => a + v[1], 0);
  for (const region of ['안 바뀐 파트', '바뀐 파트', '새 파트', '이름만 바뀐 파트', '파트 머리글', '중앙 디렉터리', '기타']) {
    const v = byRegion.get(region);
    if (!v) continue;
    md.push(`| ${g} | ${region} | ${kb(v[0])} | ${kb(v[1])} | ${pct(v[0] ? v[1] / v[0] : 0)} | ${pct(litTotal ? v[1] / litTotal : 0)} |`);
  }
}
md.push('', '## 원인 2: 안 바뀐 파트는 압축 바이트도 같은가, 위치도 같은가 (모든 쌍 합)', '',
  '| 묶음 | 파트 수 | 내용이 안 바뀐 파트 | 그중 압축 바이트까지 같음 | 그중 zip 안 위치까지 같음 | 바뀐 파트 | 새 이름 | 사라진 이름 |', '|---|---|---|---|---|---|---|---|');
for (const g of GROUP_ORDER) {
  const list = stabilityRows.filter((r) => r[1] === g);
  if (!list.length) continue;
  const S = (i) => list.reduce((a, r) => a + r[i], 0);
  md.push(`| ${g} | ${S(4)} | ${S(5)} | ${S(6)} (${pct(S(6) / S(5))}) | ${S(7)} (${pct(S(7) / S(5))}) | ${S(8)} | ${S(9)} | ${S(10)} |`);
}

md.push('', '## 전송량 (v2…v20, 블록 sqrt)', '', '| 묶음 | 이 시스템 업로드 KB(파일 전체) | rsync 업로드 KB(delta, 압축 안 함) | rsync 업로드 KB(-z) | rsync 내려받기 KB(블록 서명) |', '|---|---|---|---|---|');
for (const g of GROUP_ORDER) {
  const list = storageRows.filter((r) => r[3] === 'sqrt' && r[2] === g);
  if (!list.length) continue;
  const S = (i) => list.reduce((a, r) => a + r[i], 0);
  md.push(`| ${g} | ${kb(S(17))} | ${kb(S(18))} | ${kb(S(19))} | ${kb(S(20))} |`);
}
fs.writeFileSync(path.join(OUT, 'rsync-tables.md'), md.join('\n') + '\n');
console.log(`완료: 계열 ${seriesList.length}개, 쌍 ${pairRows.length}개(블록 크기 포함), 검증 실패 ${failed} (${((Date.now() - started) / 1000).toFixed(0)}초) → ${OUT}`);
