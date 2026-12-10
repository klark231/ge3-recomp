#!/usr/bin/env python3
"""GOD EATER 3 Steam (PC) save -> Switch save: the same conversion as the app's import (android/.../SteamSave.java).

Usage: ge3_steam_save.py <Steam savedata00.bin> <out savedata00.bin> [<a Switch savedata00.bin as the template>]
       ge3_steam_save.py --to-pc <Switch savedata00.bin> <out savedata00.bin> [<a Steam savedata00.bin as the template>]

savedata00.bin: PC 0x1e61050 bytes -> Switch 0xccd070. Header +0xc: CRC-32/BZIP2 of the whole file with that field
zeroed (poly 0x04C11DB7, init ~0, final xor, not reflected), the same for systemdata.bin.
"""
import struct, sys

SW_SIZE, PC_SIZE = 0xCCD070, 0x1E61050

# (switch start, switch end, source): source is a PC offset, 'T' (the Switch template's bytes) or 'Z' (zeros)
MAP = [
    (0x000000, 0x000034, 0x000000),
    (0x000034, 0x000038, 'T'),          # Switch-only field before the name
    (0x000038, 0x000094, 0x000034),     # name, ID, appearance...
    (0x000094, 0x000098, 'Z'),          # padding before 8-byte fields on the Switch
    (0x000098, 0x000500, 0x000090),
    (0x000500, 0x1C8F8C, 0x000500),     # (PC has 8 more bytes of zeros before 0x500)
    (0x1C8F8C, 0x1C8F90, 'T'),          # Switch-only field
    (0x1C8F90, 0x1D9F88, 0x1C8F8C),
    # 6 records of 0x30 bytes (PC 0x2c) at 0x1d9f88: see below
    (0x1DA0A8, 0x1DB0A4, 0x1DA08C),
    (0x1DB0A4, 0x1DB0A8, 'T'),          # Switch-only field
    (0x1DB0A8, 0x1DCE2C, 0x1DB088),
    (0x1DCE2C, 0x1E03C0, 'T'),          # recent rooms / players: std::wstring and pointers on the PC
    (0x1E03C0, 0x1EB560, 0x1E03A0),
    (0x1EB560, 0x41F0D8, 'Z'),          # photos (PC 1920x1080 BC1, Switch 1280x720): left empty
    (0x41F0D8, SW_SIZE, 0x15B30B8),
]
REC_SW, REC_PC, REC_N, REC_SW_STRIDE, REC_PC_STRIDE = 0x1D9F88, 0x1D9F84, 6, 0x30, 0x2C

def crc32_bzip2(data):
    table = []
    for i in range(256):
        c = i << 24
        for _ in range(8):
            c = ((c << 1) ^ 0x04C11DB7) & 0xFFFFFFFF if c & 0x80000000 else (c << 1) & 0xFFFFFFFF
        table.append(c)
    crc = 0xFFFFFFFF
    for b in data:
        crc = ((crc << 8) & 0xFFFFFFFF) ^ table[((crc >> 24) ^ b) & 0xFF]
    return crc ^ 0xFFFFFFFF

def fix_checksum(buf):
    buf[12:16] = b'\0\0\0\0'
    buf[12:16] = struct.pack('<I', crc32_bzip2(bytes(buf)))

def convert(pc, template=None):
    assert len(pc) == PC_SIZE, hex(len(pc))
    assert struct.unpack_from('<I', pc, 0)[0] == 0x233
    out = bytearray(SW_SIZE)
    for a, b, src in MAP:
        if src == 'Z':
            continue
        if src == 'T':
            if template:
                out[a:b] = template[a:b]
            continue
        out[a:b] = pc[src:src + (b - a)]
    for k in range(REC_N):
        s, p = REC_SW + k * REC_SW_STRIDE, REC_PC + k * REC_PC_STRIDE
        out[s:s + 0xC] = pc[p:p + 0xC]
        out[s + 0x10:s + 0x30] = pc[p + 0xC:p + 0x2C]
    struct.pack_into('<I', out, 8, SW_SIZE)
    fix_checksum(out)
    return out

def to_pc(sw, template=None):
    assert len(sw) == SW_SIZE and struct.unpack_from('<I', sw, 0)[0] == 0x233
    if template is not None and len(template) != PC_SIZE:
        template = None
    out = bytearray(template) if template else bytearray(PC_SIZE)
    if not template:
        out[0:8] = sw[0:8]
    for a, b, src in MAP:
        if isinstance(src, int):
            out[src:src + (b - a)] = sw[a:b]
    for k in range(REC_N):
        s, p = REC_SW + k * REC_SW_STRIDE, REC_PC + k * REC_PC_STRIDE
        out[p:p + 0xC] = sw[s:s + 0xC]
        out[p + 0xC:p + 0x2C] = sw[s + 0x10:s + 0x30]
    struct.pack_into('<I', out, 8, PC_SIZE)
    fix_checksum(out)
    return out

if __name__ == '__main__':
    args = sys.argv[1:]
    back = args and args[0] == '--to-pc'
    if back:
        args = args[1:]
    src = open(args[0], 'rb').read()
    tpl = open(args[2], 'rb').read() if len(args) > 2 else None
    open(args[1], 'wb').write(to_pc(src, tpl) if back else convert(src, tpl))
