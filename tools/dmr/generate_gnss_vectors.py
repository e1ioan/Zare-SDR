"""Original synthetic RMC packets; no recorded RF or repaired bytes."""
def generate_gnss(dest):
    from generate_data_vectors import packet_crc, header_crc
    for mode in ['valid','terminated','void','zero','south-east','bad-nmea','bad-crc','wrong-port','malformed']:
        body='GPRMC,120000.125,A,4100.000,N,00800.000,W,1.0,90.0,010126,,,A'
        if mode=='void': body=body.replace(',A,',',V,')
        if mode=='zero': body=body.replace('4100.000','0000.000').replace('00800.000','00000.000')
        if mode=='south-east': body=body.replace(',N,',',S,').replace(',W,',',E,')
        if mode=='malformed': body=body.replace('4100.000','4160.000')
        checksum=0
        for b in body.encode('ascii'): checksum^=b
        if mode=='bad-nmea': checksum^=1
        sentence=f'${body}*{checksum:02X}\r\n'.encode('ascii')
        if mode=='terminated': sentence+=b'\0'
        port=10111 if mode=='wrong-port' else 10110
        payload=b'\x00\x01\x00\x00\x00'+port.to_bytes(2,'big')*2+sentence
        pad=(-len(payload)-4)%12
        payload+=bytes(pad);payload+=packet_crc(payload)
        if mode=='bad-crc': payload=payload[:-1]+bytes([payload[-1]^1])
        header=bytes([2|(pad&16),0x30|(pad&15)])+bytes.fromhex('00d431003039')+bytes([128|len(payload)//12,0])
        (dest/f'gnss-{mode}.bin').write_bytes(header+header_crc(header)+payload)
