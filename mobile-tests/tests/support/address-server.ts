import { createSocket } from 'node:dgram';

const COOKIE = 0x2112a442;

/**
 * Tells phones their address, like a public STUN server (RFC 8489), on this computer only. An emulator's packets leave from
 * a port of this computer, and the other emulator reaches that at 10.0.2.2.
 */
export async function addressServer(port: number) {
  const socket = createSocket('udp4');
  let asked = 0;
  socket.on('message', (question, from) => {
    if (question.length < 20 || question.readUInt16BE(0) !== 1 || question.readUInt32BE(4) !== COOKIE) return;
    asked++;
    const answer = Buffer.alloc(32);
    answer.writeUInt16BE(0x0101, 0);
    answer.writeUInt16BE(12, 2);
    question.copy(answer, 4, 4, 20);
    answer.writeUInt16BE(0x0020, 20);
    answer.writeUInt16BE(8, 22);
    answer.writeUInt8(1, 25);
    answer.writeUInt16BE(from.port ^ (COOKIE >>> 16), 26);
    answer.writeUInt32BE((0x0a000202 ^ COOKIE) >>> 0, 28);
    socket.send(answer, from.port, from.address);
  });
  await new Promise<void>((done, failed) => { socket.once('error', failed); socket.bind(port, '127.0.0.1', done); });
  return { asked: () => asked, stop: () => new Promise<void>((done) => socket.close(() => done())) };
}
