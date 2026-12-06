#!/usr/bin/env python3
# Manual hardware test of the HYPPO frame loop (src/main/asm/hyppo, part of m65fs, GPL-3).
# Needs a core with the run-and-continue trap (mega65-core branch 794) and remote mode on.
#
#   hyppo-loop-test.py [-i IF] [-m M65_LINK_LOCAL] [--debug] trigger | border C | echo [N] | resume
#
# echo N sends N pings, one after the other, and checks the replies.
import argparse, ipaddress, os, socket, struct, subprocess, sys, tempfile, time

ASM = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'src', 'main', 'asm', 'hyppo')
PORT = 4510
MAGIC = bytes([0xa9, 0xd6, 0x5b, 0xa3, 0x00])      # LDA #$D6 / TAB / LDZ #0
HDR, FRAME_HEADERS, ECHO_SIZE = 0x40, 62, 64

def assemble(src, *defines):
    with tempfile.TemporaryDirectory() as d:
        out = os.path.join(d, 'out.bin')
        subprocess.run(['acme', '--cpu', 'm65', '-f', 'plain', *defines, '-o', out, src],
                       cwd=ASM, check=True)
        return open(out, 'rb').read()

def link_local(ifname):
    out = subprocess.run(['ip', '-6', '-o', 'addr', 'show', 'dev', ifname, 'scope', 'link'],
                         capture_output=True, text=True, check=True).stdout
    return ipaddress.IPv6Address(out.split()[3].split('/')[0])

def mac_of(ll):                                     # EUI-64 link-local -> MAC
    b = ll.packed[8:]
    return bytes([b[0] ^ 2, b[1], b[2], b[5], b[6], b[7]])

def csum(data):
    if len(data) % 2:
        data += b'\0'
    s = sum(struct.unpack('!%dH' % (len(data) // 2), data))
    while s >> 16:
        s = (s & 0xffff) + (s >> 16)
    return (~s & 0xffff) or 0xffff

def reply_header(a, sport, dport, data):
    udp_len = 8 + len(data)
    pseudo = a.m65_ip.packed + a.pc_ip.packed + struct.pack('!I3xB', udp_len, 17)
    udp = struct.pack('!HHHH', sport, dport, udp_len, 0)
    c = csum(pseudo + udp + data)
    return (a.pc_mac + a.m65_mac + b'\x86\xdd'
            + struct.pack('!IHBB', 0x60000000, udp_len, 17, 64) + a.m65_ip.packed + a.pc_ip.packed
            + struct.pack('!HHHH', sport, dport, udp_len, c))

def main():
    p = argparse.ArgumentParser()
    p.add_argument('-i', dest='ifname', default='enp14s0')
    p.add_argument('-m', dest='m65', default='fe80::e07a:2ff:feff:86e4')
    p.add_argument('--debug', action='store_true')
    p.add_argument('cmd')
    p.add_argument('arg', nargs='?')
    a = p.parse_args()
    a.m65_ip = ipaddress.IPv6Address(a.m65)
    a.m65_mac = mac_of(a.m65_ip)
    a.pc_ip = link_local(a.ifname)
    a.pc_mac = bytes.fromhex(open('/sys/class/net/%s/address' % a.ifname).read().strip().replace(':', ''))
    idx = socket.if_nametoindex(a.ifname)
    s = socket.socket(socket.AF_INET6, socket.SOCK_DGRAM)
    s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_MULTICAST_IF, idx)
    s.bind(('::', 0, 0, idx))
    s.settimeout(1.0)
    send = lambda pl: s.sendto(bytes(pl), ('ff02::1', PORT, 0, idx))

    if a.cmd == 'trigger':
        boot = assemble('loop.a', *(['-DDEBUG=1'] if a.debug else []))
        pl = bytearray(max(128, 0x30 + len(boot)))
        pl[0x24:0x30] = b'\x65GSKEYCODE\x00\x80'
        pl[0x30:0x30 + len(boot)] = boot
        send(pl)
    elif a.cmd == 'border':
        send(MAGIC + bytes([0xa9, int(a.arg, 0), 0x8d, 0x20, 0xd0, 0x60]))  # LDA #c / STA $D020 / RTS
    elif a.cmd == 'resume':
        send(MAGIC + bytes([0x85, 0x7f]))                                  # STA $7F = $D67F
    elif a.cmd == 'echo':
        code = assemble('echo.a')
        ok = 0
        n = int(a.arg or 1)
        for i in range(n):
            data = struct.pack('<I', i) + os.urandom(ECHO_SIZE - 4)
            pl = code + reply_header(a, PORT, s.getsockname()[1], data) + data
            t = time.perf_counter()
            send(pl)
            try:
                r, src = s.recvfrom(2048)
                dt = (time.perf_counter() - t) * 1000
                good = r == data
                ok += good
                print('echo %d: %s from %s, %.2f ms' % (i, 'ok' if good else 'WRONG DATA', src[0], dt))
            except socket.timeout:
                print('echo %d: no reply' % i)
        print('%d/%d replies ok' % (ok, n))
        return 0 if ok == n else 1
    else:
        p.error('unknown command ' + a.cmd)
    print('sent', a.cmd, a.arg or '')

sys.exit(main())
