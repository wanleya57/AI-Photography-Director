import struct, sys

path = sys.argv[1]
data = open(path, "rb").read()
i = 2
found = None
while i + 4 <= len(data):
    if data[i] != 0xFF:
        break
    marker = data[i + 1]
    if marker in (0xD8, 0xD9):
        i += 2
        continue
    length = struct.unpack(">H", data[i + 2:i + 4])[0]
    seg = data[i + 4:i + 2 + length]
    if marker == 0xE1 and seg[:6] == b"Exif\x00\x00":
        t = seg[6:]
        bo = ">" if t[:2] == b"MM" else "<"
        off = struct.unpack(bo + "I", t[4:8])[0]
        n = struct.unpack(bo + "H", t[off:off + 2])[0]
        for k in range(n):
            e = off + 2 + k * 12
            tag, typ, cnt = struct.unpack(bo + "HHI", t[e:e + 8])
            if tag == 0x0112:
                found = struct.unpack(bo + "H", t[e + 8:e + 10])[0]
    i += 2 + length

print("bytes=%d exif_orientation=%s" % (len(data), found))
