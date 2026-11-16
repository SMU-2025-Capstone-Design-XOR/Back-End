// experiments/summarize.mjs
// 측정 스크립트들이 남긴 CSV를 논문에 옮기기 쉬운 마크다운 표로 바꾼다. 있는 CSV만 표로 만든다.
//
// 실행:  node experiments/summarize.mjs <원자료 폴더>      →  <원자료 폴더>/tables.md
//   입력: storage-summary.csv, restore-summary.csv, upload-summary.csv (run-storage.mjs)
//         k-tradeoff.csv (SnapshotIntervalExperiment), sync-summary.csv (Front-end/scripts/exp-sync.mjs)
import fs from 'node:fs';
import path from 'node:path';

const DIR = process.argv[2];
if (!DIR) { console.error('사용법: node experiments/summarize.mjs <원자료 폴더>'); process.exit(2); }

function readCsv(name) {
  const file = path.join(DIR, name);
  if (!fs.existsSync(file)) return null;
  const lines = fs.readFileSync(file, 'utf8').replace(/^﻿/, '').split(/\r?\n/).filter(Boolean);
  const split = (line) => {
    const out = []; let cur = ''; let quoted = false;
    for (let i = 0; i < line.length; i++) {
      const ch = line[i];
      if (quoted) { if (ch === '"' && line[i + 1] === '"') { cur += '"'; i++; } else if (ch === '"') quoted = false; else cur += ch; }
      else if (ch === '"') quoted = true;
      else if (ch === ',') { out.push(cur); cur = ''; }
      else cur += ch;
    }
    out.push(cur);
    return out;
  };
  const header = split(lines[0]);
  return lines.slice(1).map((line) => Object.fromEntries(split(line).map((v, i) => [header[i], v])));
}
const kb = (bytes) => (Number(bytes) / 1024).toLocaleString('en-US', { maximumFractionDigits: 1, minimumFractionDigits: 1 });
const table = (header, rows) => [`| ${header.join(' | ')} |`, `|${header.map(() => '---').join('|')}|`,
  ...rows.map((r) => `| ${r.join(' | ')} |`)].join('\n');
const GROUP = { txt: '텍스트', csv: '텍스트', json: '텍스트', git: '텍스트(git 이력)', docx: 'OOXML', xlsx: 'OOXML', pptx: 'OOXML', png: '바이너리', pdf: '바이너리' };
const TYPE_ORDER = ['txt', 'csv', 'json', 'git', 'docx', 'xlsx', 'pptx', 'png', 'pdf'];
const bySeries = (a, b) => TYPE_ORDER.indexOf(a.type) - TYPE_ORDER.indexOf(b.type) || a.series.localeCompare(b.series);
const out = [];

