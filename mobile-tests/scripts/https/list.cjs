// node list.cjs KEYS OUT: the signed list of the three test servers, as the app keeps it
const { createSign } = require('node:crypto'), fs = require('node:fs');
const [keys, out] = process.argv.slice(2);
(async () => {
  const servers = [];
  for (const [port, operator, job, hub] of [[8787, 'Haydn', 'both', 8788], [8791, 'Haydn', 'both', 8789], [8795, 'Club', 'passes_on']]) {
    const node = await (await fetch(`http://127.0.0.1:1${port}/v1/node`)).json();
    servers.push({ address: `https://10.0.2.2:${port}`, operator, identity: node.identity, known: operator === 'Haydn', job, spaces: hub ? `https://10.0.2.2:${hub}` : '' });
  }
  const list = Buffer.from(JSON.stringify({ version: Math.floor(Date.now() / 1000), made_at_ms: Date.now(), servers }));
  const signatures = ['a', 'c'].map((key) => createSign('sha256').update('haydn-list-release-v1\n').update(list).sign(fs.readFileSync(`${keys}/${key}.key`), 'base64'));
  const file = JSON.stringify({ list: list.toString('base64'), signatures }).replaceAll('"', '&quot;');
  fs.writeFileSync(out, `<?xml version='1.0' encoding='utf-8' standalone='yes' ?><map><string name="list">${file}</string><long name="checked_at_ms" value="${Date.now()}" /></map>`);
})();
