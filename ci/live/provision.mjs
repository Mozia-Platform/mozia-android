// Provisions a dashboard developer, an app, a client key, a REST (server) key and
// collections on a disposable Core instance, over its real HTTP API, and prints JSON.
//
//   node provision.mjs <base-url> '<collections-json>' > out.json
//   e.g. node provision.mjs http://127.0.0.1:18133 '{"notes":{"fields":[{"name":"title","type":"string"}]}}'
//
// The output holds throwaway test keys for that instance only. Keep it in scratch, never in
// a commit or a report.
const [BASE, collectionsJson = '{}'] = process.argv.slice(2);
if (!BASE) { console.error('usage: node provision.mjs <base-url> [collections-json]'); process.exit(2); }

const cookies = {};
const jar = () => Object.entries(cookies).map(([k, v]) => `${k}=${v}`).join('; ');
const absorb = (res) => {
  for (const c of res.headers.getSetCookie?.() ?? []) {
    const [kv] = c.split(';'); const i = kv.indexOf('=');
    cookies[kv.slice(0, i)] = kv.slice(i + 1);
  }
};
const web = async (path, opts = {}) => {
  const res = await fetch(BASE + path, {
    ...opts, redirect: 'manual',
    headers: {
      Accept: 'application/json', 'Content-Type': 'application/json',
      'X-XSRF-TOKEN': decodeURIComponent(cookies['XSRF-TOKEN'] ?? ''),
      Referer: BASE + '/', Cookie: jar(), ...(opts.headers ?? {}),
    },
  });
  absorb(res);
  return res;
};

absorb(await fetch(BASE + '/login', { headers: { Accept: 'text/html' } }));
const tag = `${Date.now()}${Math.random().toString(16).slice(2, 6)}`;
const r = await web('/register', { method: 'POST', body: JSON.stringify({
  name: 'Live Dev', email: `live${tag}@example.com`,
  password: 'Password123!', password_confirmation: 'Password123!' }) });
if (![200, 201, 204, 302].includes(r.status)) throw new Error(`register -> ${r.status}`);

const appRes = await web('/api/apps', { method: 'POST', body: JSON.stringify({ name: `Live App ${tag}` }) });
const app = await appRes.json().catch(() => null);
const appId = app?.data?.id ?? app?.id;
if (!appId) throw new Error(`create app -> ${appRes.status} ${JSON.stringify(app)?.slice(0, 300)}`);

const mint = async (t) => {
  const j = await (await web(`/api/apps/${appId}/keys`, { method: 'POST', body: JSON.stringify({ key_type: t }) })).json();
  return j?.data?.raw_key ?? j?.raw_key;
};
const clientKey = await mint('client_key');
const restKey = await mint('rest_api_key');
if (!clientKey || !restKey) throw new Error('keys not minted');

const collections = {};
for (const [name, body] of Object.entries(JSON.parse(collectionsJson))) {
  const res = await web(`/api/apps/${appId}/collections`, { method: 'POST', body: JSON.stringify({ name, ...body }) });
  const j = await res.json();
  collections[name] = j?.data?.id ?? j?.id;
  if (!collections[name]) throw new Error(`collection ${name} -> ${res.status} ${JSON.stringify(j)}`);
}

process.stdout.write(JSON.stringify({ base: BASE, appId, clientKey, restKey, collections }, null, 2) + '\n');
