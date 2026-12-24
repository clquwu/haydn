"""huge-gif.py FILE: a GIF of 4000 by 4000 pixels with two frames of one color each. Small to send, 64 MB a frame to show."""
import sys

SIDE = 4000
CLEAR, END = 4, 5


def frame(color):
    out, bits, count = bytearray(), 0, 0

    def put(code, size):
        nonlocal bits, count
        bits |= code << count
        count += size
        while count >= 8:
            out.append(bits & 255)
            bits >>= 8
            count -= 8

    left = SIDE * SIDE
    put(CLEAR, 3)
    while left:
        # Each code after a clear stands for one more pixel than the one before.
        put(color, 3)
        left -= 1
        table, size, run = 6, 3, 2
        while left >= run and table < 4095:
            put(table, size)
            left -= run
            run += 1
            table += 1
            if table == 1 << size and size < 12:
                size += 1
        # The next code is still read with this size.
        put(CLEAR if left else END, size)
    if count:
        out.append(bits & 255)
    blocks = b''.join(bytes([len(out[i:i + 255])]) + bytes(out[i:i + 255]) for i in range(0, len(out), 255))
    side = SIDE.to_bytes(2, 'little')
    return b'\x21\xf9\x04\x04\x32\0\0\0' + b'\x2c\0\0\0\0' + side + side + b'\0' + b'\x02' + blocks + b'\0'


side = SIDE.to_bytes(2, 'little')
with open(sys.argv[1], 'wb') as file:
    file.write(b'GIF89a' + side + side + b'\x91\0\0' + bytes([200, 40, 40, 40, 40, 200, 0, 0, 0, 255, 255, 255])
               + b'\x21\xff\x0bNETSCAPE2.0\x03\x01\0\0\0' + frame(0) + frame(1) + b';')
