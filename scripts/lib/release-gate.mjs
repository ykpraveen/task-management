// Release gate checks (T106). Invoked by scripts/release-gate.sh from the repository root.
// Reads reports/security/*.status.json and the scanner reports, the tracked findings register
// and git state. Prints one line per check; exits 1 when any check fails.
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import path from 'node:path';

const REPORTS = process.env.REPORT_DIR ?? 'reports/security';
const REGISTER = 'docs/security/findings-register.md';
const REQUIRED_SCANS = ['secrets', 'source', 'dependencies', 'images'];
const BLOCKING = new Set(['Critical', 'High']);
const today = process.env.RELEASE_GATE_TODAY ?? new Date().toISOString().slice(0, 10);

let failed = 0;
const pass = (msg) => console.log(`PASS  ${msg}`);
const fail = (msg) => {
  failed += 1;
  console.log(`FAIL  ${msg}`);
};
const info = (msg) => console.log(`      ${msg}`);

const readJson = (file) => JSON.parse(fs.readFileSync(file, 'utf8'));
const git = (...args) => execFileSync('git', args, { encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim();

// ---------------------------------------------------------------- 1. scans present and completed
const statuses = new Map();
for (const scan of REQUIRED_SCANS) {
  const file = path.join(REPORTS, `${scan}.status.json`);
  if (!fs.existsSync(file)) {
    fail(`scan ${scan}: no status (run: docker compose --profile security run --rm scan-${scan})`);
    continue;
  }
  let status;
  try {
    status = readJson(file);
  } catch (e) {
    fail(`scan ${scan}: unreadable status file (${e.message})`);
    continue;
  }
  const missing = (status.reports ?? []).filter((r) => !fs.existsSync(path.join(REPORTS, r)));
  if (status.outcome !== 'completed' || missing.length > 0) {
    fail(`scan ${scan}: ${status.outcome}${missing.length ? `, missing ${missing.join(', ')}` : ''} (${status.tool} ${status.version})`);
    continue;
  }
  statuses.set(scan, status);
  pass(`scan ${scan}: completed with ${status.tool} ${status.version} at ${status.finishedAt}`);
}

// ---------------------------------------------------------------- 2. scans match the checked-out revision
const revisions = new Set([...statuses.values()].map((s) => s.revision));
let scanned = null;
if (statuses.size === 0) {
  fail('revision: no completed scans to compare');
} else if (revisions.size !== 1 || revisions.has('unknown')) {
  fail(`revision: scans ran on different or unknown revisions (${[...revisions].join(', ')})`);
} else {
  scanned = [...revisions][0];
  try {
    git('cat-file', '-e', `${scanned}^{commit}`);
    const changed = git('diff', '--name-only', scanned).split('\n').filter(Boolean);
    const outside = changed.filter((f) => f !== REGISTER);
    if (outside.length > 0) {
      fail(`revision: the tree differs from scanned ${scanned.slice(0, 12)} outside the register: ${outside.slice(0, 10).join(', ')}${outside.length > 10 ? ', ...' : ''}`);
    } else {
      pass(`revision: checked-out tree matches scanned ${scanned.slice(0, 12)}${changed.length ? ' (register updated since)' : ''}`);
    }
  } catch (e) {
    fail(`revision: cannot compare with scanned ${scanned} (${e.stderr?.toString().trim() || e.message})`);
  }
}

// ---------------------------------------------------------------- 3. register
if (!fs.existsSync(REGISTER)) {
  fail(`register: ${REGISTER} not found`);
  process.exit(1);
}
const registerText = fs.readFileSync(REGISTER, 'utf8');
const reviewed = /Reviewed revision:\s*`?([0-9a-f]{7,40})`?/.exec(registerText)?.[1];
if (!reviewed) {
  fail('register: no "Reviewed revision: <commit>" line');
} else if (scanned && !scanned.startsWith(reviewed)) {
  fail(`register: reviewed revision ${reviewed} is stale; the scans ran on ${scanned.slice(0, 12)}`);
} else if (scanned) {
  pass(`register: reviewed revision ${reviewed} matches the scans`);
}

const splitRow = (line) => line.trim().replace(/^\||\|$/g, '').split(/(?<!\\)\|/).map((c) => c.trim());
const rows = registerText
  .split('\n')
  .filter((l) => /^\|\s*SEC-\d+\s*\|/.test(l))
  .map((line) => {
    const [id, source, severity, component, evidence, disposition, exception = ''] = splitRow(line);
    return { id, source, severity, component, evidence, disposition, exception, line };
  });

const exceptionValid = (row) => {
  const expiry = /\b(\d{4}-\d{2}-\d{2})\b/.exec(row.exception)?.[1];
  return Boolean(expiry) && expiry >= today && /owner/i.test(row.exception);
};
const resolution = (row, severity) => {
  if (/^Fixed\b/i.test(row.disposition)) return 'fixed';
  if (/^False positive\b/i.test(row.disposition)) return 'false positive';
  if (/^Accepted\b/i.test(row.disposition)) {
    if (!BLOCKING.has(severity)) return 'accepted';
    return exceptionValid(row) ? 'accepted with exception' : null;
  }
  return BLOCKING.has(severity) ? null : 'open (non-blocking)';
};

for (const row of rows) {
  if (BLOCKING.has(row.severity) && !resolution(row, row.severity)) {
    fail(`register: ${row.id} is ${row.severity} and "${row.disposition}" without an unexpired exception (owner and expiry)`);
  }
}

// ---------------------------------------------------------------- 4. every scanner finding is triaged
const SEMGREP = { ERROR: 'High', WARNING: 'Medium', INFO: 'Low' };
const TRIVY = { CRITICAL: 'Critical', HIGH: 'High', MEDIUM: 'Medium', LOW: 'Low', UNKNOWN: 'Low' };
const RANK = { Critical: 4, High: 3, Medium: 2, Low: 1, Informational: 0 };
const findings = new Map(); // key -> { scan, parts, severity, where, image }
const add = (scan, parts, severity, where, image) => {
  const key = `${scan}:${image?.ref ?? ''}:${parts.join('|')}`;
  const prev = findings.get(key);
  if (!prev || RANK[severity] > RANK[prev.severity]) findings.set(key, { scan, parts, severity, where, image });
};
const trivyReport = (scan, file, image) => {
  for (const result of readJson(file).Results ?? []) {
    for (const v of result.Vulnerabilities ?? []) {
      add(scan, [v.VulnerabilityID, v.PkgName], TRIVY[v.Severity] ?? 'Low', image?.ref ?? result.Target, image);
    }
  }
};
// A pinned upstream image may be triaged as a whole: a row naming its repo:tag and the first
// 12 hex digits of its digest covers that image's findings, so a pin change needs a new row.
// Locally built images have no digest pin and need a row per finding.
const imageOf = (entry) => {
  const at = entry.image.indexOf('@sha256:');
  return at < 0 ? { ref: entry.image } : { ref: entry.image.slice(0, at), digest12: entry.image.slice(at + 8, at + 20) };
};

try {
  if (statuses.has('secrets')) {
    for (const f of readJson(path.join(REPORTS, 'secrets.json')) ?? []) add('secrets', [f.RuleID, f.File], 'High', f.File);
  }
  if (statuses.has('source')) {
    const report = readJson(path.join(REPORTS, 'source.json'));
    for (const r of report.results ?? []) add('source', [r.check_id, r.path], SEMGREP[r.extra?.severity] ?? 'Medium', r.path);
    const errors = (report.errors ?? []).length;
    if (errors) info(`source: Semgrep reported ${errors} per-file error(s); see reports/security/source.json`);
  }
  if (statuses.has('dependencies')) trivyReport('dependencies', path.join(REPORTS, 'dependencies.json'));
  if (statuses.has('images')) {
    for (const img of readJson(path.join(REPORTS, 'images.json')).images ?? []) {
      trivyReport('images', path.join(REPORTS, img.report), imageOf(img));
    }
  }
} catch (e) {
  fail(`findings: cannot read a scanner report (${e.message})`);
}

let untriaged = 0;
let blocking = 0;
for (const f of findings.values()) {
  const row =
    rows.find((r) => f.parts.every((p) => r.line.includes(p))) ??
    (f.image?.digest12 ? rows.find((r) => r.line.includes(f.image.ref) && r.line.includes(f.image.digest12)) : undefined);
  if (!row) {
    untriaged += 1;
    if (untriaged <= 25) fail(`findings: ${f.severity} ${f.scan} ${f.parts.join(' in ')} (${f.where}) has no register row`);
    continue;
  }
  if (!resolution(row, f.severity)) {
    blocking += 1;
    if (blocking <= 25) fail(`findings: ${f.severity} ${f.parts[0]} in ${f.where} (${row.id}) is unresolved without an unexpired exception`);
  }
}
if (blocking > 25) fail(`findings: ${blocking - 25} more unresolved blocking finding(s) not listed`);
if (untriaged > 25) fail(`findings: ${untriaged - 25} more untriaged finding(s) not listed`);
if (untriaged === 0 && blocking === 0) pass(`findings: all ${findings.size} scanner finding(s) are triaged in the register`);

console.log(failed ? `\nrelease-gate: FAILED (${failed} check(s))` : '\nrelease-gate: PASSED');
process.exit(failed ? 1 : 0);
