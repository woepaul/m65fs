#!/usr/bin/env python3
# Manual hardware test of the HYPPO frame loop (src/main/asm/hyppo, part of m65fs, GPL-3).
# Needs a core with the run-and-continue trap (mega65-core branch 794) and remote mode on.
#
#   hyppo-loop-test.py [-i IF] [-m M65_LINK_LOCAL] [--debug]
#                      trigger | border C | echo [N] | peek ADDR [N] | poke ADDR HEX |
#                      sdread SECTOR | sdwrite-test SECTOR | doscall CALL | resume
#
# echo N sends N pings, one after the other, and checks the replies. peek reads N bytes
# (default 16, at most 256) from a 28-bit address, poke writes the bytes given in hex.
# sdread and sdwrite-test save the program's SD sector buffer and sector number first and
# restore them afterwards; sdwrite-test writes a random pattern, reads it back and puts the
# sector's original contents back (pick a sector of a scratch file; sectors below 2048, the
# MBR and the system configuration in sector 1, are refused).
import argparse, ipaddress, os, socket, struct, subprocess, sys, tempfile, time

ASM = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'src', 'main', 'asm', 'hyppo')
PORT = 4510
MAGIC = bytes([0xa9, 0xd6, 0x5b, 0xa3, 0x00])      # LDA #$D6 / TAB / LDZ #0
HDR, FRAME_HEADERS, ECHO_SIZE = 0x40, 62, 64

def assemble(src, *defines, labels=False):
    with tempfile.TemporaryDirectory() as d:
        out, lbl = os.path.join(d, 'out.bin'), os.path.join(d, 'out.lbl')
        subprocess.run(['acme', '--cpu', 'm65', '-f', 'plain', *defines, '-l', lbl, '-o', out, src],
                       cwd=ASM, check=True)
        code = open(out, 'rb').read()
        if not labels:
            return code
        syms = {}
        for line in open(lbl):
            f = line.split()
            if len(f) >= 3 and f[1] == '=':
                syms[f[0]] = int(f[2].lstrip('$'), 16)
        return code, syms

def link_local(ifname):
    out = subprocess.run(['ip', '-6', '-o', 'addr', 'show', 'dev', ifname, 'scope', 'link'],
                         capture_output=True, text=True, check=True).stdout
    return ipaddress.IPv6Address(out.split()[3].split('/')[0])

def mac_of(ll):                                     # EUI-64 link-local -> MAC
    b = ll.packed[8:]
    return bytes([b[0] ^ 2, b[1], b[2], b[5], b[6], b[7]])