// ───────── 저장공간 ─────────
const storage = readCsv('storage-summary.csv');
if (storage) {
  const maxOf = new Map();
  for (const r of storage) if (!maxOf.has(r.series) || Number(r.versions) > Number(maxOf.get(r.series).versions)) maxOf.set(r.series, r);
  out.push('## 표 1. 저장량과 절감률 (계열별, 전체 버전)\n');
  out.push('크기 단위는 KB. "제안"은 버전 객체(`stored_size`)의 합, "+latest"는 최신본 사본을 더한 값. 절감률 = 1 − 제안 ÷ 기준선.\n');
  out.push(table(['계열', '버전', '전체본/차분', '전체본 합', 'gzip 합', '제안', '제안+latest', '대 전체본', '대 전체본(+latest)', '대 gzip', '대 gzip(+latest)'],
    [...maxOf.values()].sort(bySeries).map((r) => [r.series, r.versions, `${r.snapshots}/${r.diffs}`, kb(r.full_sum), kb(r.gzip_sum), kb(r.stored_sum),
      kb(r.stored_plus_latest), `${r.saving_vs_full_pct}%`, `${r.saving_vs_full_incl_latest_pct}%`, `${r.saving_vs_gzip_pct}%`, `${r.saving_vs_gzip_incl_latest_pct}%`])));
  out.push('\n## 표 2. 버전 수에 따른 절감률 (대 전체본, latest 제외 / 포함)\n');
  const names = [...maxOf.values()].sort(bySeries).map((r) => r.series);
  out.push(table(['계열', '5버전', '10버전', '20버전'], names.map((name) => [name, ...[5, 10, 20].map((n) => {
    const r = storage.find((x) => x.series === name && Number(x.versions) === n);
    return r ? `${r.saving_vs_full_pct}% / ${r.saving_vs_full_incl_latest_pct}%` : '—';
  })])));

  // 유형 묶음 합계 (20버전 또는 전체)
  out.push('\n## 표 3. 유형 묶음별 합계 (계열별 전체 버전의 합)\n');
  // 계산값: 전체본(SNAPSHOT) 객체를 gzip으로 저장했다면의 저장량. 구현돼 있지 않고 versions.csv의 gzip_size로 계산만 한다
  const versions = readCsv('versions.csv') || [];
  const hypo = new Map();
  for (const v of versions) hypo.set(v.series, (hypo.get(v.series) || 0) + Number(v.version_type === 'SNAPSHOT' ? v.gzip_size : v.stored_size));
  const groups = new Map();
  for (const r of maxOf.values()) {
    const g = GROUP[r.type] || r.type;
    const a = groups.get(g) || { n: 0, full: 0, gz: 0, stored: 0, latest: 0, hypo: 0 };
    a.hypo += hypo.get(r.series) || 0;
    a.n++; a.full += Number(r.full_sum); a.gz += Number(r.gzip_sum); a.stored += Number(r.stored_sum); a.latest += Number(r.latest_size);
    groups.set(g, a);
  }
  const p = (x) => `${(x * 100).toFixed(1)}%`;
  out.push('마지막 두 열은 **계산값**이다: 전체본 버전 객체를 gzip으로 저장했다면의 저장량(latest 제외)과 그때의 대 gzip 절감률. 구현돼 있지 않다.\n');
  out.push(table(['묶음', '계열 수', '전체본 합', 'gzip 합', '제안', '제안+latest', '대 전체본', '대 전체본(+latest)', '대 gzip', '대 gzip(+latest)', '전체본 gzip 시(계산)', '그때 대 gzip'],
    [...groups].map(([g, a]) => [g, a.n, kb(a.full), kb(a.gz), kb(a.stored), kb(a.stored + a.latest), p(1 - a.stored / a.full),
      p(1 - (a.stored + a.latest) / a.full), p(1 - a.stored / a.gz), p(1 - (a.stored + a.latest) / a.gz), kb(a.hypo), p(1 - a.hypo / a.gz)])));
}

// ───────── 복원 ─────────
const restore = readCsv('restore-summary.csv');
if (restore) {
  out.push('\n## 표 4. 복원 정확도 (모든 버전을 한 번씩 복원)\n');
  const acc = restore.filter((r) => r.kind === 'accuracy').sort((a, b) => TYPE_ORDER.indexOf(a.type) - TYPE_ORDER.indexOf(b.type) || b.version_type.localeCompare(a.version_type));
  const total = acc.reduce((a, r) => ({ count: a.count + Number(r.count), bytes: a.bytes + Number(r.match_bytes), parts: a.parts + Number(r.match_parts), fail: a.fail + Number(r.fail) }),
    { count: 0, bytes: 0, parts: 0, fail: 0 });
  out.push(table(['유형', '저장 방식', '버전 수', '바이트 동일', '파트 단위 동일', '불일치'],
    [...acc.map((r) => [r.type, r.version_type, r.count, r.match_bytes, r.match_parts, r.fail]),
      ['**합계**', '', total.count, total.bytes, total.parts, total.fail]]));
  out.push('\n## 표 5. 스냅샷으로부터의 거리별 복원 시간 (HTTP 요청부터 본문 수신 완료까지, ms)\n');
  const lat = restore.filter((r) => r.kind === 'latency');
  out.push(table(['유형', '거리', '표본 수', '중앙값', '95백분위', '평균', '최대'],
    lat.sort((a, b) => (a.type === '(전체)') - (b.type === '(전체)') || TYPE_ORDER.indexOf(a.type) - TYPE_ORDER.indexOf(b.type) || a.distance_from_snapshot - b.distance_from_snapshot)
      .map((r) => [r.type, r.distance_from_snapshot, r.count, r.ms_median, r.ms_p95, r.ms_mean, r.ms_max])));
}

// ───────── 업로드 처리 시간 ─────────
const upload = readCsv('upload-summary.csv');
if (upload) {
  out.push('\n## 표 6. 업로드 처리 시간 `process_millis` (서버가 파일을 받은 뒤 S3 쓰기까지, ms)\n');
  out.push(table(['계열', '저장 방식', '버전 수', '평균 원본 크기(KB)', '중앙값', '평균', '최대', '요청 전체 시간 중앙값'],
    upload.sort((a, b) => bySeries(a, b) || b.version_type.localeCompare(a.version_type))
      .map((r) => [r.series, r.version_type, r.count, kb(r.mean_original_size), r.process_ms_median, r.process_ms_mean, r.process_ms_max, r.wall_ms_median])));
}

