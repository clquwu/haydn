import { connect, createServer, type Server, type Socket } from 'node:net';

/** A SOCKS5 proxy on this computer that counts connections and records the ports it opened. */
export class TestProxy {
  opened = 0;
  readonly ports: number[] = [];
  private readonly sockets = new Set<Socket>();
  private readonly server: Server;

  constructor(private readonly port: number) {
    this.server = createServer((phone) => {
      const drop = () => { phone.destroy(); };
      this.sockets.add(phone.on('error', drop).on('close', () => this.sockets.delete(phone)));
      let step: 'hello' | 'password' | 'where' | 'done' = 'hello';
      let bytes = Buffer.alloc(0);
      const read = (more: Buffer) => {
        bytes = Buffer.concat([bytes, more]);
        if (step === 'hello' && bytes.length >= 2 && bytes.length >= 2 + bytes[1]) {
          const password = bytes.subarray(2, 2 + bytes[1]).includes(2);
          bytes = bytes.subarray(2 + bytes[1]);
          step = password ? 'password' : 'where';
          phone.write(Buffer.from([5, password ? 2 : 0]));
        }
        if (step === 'password' && bytes.length >= 2) {
          const user = 2 + bytes[1];
          if (bytes.length < user + 1 || bytes.length < user + 1 + bytes[user]) return;
          bytes = bytes.subarray(user + 1 + bytes[user]);
          step = 'where';
          phone.write(Buffer.from([1, 0]));
        }
        if (step === 'where' && bytes.length >= 5) {
          const long = bytes[3] === 1 ? 4 : bytes[3] === 3 ? 1 + bytes[4] : 16;
          if (bytes.length < 4 + long + 2) return;
          const targetPort = bytes.readUInt16BE(4 + long);
          const rest = bytes.subarray(4 + long + 2);
          step = 'done';
          phone.off('data', read).pause();
          // The phone's name for this computer, whatever it is.
          const target = connect(targetPort, '127.0.0.1', () => {
            this.opened++;
            this.ports.push(targetPort);
            phone.write(Buffer.from([5, 0, 0, 1, 0, 0, 0, 0, 0, 0]));
            if (rest.length) target.write(rest);
            phone.pipe(target).pipe(phone);
          }).on('error', drop).on('close', drop);
          phone.on('close', () => target.destroy());
        }
      };
      phone.on('data', read);
    });
  }

  listen(): Promise<void> {
    return new Promise<void>((done) => this.server.listen(this.port, '127.0.0.1', done));
  }

  stop() {
    this.server.close();
    for (const socket of this.sockets) socket.destroy();
  }

  reset() {
    this.opened = 0;
    this.ports.length = 0;
  }
}
