// SC-005 load scenarios (T104): 50 concurrent employees, each with 1,000 accessible tasks, run
// list, search, filter and task-detail actions; at least 95% of each must finish within 2 s.
//
//   docker compose --profile tools run --rm seed-performance   # once: the T073 fixture
//   docker compose --profile test run --rm test-performance
//
// The 50 employees are the seed fixture's perf.userNN@sc005.invalid accounts (user i has ID
// md5('sc005-user-' || i)::uuid). They have no password by design, so this script mints
// short-lived ES256 user tokens with the local demo signing key (JWT_KEYS from the ignored
// .env). The key stays inside the k6 container and is never printed; tokens carry exactly the
// claims Supabase Auth issues and that the gateway and services validate (issuer, audience,
// UUID subject, authenticated role, expiry). Never point this at a non-demo environment.
//
// Environment: BASE_URL, AUTH_ISSUER, JWT_KEYS; optional DURATION (default 3m), VUS (50),
// THINK_SECONDS (1.5). Each employee stays well inside the gateway's 120 requests/minute.
import http from 'k6/http';
import { check, fail, sleep } from 'k6';
import { md5 } from 'k6/crypto';
import encoding from 'k6/encoding';
import { Rate } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://web:8080';
const ISSUER = __ENV.AUTH_ISSUER || 'http://localhost:8080/auth/v1';
const USERS = 50;
const VUS = Number(__ENV.VUS || USERS);
const THINK = Number(__ENV.THINK_SECONDS || 1.5);
const ACTIONS = ['list', 'search', 'filter', 'detail'];

const rateLimited = new Rate('rate_limited');

export const options = {
  scenarios: {
    sc005: {
      executor: 'constant-vus',
      vus: VUS,
      duration: __ENV.DURATION || '3m',
      gracefulStop: '10s',
    },
  },
  thresholds: {
    // SC-005: p95 <= 2 s for every action type, measured separately.
    ...Object.fromEntries(ACTIONS.map((a) => [`http_req_duration{action:${a}}`, ['p(95)<2000']])),
    ...Object.fromEntries(ACTIONS.map((a) => [`checks{action:${a}}`, ['rate>0.99']])),
    http_req_failed: ['rate<0.01'],
    // Throttled requests would hide latency; the pacing must keep them at zero.
    rate_limited: ['rate==0'],
  },
  summaryTrendStats: ['avg', 'p(50)', 'p(90)', 'p(95)', 'p(99)', 'max'],
};

// Seed fixture user IDs: md5('sc005-user-' || i)::uuid.
const userId = (i) => {
  const h = md5(`sc005-user-${i}`, 'hex');
  return `${h.slice(0, 8)}-${h.slice(8, 12)}-${h.slice(12, 16)}-${h.slice(16, 20)}-${h.slice(20)}`;
};

// JWT signing input is base64url, i.e. ASCII, so one byte per character.
const asciiBytes = (text) => {
  const bytes = new Uint8Array(text.length);
  for (let i = 0; i < text.length; i += 1) bytes[i] = text.charCodeAt(i);
  return bytes.buffer;
};
const b64url = (value) => encoding.b64encode(typeof value === 'string' ? value : JSON.stringify(value), 'rawurl');

let signingKey; // per VU
let signingKid;
async function loadKey() {
  if (signingKey) return;
  let keys;
  try {
    keys = JSON.parse(__ENV.JWT_KEYS || '');
  } catch (e) {
    fail('JWT_KEYS is missing or not JSON; run the setup tool first');
  }
  const jwk = (Array.isArray(keys) ? keys : keys.keys || []).find((k) => k.kty === 'EC' && k.d);
  if (!jwk) fail('JWT_KEYS holds no EC signing key');
  signingKid = jwk.kid;
  signingKey = await crypto.subtle.importKey(
    'jwk',
    { kty: 'EC', crv: jwk.crv, x: jwk.x, y: jwk.y, d: jwk.d },
    { name: 'ECDSA', namedCurve: 'P-256' },
    false,
    ['sign'],
  );
}

let token; // per VU
let tokenExpires = 0;
async function userToken(sub) {
  const now = Math.floor(Date.now() / 1000);
  if (token && now < tokenExpires - 60) return token;
  await loadKey();
  const header = { alg: 'ES256', typ: 'JWT', kid: signingKid };
  const payload = {
    iss: ISSUER,
    aud: 'authenticated',
    sub,
    role: 'authenticated',
    aal: 'aal1',
    iat: now,
    exp: now + 600,
    is_anonymous: false,
  };
  const data = `${b64url(header)}.${b64url(payload)}`;
  const sig = await crypto.subtle.sign({ name: 'ECDSA', hash: 'SHA-256' }, signingKey, asciiBytes(data));
  token = `${data}.${encoding.b64encode(sig, 'rawurl')}`;
  tokenExpires = now + 600;
  return token;
}

const SEARCH_TERMS = ['budget', 'roadmap', 'invoice', 'onboarding', 'release', 'audit', 'PX-4', 'workshop'];
const FILTERS = [
  'status=todo&status=in_progress',
  'priority=high',
  'status=blocked&sort=dueDesc',
  'noDeadline=true',
  'dueFrom=2026-01-01&dueTo=2026-06-30',
];

function get(path, action, auth) {
  const res = http.get(`${BASE_URL}${path}`, {
    headers: { Authorization: `Bearer ${auth}`, Accept: 'application/json' },
    tags: { action, name: `GET ${path.split('?')[0].replace(/\/\d+$/, '/{id}')}` },
    timeout: '10s',
  });
  rateLimited.add(res.status === 429);
  check(res, { [`${action}: 200`]: (r) => r.status === 200 }, { action });
  return res;
}

export default async function () {
  const index = (__VU - 1) % USERS;
  const auth = await userToken(userId(index));
  const view = __ITER % 2 === 0 ? 'assigned' : 'created';

  const list = get(`/api/v1/tasks?view=${view}&limit=50`, 'list', auth);
  const items = list.status === 200 ? list.json('items') : [];
  check(list, { 'list: has a full page': () => items.length === 50 }, { action: 'list' });
  sleep(THINK);

  const term = SEARCH_TERMS[(__ITER + index) % SEARCH_TERMS.length];
  get(`/api/v1/tasks?view=${view}&query=${encodeURIComponent(term)}&limit=50`, 'search', auth);
  sleep(THINK);

  get(`/api/v1/tasks?view=${view}&${FILTERS[(__ITER + index) % FILTERS.length]}&limit=50`, 'filter', auth);
  sleep(THINK);

  if (items.length > 0) {
    const id = items[(__ITER * 7) % items.length].id;
    const detail = get(`/api/v1/tasks/${id}`, 'detail', auth);
    check(detail, { 'detail: is the requested task': (r) => r.status === 200 && r.json('id') === id }, { action: 'detail' });
  }
  sleep(THINK);
}