// ───────── K 절충 ─────────
const kRows = readCsv('k-tradeoff.csv');
if (kRows) {
  const K_ORDER = ['1', '3', '5', '10', '20', '0'];
  const kName = (k) => (k === '0' ? '끔' : k);
  const mismatch = kRows.filter((r) => r.source === 'service' && String(r.sim_matches_service).trim() !== 'true');
  out.push('\n## 표 7. 스냅샷 주기 K의 절충 (오프라인 하네스, 유형 묶음별 합계)\n');
  out.push(`복원 시간은 메모리 저장소 기준(네트워크·S3 없음)이며, 계열별 "버전 평균"의 평균과 "버전 최대"의 최대다. 모의 계산과 실제 서비스의 버전별 방식·크기 대조: ${kRows.filter((r) => r.source === 'service').length}건 중 불일치 ${mismatch.length}건.\n`);
  const variants = [['service', 'on', '규칙 2 켬(실제 서비스)'], ['sim', 'on', '규칙 2 켬(모의)'], ['sim', 'off', '규칙 2 끔(모의)']];
  const groupNames = [...new Set(kRows.map((r) => GROUP[r.type] || r.type))];
  const rows = [];
  for (const g of [...groupNames, '(전체)']) for (const [source, rule2, label] of variants) for (const k of K_ORDER) {
    const list = kRows.filter((r) => (g === '(전체)' || (GROUP[r.type] || r.type) === g) && r.source === source && r.rule2 === rule2 && r.k === k);
    if (!list.length) continue;
    const full = list.reduce((a, r) => a + Number(r.full_sum), 0), stored = list.reduce((a, r) => a + Number(r.stored_sum), 0);
    rows.push([g, label, kName(k), list.reduce((a, r) => a + Number(r.snapshots), 0), kb(stored), `${((1 - stored / full) * 100).toFixed(1)}%`,
      Math.max(...list.map((r) => Number(r.max_chain))),
      (list.reduce((a, r) => a + Number(r.restore_ms_mean), 0) / list.length).toFixed(1), Math.max(...list.map((r) => Number(r.restore_ms_max))).toFixed(1)]);
  }
  out.push(table(['묶음', '방식', 'K', '전체본 수', '저장량(KB)', '대 전체본 절감', '최대 체인', '복원 평균(ms)', '복원 최대(ms)'], rows));

  out.push('\n## 표 8. 누적 크기 규칙(규칙 2)이 결과를 바꾼 계열\n');
  const diff = [];
  for (const r of kRows.filter((x) => x.source === 'sim' && x.rule2 === 'on')) {
    const off = kRows.find((x) => x.source === 'sim' && x.rule2 === 'off' && x.series === r.series && x.k === r.k);
    if (off && off.stored_sum !== r.stored_sum) {
      diff.push([r.series, kName(r.k), `${r.snapshots} → ${off.snapshots}`, kb(r.stored_sum), kb(off.stored_sum),
        `${((Number(off.stored_sum) / Number(r.stored_sum) - 1) * 100).toFixed(1)}%`, `${r.restore_ms_max} → ${off.restore_ms_max}`]);
    }
  }
  out.push(diff.length ? table(['계열', 'K', '전체본 수 (켬 → 끔)', '저장량 켬(KB)', '저장량 끔(KB)', '끄면 늘어나는 양', '복원 최대 ms (켬 → 끔)'], diff)
    : '규칙을 켠 경우와 끈 경우의 저장량이 모든 계열·모든 K에서 같았다.');
}

// ───────── 동기화 ─────────
const sync = readCsv('sync-summary.csv');
if (sync) {
  out.push('\n## 표 9. 동기화\n');
  const prop = sync.filter((r) => r.kind === 'propagation');
  if (prop.length) {
    out.push(table(['폴링 주기(ms)', '시행', '성공', '전파 지연 평균(ms)', '중앙값', '최소', '최대', 'A의 업로드 완료까지 평균(ms)'],
      prop.map((r) => [r.poll_ms, r.trials, r.ok, r.total_ms_mean, r.total_ms_median, r.total_ms_min, r.total_ms_max, r.upload_done_ms_mean])));
  }
  for (const r of sync.filter((x) => x.kind !== 'propagation')) {
    out.push(`\n- ${r.kind === 'conflict' ? `동시 수정 ${r.trials}회 (폴링 ${r.poll_ms}ms), 수렴 ${r.ok}회` : '요청 부하'}: ${r.note}`);
  }
}

fs.writeFileSync(path.join(DIR, 'tables.md'), out.join('\n') + '\n');
console.log('작성:', path.join(DIR, 'tables.md'));
