// experiments/run-storage.mjs
// 저장공간 절감(design.md 5.1), 업로드 처리 시간·복원 지연(5.3), 복원 정확도(5.4) 측정.
// 돌고 있는 서버(local 프로필)에 일회용 계정·동기화 폴더를 만들어 데이터셋의 버전 이력을 순서대로 올리고,
// file_versions 테이블을 SQL로 뽑은 뒤, 모든 버전을 복원해 원본과 대조한다. 끝나면 폴더를 지운다.
//
// 실행 (Back-End/ 에서, 서버와 Docker MySQL이 떠 있어야 한다):
//   node experiments/gen-dataset.mjs ../docs/experiments/dataset
//   powershell -ExecutionPolicy Bypass -File experiments\gen-office.ps1 -Dataset ..\docs\experiments\dataset
//   node experiments/run-storage.mjs --dataset ../docs/experiments/dataset --out ../docs/experiments/raw
// 선택: --base http://localhost:8080  --reps 3 (복원 반복 횟수)  --only txt (계열 이름 앞부분)  --keep (폴더를 남긴다)
//       XOR_DOCKER=<docker 실행 파일>  XOR_MYSQL_CONTAINER=xor-mysql
//
// 데이터셋 폴더는 <계열>/v01.<ext> … vNN.<ext> + meta.json 구조면 무엇이든 된다(실제 문서의 저장본을 모아 둔 폴더도 같다).
//
// 결과 (--out 폴더):
//   versions.csv          버전별 원자료: type, original_size, stored_size, process_millis(이상 DB), gzip_size, upload_wall_ms
//   restore.csv           복원 1회별 원자료: 스냅샷으로부터의 거리, 시간(ms), 대조 결과(bytes | parts | FAIL)
//   storage-summary.csv   계열 × 버전 수(5·10·20·전체)별 저장량과 기준선, 절감률
//   restore-summary.csv   거리별 복원 시간(중앙값·95백분위)과 정확도 집계
//   upload-summary.csv    유형·저장 방식별 process_millis
//
// 버전 수 5·10의 값은 20버전 이력의 앞 5·10버전으로 계산한다. 어떤 버전의 저장 방식·크기는 그 앞 버전들에만 달려 있으므로
// 5버전만 올렸을 때와 같다.
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';
import { createHash, randomBytes } from 'node:crypto';
import { execFileSync } from 'node:child_process';

const args = process.argv.slice(2);
const opt = (name, fallback) => { const i = args.indexOf(`--${name}`); return i >= 0 ? args[i + 1] : fallback; };
const DATASET = opt('dataset');
const OUT = opt('out');
const BASE = opt('base', process.env.XOR_API_BASE || 'http://localhost:8080');
const REPS = Number(opt('reps', 3));
const ONLY = opt('only', '');
const KEEP = args.includes('--keep');
if (!DATASET || !OUT) {
  console.error('사용법: node experiments/run-storage.mjs --dataset <폴더> --out <폴더> [--base URL] [--reps 3] [--only 이름] [--keep]');
  process.exit(2);
}
fs.mkdirSync(OUT, { recursive: true });

