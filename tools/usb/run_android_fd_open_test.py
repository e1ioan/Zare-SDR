#!/usr/bin/env python3
"""Production librtlsdr open regression; linker-wrapped libusb prevents hardware I/O."""
from pathlib import Path
import subprocess
import tempfile

root = Path(__file__).resolve().parents[2]
rtl = root / 'native/vendor/rtl-sdr-2.0.2'
usb = root / 'native/vendor/libusb-1.0.27'
wrap = ['init_context', 'wrap_sys_device', 'get_device', 'get_device_descriptor',
        'kernel_driver_active', 'claim_interface', 'release_interface', 'control_transfer',
        'reset_device', 'close', 'exit']
with tempfile.TemporaryDirectory(prefix='zare-android-fd-') as directory:
    binary = Path(directory) / 'test'
    subprocess.run(['cc', '-std=gnu11', '-O1', '-g', '-I'+str(rtl/'include'), '-I'+str(usb/'libusb'),
                    str(root/'tools/usb/android_fd_open_test.c'), str(rtl/'src/librtlsdr.c'),
                    *map(str, sorted((rtl/'src').glob('tuner_*.c'))),
                    *['-Wl,--wrap=libusb_'+name for name in wrap],
                    '-l:libusb-1.0.so.0', '-lm', '-o', str(binary)], check=True)
    subprocess.run([str(binary)], check=True)
