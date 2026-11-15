# Pixels of one colour inside a rectangle of a binary PPM (grim -t ppm).
#   python3 -I count-region.py <file.ppm> <rrggbb> <x> <y> <w> <h>
# Prints the count; the rectangle is clipped to the image.
import sys

path, hexcol = sys.argv[1], sys.argv[2]
x, y, w, h = (int(v) for v in sys.argv[3:7])
data = open(path, "rb").read()
fields, pos = [], 0
while len(fields) < 4:
    while data[pos:pos + 1].isspace():
        pos += 1
    if data[pos:pos + 1] == b"#":
        while data[pos:pos + 1] not in (b"\n", b""):
            pos += 1
        continue
    start = pos
    while not data[pos:pos + 1].isspace():
        pos += 1
    fields.append(data[start:pos])
pos += 1
assert fields[0] == b"P6" and fields[3] == b"255", fields
iw, ih = int(fields[1]), int(fields[2])
want = bytes.fromhex(hexcol)
x0, y0 = max(0, x), max(0, y)
x1, y1 = min(iw, x + w), min(ih, y + h)
n = 0
for row in range(y0, y1):
    line = data[pos + (row * iw + x0) * 3: pos + (row * iw + x1) * 3]
    n += sum(1 for i in range(0, len(line), 3) if line[i:i + 3] == want)
print(n)