const sha256 = (buf) => createHash('sha256').update(buf).digest('hex');
const csvCell = (v) => (v == null ? '' : /[",\n]/.test(String(v)) ? `"${String(v).replace(/"/g, '""')}"` : String(v));
const writeCsv = (file, header, rows) => fs.writeFileSync(path.join(OUT, file),
  '\uFEFF' + [header, ...rows].map((r) => r.map(csvCell).join(',')).join('\n') + '\n');
const pct = (x) => (x * 100).toFixed(1);
function quantile(sorted, q) {
  if (!sorted.length) return null;
  const pos = (sorted.length - 1) * q;
  const lo = Math.floor(pos), hi = Math.ceil(pos);
  return sorted[lo] + (sorted[hi] - sorted[lo]) * (pos - lo);
}

// ───────── zip 파트 읽기 (OOXML의 파트 단위 대조용, 의존성 없음) ─────────
function zipParts(buf) {
  let eocd = buf.length - 22;
  while (eocd >= 0 && buf.readUInt32LE(eocd) !== 0x06054b50) eocd--;
  if (eocd < 0) throw new Error('zip이 아님');
  const count = buf.readUInt16LE(eocd + 10);
  let p = buf.readUInt32LE(eocd + 16);
  const parts = new Map();
  for (let i = 0; i < count; i++) {
    if (buf.readUInt32LE(p) !== 0x02014b50) throw new Error('zip 중앙 디렉터리 오류');
    const method = buf.readUInt16LE(p + 10);
    const compSize = buf.readUInt32LE(p + 20);
    const nameLen = buf.readUInt16LE(p + 28), extraLen = buf.readUInt16LE(p + 30), commentLen = buf.readUInt16LE(p + 32);
    const local = buf.readUInt32LE(p + 42);
    const name = buf.toString('utf8', p + 46, p + 46 + nameLen);
    p += 46 + nameLen + extraLen + commentLen;
    if (name.endsWith('/')) continue;
    const dataStart = local + 30 + buf.readUInt16LE(local + 26) + buf.readUInt16LE(local + 28);
    const data = buf.subarray(dataStart, dataStart + compSize);
    parts.set(name, sha256(method === 0 ? data : zlib.inflateRawSync(data)));
  }
  return parts;
}
function samePartsAs(a, b) {
  try {
    const pa = zipParts(a), pb = zipParts(b);
    if (pa.size !== pb.size) return false;
    for (const [name, hash] of pa) if (pb.get(name) !== hash) return false;
    return true;
  } catch { return false; }
}

// ───────── 데이터셋 읽기 ─────────
const seriesList = fs.readdirSync(DATASET, { withFileTypes: true })
  .filter((d) => d.isDirectory() && !d.name.startsWith('_') && fs.existsSync(path.join(DATASET, d.name, 'meta.json')))
  .map((d) => {
    const meta = JSON.parse(fs.readFileSync(path.join(DATASET, d.name, 'meta.json'), 'utf8').replace(/^\uFEFF/, ''));
    const files = fs.readdirSync(path.join(DATASET, d.name)).filter((n) => /^v\d+\./.test(n)).sort();
    return { name: d.name, meta, files: files.map((n) => path.join(DATASET, d.name, n)), fileName: `${d.name}.${meta.ext}` };
  })
  .filter((s) => !ONLY || s.name.startsWith(ONLY));
if (!seriesList.length) { console.error('데이터셋에 계열이 없습니다:', DATASET); process.exit(2); }
console.log(`계열 ${seriesList.length}개, 서버 ${BASE}`);

// ───────── 서버 ─────────
async function http(method, urlPath, { token, json } = {}) {
  const headers = {};
  if (token) headers.Authorization = `Bearer ${token}`;
  if (json) headers['Content-Type'] = 'application/json';
  const res = await fetch(BASE + urlPath, { method, headers, body: json ? JSON.stringify(json) : undefined });
  const text = await res.text();
  let body = null;
  try { body = JSON.parse(text); } catch { /* JSON 아님 */ }
  return { status: res.status, body, text };
}
const username = `exp_${randomBytes(4).toString('hex')}`;
const password = randomBytes(12).toString('hex'); // 로컬 시험 계정용 임의 값
await http('POST', '/auth/signup', { json: { username, password, email: `${username}@example.test` } });
const login = await http('POST', '/auth/login', { json: { username, password } });
const token = login.body?.token;
if (!token) { console.error(`로그인 실패 (${login.status}). 서버가 ${BASE}에 떠 있는지 확인하세요.`); process.exit(2); }
const userId = Number(JSON.parse(Buffer.from(token.split('.')[1], 'base64url').toString()).sub);
const folderRes = await http('POST', `/users/${userId}/sync-folders`, { token, json: { folderPath: `C:/xor-experiment/exp-${randomBytes(3).toString('hex')}` } });
const folderId = folderRes.body?.id;
if (!folderId) { console.error('폴더 등록 실패:', folderRes.status, folderRes.text); process.exit(2); }
const folderUrl = `/users/${userId}/sync-folders/${folderId}`;
console.log(`일회용 계정 ${username} (id ${userId}), 폴더 ${folderId}`);

function docker(sql) {
  const container = process.env.XOR_MYSQL_CONTAINER || 'xor-mysql';
  const candidates = [process.env.XOR_DOCKER, 'docker',
    path.join(process.env.LOCALAPPDATA || '', 'Programs', 'DockerDesktop', 'resources', 'bin', 'docker.exe')].filter(Boolean);
  let lastError;
  for (const exe of candidates) {
    try {
      // 로컬 전용 개발 DB 계정 (application-local.properties / docker-compose.yml과 같은 값)
      return execFileSync(exe, ['exec', container, 'mysql', '-uxor_local', '-pxor_local_dev', '-N', '-B', 'xor_db', '-e', sql],
        { encoding: 'utf8', stdio: ['ignore', 'pipe', 'ignore'], maxBuffer: 64 * 1024 * 1024 });
    } catch (e) { lastError = e; }
  }
  throw new Error(`docker로 MySQL을 조회하지 못했습니다: ${lastError?.message}`);
}

try {
  // ───────── 1. 업로드 ─────────
  const uploads = new Map(); // `${fileName}#${서버 버전}` → { series, index, file, gzip, wallMs }
  for (const s of seriesList) {
    let baseVersion = 0;
    const started = Date.now();
    for (let i = 0; i < s.files.length; i++) {
      const buf = fs.readFileSync(s.files[i]);
      const form = new FormData();
      form.append('file', new Blob([buf]), s.fileName);
      form.append('relativePath', '');
      form.append('baseVersion', String(baseVersion));
      form.append('hash', sha256(buf));
      const t0 = performance.now();
      const res = await fetch(`${BASE}${folderUrl}/upload`, { method: 'POST', body: form,
        headers: { Authorization: `Bearer ${token}`, 'X-Device-Id': 'experiment', 'X-Device-Name': 'experiment' } });
      const body = await res.json().catch(() => null);
      const wallMs = performance.now() - t0;
      if (res.status !== 200 || !body) throw new Error(`업로드 실패 ${s.name} v${i + 1}: ${res.status} ${JSON.stringify(body)}`);
      if (body.status === 'UNCHANGED') { console.log(`  ${s.name} #${i + 1}: 직전과 같은 내용이라 저장되지 않음`); continue; }
      baseVersion = body.version;
      s.fileId = body.fileId;
      uploads.set(`${s.fileName}#${body.version}`, { series: s, index: i + 1, file: s.files[i], gzip: zlib.gzipSync(buf).length, wallMs });
    }
    console.log(`업로드 ${s.name}: ${baseVersion}개 버전 (${((Date.now() - started) / 1000).toFixed(1)}초)`);
  }

  // ───────── 2. file_versions를 SQL로 ─────────
  const sql = 'select f.relative_path, v.version_number, v.type, v.original_size, v.stored_size, v.process_millis '
    + `from file_versions v join files f on f.id = v.file_id where f.sync_folder_id = ${Number(folderId)} `
    + 'order by f.relative_path, v.version_number';
  const rows = docker(sql).split('\n').filter(Boolean).map((line) => {
    const [relativePath, version, type, originalSize, storedSize, processMillis] = line.split('\t');
    const up = uploads.get(`${relativePath}#${version}`);
    if (!up) throw new Error(`DB에만 있는 버전: ${relativePath} v${version}`);
    return { ...up, name: up.series.name, meta: up.series.meta, version: Number(version), type,
      originalSize: Number(originalSize), storedSize: Number(storedSize), processMillis: Number(processMillis) };
  });
  if (rows.length !== uploads.size) throw new Error(`DB 행 수(${rows.length})가 업로드 수(${uploads.size})와 다릅니다`);
  // 스냅샷으로부터의 거리
  const bySeries = new Map();
  for (const row of rows) {
    if (!bySeries.has(row.name)) bySeries.set(row.name, []);
    const list = bySeries.get(row.name);
    row.distance = row.type === 'SNAPSHOT' ? 0 : list[list.length - 1].distance + 1;
    list.push(row);
  }
  writeCsv('versions.csv',
    ['series', 'type', 'ratio_pct', 'version', 'version_type', 'distance_from_snapshot', 'original_size', 'stored_size', 'gzip_size', 'process_millis', 'upload_wall_ms'],
    rows.map((r) => [r.name, r.meta.type, r.meta.ratio, r.version, r.type, r.distance, r.originalSize, r.storedSize, r.gzip, r.processMillis, r.wallMs.toFixed(1)]));

  // ───────── 3. 저장량 집계 ─────────
  const storage = [];
  for (const [name, list] of bySeries) {
    const counts = [...new Set([5, 10, 20, list.length].filter((n) => n <= list.length))];
    for (const n of counts) {
      const head = list.slice(0, n);
      const sum = (f) => head.reduce((a, r) => a + f(r), 0);
      const full = sum((r) => r.originalSize), gz = sum((r) => r.gzip), stored = sum((r) => r.storedSize);
      const latest = head[n - 1].originalSize;
      storage.push([name, list[0].meta.type, list[0].meta.ratio, n, head.filter((r) => r.type === 'SNAPSHOT').length,
        head.filter((r) => r.type === 'DIFF').length, full, gz, stored, latest, stored + latest,
        pct(1 - stored / full), pct(1 - (stored + latest) / full), pct(1 - stored / gz), pct(1 - (stored + latest) / gz)]);
    }
  }
  writeCsv('storage-summary.csv',
    ['series', 'type', 'ratio_pct', 'versions', 'snapshots', 'diffs', 'full_sum', 'gzip_sum', 'stored_sum', 'latest_size', 'stored_plus_latest',
      'saving_vs_full_pct', 'saving_vs_full_incl_latest_pct', 'saving_vs_gzip_pct', 'saving_vs_gzip_incl_latest_pct'], storage);

  // 업로드 처리 시간: 유형 × 저장 방식
  const upGroups = new Map();
  for (const r of rows) {
    const key = `${r.name}\t${r.type}`;
    if (!upGroups.has(key)) upGroups.set(key, []);
    upGroups.get(key).push(r);
  }
  writeCsv('upload-summary.csv',
    ['series', 'type', 'version_type', 'count', 'mean_original_size', 'process_ms_median', 'process_ms_mean', 'process_ms_max', 'wall_ms_median'],
    [...upGroups].map(([key, list]) => {
      const [name, vt] = key.split('\t');
      const pm = list.map((r) => r.processMillis).sort((a, b) => a - b);
      const wall = list.map((r) => r.wallMs).sort((a, b) => a - b);
      return [name, list[0].meta.type, vt, list.length, Math.round(list.reduce((a, r) => a + r.originalSize, 0) / list.length),
        quantile(pm, 0.5), (pm.reduce((a, b) => a + b, 0) / pm.length).toFixed(1), pm[pm.length - 1], quantile(wall, 0.5).toFixed(1)];
    }));
  console.log(`버전 ${rows.length}개 기록 → versions.csv, storage-summary.csv, upload-summary.csv`);

  // ───────── 4. 전 버전 복원: 정확도와 시간 ─────────
  const restoreRows = [];
  for (let rep = 1; rep <= REPS; rep++) {
    for (const r of rows) {
      const t0 = performance.now();
      const res = await fetch(`${BASE}${folderUrl}/files/${r.series.fileId}/${r.version}`, { headers: { Authorization: `Bearer ${token}` } });
      const buf = Buffer.from(await res.arrayBuffer());
      const ms = performance.now() - t0;
      let match = 'FAIL';
      if (res.status === 200) {
        const original = fs.readFileSync(r.file);
        if (buf.equals(original)) match = 'bytes';
        else if (['docx', 'xlsx', 'pptx'].includes(r.meta.ext) && samePartsAs(buf, original)) match = 'parts';
      }
      if (match === 'FAIL') console.log(`  복원 불일치: ${r.name} v${r.version} (HTTP ${res.status})`);
      restoreRows.push([r.name, r.meta.type, r.version, r.type, r.distance, rep, ms.toFixed(1), r.originalSize, match]);
    }
    console.log(`복원 ${rep}/${REPS}회차 완료`);
    writeCsv('restore.csv', ['series', 'type', 'version', 'version_type', 'distance_from_snapshot', 'rep', 'restore_ms', 'size', 'match'], restoreRows);
  }

  // 복원 집계: (가) 정확도 — 유형·저장 방식별, (나) 시간 — 유형 묶음 × 거리별
  const summary = [];
  const group = (keyOf) => {
    const m = new Map();
    for (const row of restoreRows) { const k = keyOf(row); if (!m.has(k)) m.set(k, []); m.get(k).push(row); }
    return m;
  };
  for (const [key, list] of group((r) => `${r[1]}\t${r[3]}`)) {
    const [type, vt] = key.split('\t');
    const first = list.filter((r) => r[5] === 1);
    summary.push(['accuracy', type, vt, '', first.length, first.filter((r) => r[8] === 'bytes').length,
      first.filter((r) => r[8] === 'parts').length, first.filter((r) => r[8] === 'FAIL').length, '', '', '', '']);
  }
  for (const [key, list] of group((r) => `${r[1]}\t${r[4]}`)) {
    const [type, distance] = key.split('\t');
    const ms = list.map((r) => Number(r[6])).sort((a, b) => a - b);
    summary.push(['latency', type, '', distance, ms.length, '', '', '', quantile(ms, 0.5).toFixed(1), quantile(ms, 0.95).toFixed(1),
      (ms.reduce((a, b) => a + b, 0) / ms.length).toFixed(1), ms[ms.length - 1].toFixed(1)]);
  }
  for (const [distance, list] of group((r) => String(r[4]))) {
    const ms = list.map((r) => Number(r[6])).sort((a, b) => a - b);
    summary.push(['latency', '(전체)', '', distance, ms.length, '', '', '', quantile(ms, 0.5).toFixed(1), quantile(ms, 0.95).toFixed(1),
      (ms.reduce((a, b) => a + b, 0) / ms.length).toFixed(1), ms[ms.length - 1].toFixed(1)]);
  }
  writeCsv('restore-summary.csv',
    ['kind', 'type', 'version_type', 'distance_from_snapshot', 'count', 'match_bytes', 'match_parts', 'fail', 'ms_median', 'ms_p95', 'ms_mean', 'ms_max'], summary);
  const fails = restoreRows.filter((r) => r[8] === 'FAIL').length;
  console.log(`복원 ${restoreRows.length}회 중 불일치 ${fails}회 → restore.csv, restore-summary.csv`);

  fs.writeFileSync(path.join(OUT, 'environment.json'), JSON.stringify({
    measuredAt: new Date().toISOString(), base: BASE, restoreReps: REPS, series: seriesList.length, versions: rows.length,
    cpu: os.cpus()[0]?.model.trim(), cores: os.cpus().length, memoryGB: Math.round(os.totalmem() / 2 ** 30),
    os: `${os.type()} ${os.release()}`, node: process.version,
  }, null, 2));
} finally {
  if (!KEEP) {
    const del = await http('DELETE', folderUrl, { token });
    console.log(`동기화 폴더 삭제: ${del.status} (S3 객체와 DB 행을 함께 지운다. 일회용 계정 ${username}은 남는다)`);
  }
}
