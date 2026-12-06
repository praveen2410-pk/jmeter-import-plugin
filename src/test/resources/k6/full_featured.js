import http from 'k6/http';
import { check, group, sleep } from 'k6';

export const options = { vus: 10, duration: '30s' };

const BASE_URL = __ENV.BASE_URL || 'https://test.k6.io';
const API = 'https://api.example.com';
const commonHeaders = { 'Accept': 'application/json', 'X-Client': 'k6' };

export function setup() {
  const res = http.post(`${API}/auth/login`, JSON.stringify({ user: 'admin', pass: 's3cret' }),
    { headers: { 'Content-Type': 'application/json' } });
  const token = res.json('access_token');
  return { token };
}

function authHeaders(token) {
  return Object.assign({}, commonHeaders, { Authorization: `Bearer ${token}` });
}

export default function (data) {
  group('browse', () => {
    const res = http.get(`${BASE_URL}/products?page=1&sort=name`, { headers: commonHeaders, tags: { name: 'List products' } });
    check(res, { 'status is 200': (r) => r.status === 200, 'has body': (r) => r.body.length > 0 });
    sleep(2);
    http.get(`${API}/v1/items/${encodeURIComponent('a b/c')}`);
  });

  const id = Math.floor(Math.random() * 100);
  http.put(`${API}/v1/users/${id}`, JSON.stringify({ name: 'Jane', tags: ['a', 'b'], active: true }), { headers: authHeaders(data.token) });
  http.patch(`${API}/v1/users/7`, '{"email":"x@y.z"}', { headers: { 'Content-Type': 'application/json' } });
  http.del(`${API}/v1/users/7`, null, { headers: { Authorization: 'Bearer abc' } });
  http.post(`${API}/form`, { username: 'bob', password: 'pw' });
  http.request('OPTIONS', `${API}/v1/ping`);
  http.head(`${API}/v1/ping`);
  http.get('https://user:pass@secure.example.org/private');
  const responses = http.batch([
    ['GET', `${API}/a`, null, { tags: { name: 'A' } }],
    { method: 'POST', url: `${API}/b`, body: JSON.stringify({ k: 'v' }) },
  ]);
  sleep(Math.random() * 3);
}
