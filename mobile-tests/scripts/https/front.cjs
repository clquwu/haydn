// node front.cjs KEYS LOG PROXY PORT:TARGET...: https in front of the test servers, for this computer only. Notes who was asked for what.
// PROXY is where the relays reach each other: phones call this computer 10.0.2.2, which it doesn't know itself.
const tls = require('node:tls'), net = require('node:net'), fs = require('node:fs');
const [keys, log, proxy, ...ports] = process.argv.slice(2);
const secrets = { key: fs.readFileSync(`${keys}/server.key`), cert: fs.readFileSync(`${keys}/server.pem`), ALPNProtocols: ['http/1.1'] };
const write = (entry) => { try { fs.appendFileSync(log, `${JSON.stringify({ at: Date.now(), ...entry })}\n`); } catch { /* Only notes. */ } };
const known = new Set(ports.map((one) => one.split(':')[0]));
const fromRelays = new Set();
process.on('uncaughtException', (error) => write({ failed: String(error) }));

for (const one of ports) {
  const [port, target] = one.split(':').map(Number);
  const secure = tls.createServer(secrets, (phone) => {
    const { relay, by } = phone._parent?.pair ?? pairs.get(phone.remotePort) ?? {};
    if (!relay) return phone.destroy();
    let kept = '';
    phone.on('data', (chunk) => {
      // Only the beginning of each request is read, and nothing is changed.
      kept += chunk.toString('latin1');
      const request = /(GET|HEAD|POST|PUT|DELETE|PATCH) (\/\S*) HTTP\/1\.1\r\n([\s\S]*?)\r\n\r\n/g;
      let found, end = 0;
      while ((found = request.exec(kept))) {
        const to = /^x-haydn-forward-to: *(\S+)/im.exec(found[3]);
        write({ port, by: /^user-agent: *node\b/im.test(found[3]) ? 'test' : by, method: found[1], path: found[2].split('?')[0], to: to ? to[1] : '' });
        end = request.lastIndex;
      }
      kept = kept.slice(end).slice(-16_384);
    });
    const close = () => { phone.destroy(); relay.destroy(); };
    phone.on('error', close); relay.on('error', close); phone.on('close', close); relay.on('close', close);
    phone.pipe(relay); relay.pipe(phone);
  });
  const pairs = new Map();
  secure.on('tlsClientError', (error, socket) => { write({ port, refused: error.code ?? error.message }); socket.destroy(); });
  net.createServer({ pauseOnConnect: true }, (socket) => {
    // A server that is off must not look as if it were there.
    const relay = net.connect(target, '127.0.0.1');
    const from = socket.remotePort;
    socket.on('error', () => relay.destroy());
    relay.once('error', () => socket.destroy());
    relay.once('connect', () => {
      pairs.set(from, { relay, by: fromRelays.has(from) ? 'server' : 'phone' });
      socket.on('close', () => { pairs.delete(from); fromRelays.delete(from); relay.destroy(); });
      secure.emit('connection', socket);
      socket.resume();
    });
  }).listen(port, '127.0.0.1');
}

net.createServer((server) => {
  server.on('error', () => server.destroy());
  server.once('data', (first) => {
    const port = /^CONNECT 10\.0\.2\.2:(\d+) /.exec(first.toString('latin1'))?.[1];
    if (!known.has(port)) { write({ refused: first.toString('latin1').split('\r\n')[0] }); return server.end('HTTP/1.1 403 Forbidden\r\n\r\n'); }
    const there = net.connect(Number(port), '127.0.0.1', () => {
      fromRelays.add(there.localPort);
      server.write('HTTP/1.1 200 OK\r\n\r\n');
      server.pipe(there); there.pipe(server);
    });
    const close = () => { server.destroy(); there.destroy(); };
    there.on('error', close); there.on('close', close); server.on('close', close);
  });
}).listen(Number(proxy), '127.0.0.1');
