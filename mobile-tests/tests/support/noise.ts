import { randomBytes } from 'node:crypto';
import { crc32, deflateSync } from 'node:zlib';

/** A picture that can't be made smaller without changing it. */
export function noisyPng(width: number, height: number) {
  const chunk = (type: string, data: Buffer) => {
    const body = Buffer.concat([Buffer.from(type, 'latin1'), data]);
    const [length, check] = [Buffer.alloc(4), Buffer.alloc(4)];
    length.writeUInt32BE(data.length);
    check.writeUInt32BE(crc32(body));
    return Buffer.concat([length, body, check]);
  };
  const head = Buffer.alloc(13);
  head.writeUInt32BE(width, 0);
  head.writeUInt32BE(height, 4);
  head.set([8, 2, 0, 0, 0], 8);
  const rows = randomBytes(height * (width * 3 + 1));
  for (let row = 0; row < height; row++) rows[row * (width * 3 + 1)] = 0;
  return Buffer.concat([Buffer.from('89504e470d0a1a0a', 'hex'), chunk('IHDR', head), chunk('IDAT', deflateSync(rows)), chunk('IEND', Buffer.alloc(0))]);
}

/** A GIF with two pictures, which takes a bit more than two bytes for each point. */
export function noisyGif(width: number, height: number) {
  const CLEAR = 256;
  const picture = () => {
    const points = randomBytes(width * height);
    const codes: number[] = [];
    // Without repeats there would be nothing to gain, and before the table is full all codes have nine bits.
    for (let at = 0; at < points.length; at++) { if (at % 250 === 0) codes.push(CLEAR); codes.push(points[at]); }
    codes.push(CLEAR + 1);
    const packed = Buffer.alloc(Math.ceil(codes.length * 9 / 8));
    codes.forEach((code, i) => {
      const bit = i * 9;
      const both = code << (bit % 8);
      packed[bit >> 3] |= both & 255;
      packed[(bit >> 3) + 1] |= both >> 8;
    });
    const blocks: Buffer[] = [];
    for (let at = 0; at < packed.length; at += 255) { const part = packed.subarray(at, at + 255); blocks.push(Buffer.from([part.length]), part); }
    const size = Buffer.alloc(9);
    size.writeUInt16LE(width, 4);
    size.writeUInt16LE(height, 6);
    return Buffer.concat([Buffer.from('21f9040432000000', 'hex'), Buffer.from([0x2c]), size, Buffer.from([8]), ...blocks, Buffer.from([0])]);
  };
  const screen = Buffer.alloc(7);
  screen.writeUInt16LE(width, 0);
  screen.writeUInt16LE(height, 2);
  screen[4] = 0xf7;
  const loops = Buffer.concat([Buffer.from('21ff0b', 'hex'), Buffer.from('NETSCAPE2.0'), Buffer.from('0301000000', 'hex')]);
  return Buffer.concat([Buffer.from('GIF89a'), screen, randomBytes(768), loops, picture(), picture(), Buffer.from(';')]);
}
