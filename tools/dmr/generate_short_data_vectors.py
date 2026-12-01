#!/usr/bin/env python3
"""Original generated D/H-SMS fixtures, not repaired user RF or vendor captures.

H-SMS zero fill is an explicit narrow test profile; its missing RF tail remains
unqualified. Checksums use the independent Python primitives in the TMS generator.
"""
from pathlib import Path


def make_short(kind, text='DATA TEST 001', mode='valid', private=False):
    from generate_data_vectors import packet_crc, header_crc
    assert kind in ('d', 'h')
    body = text.encode('utf-16be' if kind == 'd' else 'utf-16le')
    if mode == 'empty': body = b''
    if mode == 'bad-unicode': body = b'\xd8\x00' if kind == 'd' else b'\x00\xd8'
    if mode == 'interior-nul': body = ('A\0B').encode('utf-16be' if kind == 'd' else 'utf-16le')
    if mode == 'odd-text': body = body[:-1]
    if kind == 'd':
        prefix = bytes([0x12, 0x34, 0 if private else 2, 1, 1])
        if mode == 'swapped-ipid': prefix = b'\x2b\x00' + prefix[2:]
        if mode == 'unknown-address': prefix = prefix[:2] + b'\x10' + prefix[3:]
        if mode == 'wrong-destination': prefix = prefix[:2] + bytes([2 if private else 0]) + prefix[3:]
        if mode == 'extended-port': prefix = prefix[:3] + b'\0\1'
        if mode == 'location-port': prefix = prefix[:3] + b'\2\2'
        if mode == 'opcode': prefix = prefix[:3] + b'\x81\1'
        if mode == 'terminated': body += b'\0\0'
        if mode == 'double-nul': body += b'\0\0\0\0'
        data = prefix + body
    else:
        prefix = b'\0\0' if mode != 'bad-prefix' else b'\1\0'
        data = prefix + body + (b'' if mode == 'no-terminator' else b'\0\0')
    pad = (-len(data)-4) % 12
    padding = bytes(pad)
    if mode == 'bad-padding' and pad: padding = padding[:-1] + b'\1'
    if kind == 'h' and mode == 'no-terminator': padding = b'\x55' * pad
    if kind == 'h' and mode == 'long-tail': padding += bytes(12)
    payload = data + padding
    payload += packet_crc(payload)
    if mode == 'bad-packet-crc': payload = payload[:-1] + bytes([payload[-1] ^ 1])
    count = len(payload) // 12
    ids = bytes([0, 212, 49, 0, 48, 57])
    group = 0 if private else 128
    if kind == 'd':
        assert 1 <= count <= 127
        h = bytes([group | 2 | (pad & 16), 0x30 | (pad & 15)]) + ids + bytes([128 | count, 0])
        if mode == 'fragmented': h = h[:9] + b'\1'
        if mode == 'confirmed': h = bytes([h[0] | 1]) + h[1:]
        if mode == 'zero-blocks': h = h[:8] + b'\x80' + h[9:]
    else:
        assert 1 <= count <= 63
        h = bytes([group | 13 | (count & 0x30), 0xa0 | (count & 15)]) + ids + bytes([1, 0])
        if mode in ('bitpad', 'odd-text'): h = h[:9] + bytes([pad * 8])
        if mode == 'bitpad-unaligned': h = h[:9] + b'\1'
        if mode == 'bitpad-oversize': h = h[:9] + b'\xf8'
        if mode == 'dd-format': h = h[:8] + bytes([(0x15 << 2) | 1, 0])
        if mode == 'fragmented': h = h[:8] + b'\0\0'
        if mode == 'sarq': h = h[:8] + b'\3\0'
        if mode == 'confirmed': h = bytes([h[0] | 64]) + h[1:]
        if mode == 'zero-blocks': h = bytes([h[0] & ~0x30, h[1] & 0xf0]) + h[2:]
    if mode == 'wrong-service': h = h[:1] + bytes([0xf0 | (h[1] & 15)]) + h[2:]
    if mode == 'zero-source': h = h[:5] + bytes(3) + h[8:]
    h += header_crc(h)
    if mode == 'bad-header-crc': h = h[:-1] + bytes([h[-1] ^ 1])
    return h + payload


def generate_short(dest):
    dest = Path(dest)
    common = ['valid', 'empty', 'bad-unicode', 'interior-nul', 'odd-text',
              'bad-padding', 'bad-packet-crc', 'bad-header-crc', 'fragmented',
              'confirmed', 'zero-blocks', 'zero-source', 'wrong-service']
    extra = {'d': ['swapped-ipid', 'unknown-address', 'wrong-destination', 'extended-port',
                   'location-port', 'opcode', 'terminated', 'double-nul'],
             'h': ['bad-prefix', 'no-terminator', 'long-tail', 'bitpad', 'bitpad-unaligned',
                   'bitpad-oversize', 'dd-format', 'sarq']}
    for kind in ('d', 'h'):
        for mode in common + extra[kind]:
            # Use short body for the out-of-range bit-padding fixture.
            text = 'A' if mode == 'bitpad-oversize' else 'DATA TEST 001'
            (dest/f'{kind}sms-{mode}.bin').write_bytes(make_short(kind, text, mode))
        (dest/f'{kind}sms-private.bin').write_bytes(make_short(kind, private=True))
        (dest/f'{kind}sms-unicode.bin').write_bytes(make_short(kind, 'Porto șț 📡'))
        (dest/f'{kind}sms-one.bin').write_bytes(make_short(kind, 'A'))
    for blocks, chars in [(16, 92), (32, 188), (63, 374)]:
        packet = make_short('h', 'X' * chars)
        assert len(packet) == (blocks+1)*12
        assert packet[0] == 0x8d | (blocks & 0x30)
        (dest/f'hsms-blocks-{blocks}.bin').write_bytes(packet)
    packet = make_short('d', 'X' * 757)
    assert len(packet) == 128*12
    (dest/'dsms-max.bin').write_bytes(packet)