def ones_sum(data):
    if len(data) % 2:
        data += b'\0'
    s = sum(struct.unpack('!%dH' % (len(data) // 2), data))
    while s >> 16:
        s = (s & 0xffff) + (s >> 16)
    return s

def csum(data):
    return (~ones_sum(data) & 0xffff) or 0xffff

# Reply header for a reply with the given data; with data=None of length n, the checksum
# field holds the partial sum without the data (the MEGA65 adds the data, peek.a).
def reply_header(a, sport, dport, data, n=None, tag=b''):
    udp_len = 8 + (len(data) if data is not None else len(tag) + n)
    pseudo = a.m65_ip.packed + a.pc_ip.packed + struct.pack('!I3xB', udp_len, 17)
    udp = struct.pack('!HHHH', sport, dport, udp_len, 0)
    c = csum(pseudo + udp + data) if data is not None else ones_sum(pseudo + udp + tag)
    return (a.pc_mac + a.m65_mac + b'\x86\xdd'
            + struct.pack('!IHBB', 0x60000000, udp_len, 17, 64) + a.m65_ip.packed + a.pc_ip.packed
            + struct.pack('!HHHH', sport, dport, udp_len, c))

SECBUF = 0xffd6e00                                  # SD sector buffer
SDREGS = 0xffd3681                                  # $D681-$D684: sector number

class NoReply(Exception):
    pass

TAG = [0]
RECV_TIMEOUT = [1.0]

def new_tag():
    TAG[0] = (TAG[0] + 1) & 0xffff
    return struct.pack('>H', TAG[0])

def recv(s, what, tag=None):
    deadline = time.monotonic() + RECV_TIMEOUT[0]
    while True:
        s.settimeout(max(0.001, deadline - time.monotonic()))
        try:
            r = s.recvfrom(2048)[0]
        except socket.timeout:
            raise NoReply(what)
        if tag is None or r[:2] == tag:
            return r
        print('(%s: ignored a reply with tag %s)' % (what, r[:2].hex()))

def dump(addr, r):
    for o in range(0, len(r), 16):
        print('%07X  %s' % (addr + o, ' '.join('%02x' % b for b in r[o:o + 16])))

def fill(name, a, s, extra=b''):
    code, sym = assemble(name, labels=True)
    pl = bytearray(code) + extra
    def put(field, b):
        o = sym[field] - 0x6840
        assert len(pl) >= o + len(b)
        pl[o:o + len(b)] = b
    return pl, put, (lambda field: sym[field] - 0x6840)

def r_peek(a, s, send, addr, n):
    out = b''
    while len(out) < n:                               # 1..256 bytes, within a 64K bank
        at = addr + len(out)
        out += r_peek1(a, s, send, at, min(256, n - len(out), 0x10000 - (at & 0xffff)))
    return out

def r_peek1(a, s, send, addr, n):
    assert 1 <= n <= 256 and (addr & 0xffff) + n <= 0x10000
    pl, put, off = fill('peek.a', a, s)
    tag = new_tag()
    put('src', struct.pack('<I', addr))
    put('dst', struct.pack('<I', 0xffde800 + FRAME_HEADERS + 2))
    put('count', bytes([n - 1]))
    put('txlen', struct.pack('<H', FRAME_HEADERS + 2 + n))
    put('hdr', reply_header(a, PORT, s.getsockname()[1], None, n, tag) + tag)
    send(pl)
    return recv(s, 'peek', tag)[2:2 + n]

def r_poke(a, s, send, addr, data):
    assert 1 <= len(data) <= 1200
    pl, put, off = fill('poke.a', a, s, data)
    bank = (addr >> 16) & 0x0f
    if addr >> 16 == 0xffd:
        bank |= 0x80                                  # I/O, as the Ethernet bank $8D
    put('dst_mb', bytes([addr >> 20]))
    put('count', struct.pack('<H', len(data)))
    put('src', struct.pack('<H', 0xe802 + FRAME_HEADERS + off('data')))
    put('dst', struct.pack('<HB', addr & 0xffff, bank))
    tag = new_tag()
    put('hdr', reply_header(a, PORT, s.getsockname()[1], tag) + tag)
    send(pl)
    recv(s, 'poke', tag)

def r_sdcmd(a, s, send, sector, cmds):
    pl, put, off = fill('sdcmd.a', a, s)
    put('sector', struct.pack('<I', sector))
    put('cmd', bytes(cmds))
    tag = new_tag()
    put('hdr', reply_header(a, PORT, s.getsockname()[1], tag) + tag)
    send(pl)
    recv(s, 'sdcmd', tag)

SHADOW = 0xffd3640                                  # $D640-: the frozen program's registers

def r_regs(a, s, send, data):
    assert 1 <= len(data) <= 0x3f
    pl, put, off = fill('regs.a', a, s)
    put('count', bytes([len(data)]))
    put('data', bytes(data))
    tag = new_tag()
    put('hdr', reply_header(a, PORT, s.getsockname()[1], tag) + tag)
    send(pl)
    recv(s, 'regs', tag)

# The trigger frame. It also carries call.a's stub and vectors at the same offsets: the
# Ethernet controller shows the trigger frame in the RX window a few cycles before the CPU
# takes the trap, so a CPU waiting in the stub (in the RX window) must find the same bytes.
def trigger(a, send):
    boot = assemble('loop.a', *(['-DDEBUG=1'] if a.debug else []))
    call, sym = assemble('call.a', labels=True)
    stub, stub_end, vec = sym['stub'] - 0x6840, sym['stub_end'] - 0x6840, sym['vectors'] - 0x6840
    assert stub_end <= 0x24 and 0x30 + len(boot) <= vec
    pl = bytearray(vec + 6)
    # not call.a's first bytes: the request magic would make the loop run this frame (the
    # loop sees the trigger frame once more after the ACK)
    pl[stub:stub_end] = call[stub:stub_end]
    pl[0x24:0x30] = b'\x65GSKEYCODE\x00\x80'
    pl[0x30:0x30 + len(boot)] = boot
    pl[vec:vec + 6] = call[vec:vec + 6]
    send(pl)

# A hypervisor DOS call in user mode (call.a): returns the shadow registers $D640-$D649
# after the call (A, X, Y, Z, B, SPL, SPH, P, PCL, PCH); the program's state is restored.
def r_doscall(a, s, send, call, x=0, y=0, z=0):
    saved = r_peek(a, s, send, SHADOW, 20)[:19]       # $D640-$D652
    pl, put, off = fill('call.a', a, s)
    regs = bytearray(saved)
    regs[0:4] = bytes([call, x, y, z])
    regs[7] |= 0x04                                   # P: I, no interrupts in the stub
    regs[8:10] = struct.pack('<H', 0x6840 + off('stub'))
    regs[10:12] = b'\x8d\x80'                        # MAPLO: $FFDE000 at $6000 (block 3)
    regs[12:14] = b'\x8c\xe9'                        # MAPHI: $E000 -> $FFDC900 (block 7),
    regs[14:16] = b'\xff\xff'                        # so $FFFA is this frame's vectors
    regs[16] |= 0x07                                  # CPU port: bits 0-2 outputs,
    regs[17] = (regs[17] & 0xf8) | 0x05               # I/O visible
    regs[18] = (regs[18] & 0xfc) | 0x03               # MEGA65 I/O personality
    r_regs(a, s, send, regs)
    tag = new_tag()
    put('hdr', reply_header(a, PORT, s.getsockname()[1], tag) + tag)
    send(pl)                                          # the loop ends, the stub calls,
    RECV_TIMEOUT[0], t0 = 3.0, RECV_TIMEOUT[0]
    try:
        recv(s, 'doscall done', tag)                  # then reports that it is done
    finally:
        RECV_TIMEOUT[0] = t0
    trigger(a, send)
    time.sleep(0.05)
    res = r_peek(a, s, send, SHADOW, 19)
    if a.verbose:
        print('program  ', saved.hex(' '))
        print('set      ', regs.hex(' '))
        print('after    ', res.hex(' '))
        sp = res[5] | res[6] << 8
        st = r_peek(a, s, send, sp + 1, 4)
        print('stack at %04X: %s (P, return address if an interrupt pushed)' % (sp + 1, st.hex(' ')))
    r_regs(a, s, send, saved)
    return res
# The frozen program's SD state: sector buffer and sector number.
def save_sd(a, s, send):
    return (r_peek(a, s, send, SECBUF, 256) + r_peek(a, s, send, SECBUF + 256, 256),
            r_peek(a, s, send, SDREGS, 4))

def restore_sd(a, s, send, saved):
    r_poke(a, s, send, SECBUF, saved[0])
    r_poke(a, s, send, SDREGS, saved[1])

def main():
    p = argparse.ArgumentParser()
    p.add_argument('-i', dest='ifname', default='enp14s0')
    p.add_argument('-m', dest='m65', default='fe80::e07a:2ff:feff:86e4')
    p.add_argument('--debug', action='store_true')
    p.add_argument('-v', dest='verbose', action='store_true')
    p.add_argument('-p', dest='port', type=int, default=0)
    p.add_argument('cmd')
    p.add_argument('arg', nargs='?')
    p.add_argument('extra', nargs='?')
    a = p.parse_args()
    a.m65_ip = ipaddress.IPv6Address(a.m65)
    a.m65_mac = mac_of(a.m65_ip)
    a.pc_ip = link_local(a.ifname)
    a.pc_mac = bytes.fromhex(open('/sys/class/net/%s/address' % a.ifname).read().strip().replace(':', ''))
    idx = socket.if_nametoindex(a.ifname)
    s = socket.socket(socket.AF_INET6, socket.SOCK_DGRAM)
    s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_MULTICAST_IF, idx)
    s.bind(('::', a.port, 0, idx))
    s.settimeout(1.0)
    send = lambda pl: s.sendto(bytes(pl), ('ff02::1', PORT, 0, idx))

    if a.cmd == 'peek-stress':                      # peek-stress ADDR,N[;ADDR,N...] TRIES
        RECV_TIMEOUT[0] = 0.1
        cases = [(int(x.split(',')[0], 16), int(x.split(',')[1])) for x in a.arg.split(';')]
        tries = int(a.extra or 100)
        for addr, n in cases:
            res = ''
            for _ in range(tries):
                try:
                    r_peek(a, s, send, addr, n)
                    res += '.'
                except NoReply:
                    res += 'X'
            print('%07X x%-3d %d/%d %s' % (addr, n, res.count('.'), tries, res if tries <= 40 else ''))
        return 0
    if a.cmd == 'peek-random':                      # peek-random TRIES: random data, counts, addresses
        import random
        RECV_TIMEOUT[0] = 0.1
        rnd, bad = random.Random(), 0
        for i in range(int(a.arg or 100)):
            n = rnd.randint(1, 256)
            addr = 0x8000000 + rnd.randrange(0x20000 - 256)
            data = bytes(rnd.randrange(256) for _ in range(n))
            try:
                r_poke(a, s, send, addr, data)
                if r_peek(a, s, send, addr, n) != data:
                    bad += 1
                    print('wrong data: %07X x%d' % (addr, n))
            except NoReply as e:
                bad += 1
                print('no reply (%s): %07X x%d' % (e, addr, n))
        print('%d failures' % bad)
        return 0
    if a.cmd == 'trigger':
        trigger(a, send)
    elif a.cmd == 'border':
        send(MAGIC + bytes([0xa9, int(a.arg, 0), 0x8d, 0x20, 0xd0, 0x60]))  # LDA #c / STA $D020 / RTS
    elif a.cmd == 'peek':
        addr, n = int(a.arg, 16), 16
        if a.extra:
            n = int(a.extra, 0)
        t = time.perf_counter()
        try:
            r = r_peek(a, s, send, addr, n)
        except NoReply:
            print('peek: no reply')
            return 1
        dt = (time.perf_counter() - t) * 1000
        for o in range(0, n, 16):
            print('%07X  %s' % (addr + o, ' '.join('%02x' % b for b in r[o:o + 16])))
        print('(%.2f ms)' % dt)
    elif a.cmd == 'poke':
        addr, data = int(a.arg, 16), bytes.fromhex(a.extra)
        assert 1 <= len(data) <= 1200
        code, sym = assemble('poke.a', labels=True)
        pl = bytearray(code) + data
        off = lambda name: sym[name] - 0x6840
        def put(name, b):
            pl[off(name):off(name) + len(b)] = b
        bank = (addr >> 16) & 0x0f
        if addr >> 16 == 0xffd:
            bank |= 0x80                                  # I/O, as the Ethernet bank $8D
        put('dst_mb', bytes([addr >> 20]))
        put('count', struct.pack('<H', len(data)))
        put('src', struct.pack('<H', 0xe802 + FRAME_HEADERS + off('data')))
        put('dst', struct.pack('<HB', addr & 0xffff, bank))
        put('hdr', reply_header(a, PORT, s.getsockname()[1], b''))
        t = time.perf_counter()
        send(pl)
        try:
            s.recvfrom(2048)
            print('poke: %d bytes at %07X acknowledged (%.2f ms)' % (len(data), addr, (time.perf_counter() - t) * 1000))
        except socket.timeout:
            print('poke: no acknowledgement')
            return 1
    elif a.cmd == 'doscall':
        call = int(a.arg, 16)
        r = r_doscall(a, s, send, call)
        print('DOS call $%02X: A=%02x X=%02x Y=%02x Z=%02x P=%02x (carry %s) PC=%04x'
              % (call, r[0], r[1], r[2], r[3], r[7], 'set' if r[7] & 1 else 'clear', r[8] | r[9] << 8))
    elif a.cmd == 'regs-test':
        before = r_peek(a, s, send, SHADOW, 19)
        print('before   ', before.hex(' '))
        test = bytearray(before)
        test[0:4] = b'\x12\x34\x56\x78'
        r_regs(a, s, send, test)
        print('written  ', r_peek(a, s, send, SHADOW, 19).hex(' '))
        r_regs(a, s, send, before)
        print('restored ', r_peek(a, s, send, SHADOW, 19).hex(' '))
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
    elif a.cmd == 'peek':
        addr, n = int(a.arg, 16), int(a.extra or '16', 0)
        t = time.perf_counter()
        r = r_peek(a, s, send, addr, n)
        dump(addr, r)
        print('(%.2f ms)' % ((time.perf_counter() - t) * 1000))
    elif a.cmd == 'poke':
        addr, data = int(a.arg, 16), bytes.fromhex(a.extra)
        t = time.perf_counter()
        r_poke(a, s, send, addr, data)
        print('poke: %d bytes at %07X acknowledged (%.2f ms)' % (len(data), addr, (time.perf_counter() - t) * 1000))
    elif a.cmd == 'sdread':
        sector = int(a.arg, 0)
        t = time.perf_counter()
        saved = save_sd(a, s, send)
        r_sdcmd(a, s, send, sector, (0x41, 0x02))
        data = r_peek(a, s, send, SECBUF, 256) + r_peek(a, s, send, SECBUF + 256, 256)
        restore_sd(a, s, send, saved)
        dt = (time.perf_counter() - t) * 1000
        dump(0, data)
        print('sector %d read, program state restored (%.2f ms)' % (sector, dt))
    elif a.cmd == 'sdwrite-test':
        sector = int(a.arg, 0)
        if sector < 2048:                             # MBR, system configuration (sector 1), ...
            p.error('refusing to write a sector in front of the first partition')
        saved = save_sd(a, s, send)
        def rd():
            r_sdcmd(a, s, send, sector, (0x41, 0x02))
            return r_peek(a, s, send, SECBUF, 256) + r_peek(a, s, send, SECBUF + 256, 256)
        def wr(d):
            r_poke(a, s, send, SECBUF, d)
            r_sdcmd(a, s, send, sector, (0x57, 0x03))
        orig = rd()
        pattern = os.urandom(512)
        wr(pattern)
        back = rd()
        wr(orig)
        again = rd()
        restore_sd(a, s, send, saved)
        print('pattern written and read back: %s' % ('ok' if back == pattern else 'WRONG'))
        print('original contents restored:    %s' % ('ok' if again == orig else 'WRONG'))
        return 0 if back == pattern and again == orig else 1
    elif a.cmd == 'doscall':
        call = int(a.arg, 16)
        r = r_doscall(a, s, send, call)
        print('DOS call $%02X: A=%02x X=%02x Y=%02x Z=%02x P=%02x (carry %s) PC=%04x'
              % (call, r[0], r[1], r[2], r[3], r[7], 'set' if r[7] & 1 else 'clear', r[8] | r[9] << 8))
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

try:
    sys.exit(main())
except NoReply as e:
    print('%s: no reply' % e)
    sys.exit(1)
