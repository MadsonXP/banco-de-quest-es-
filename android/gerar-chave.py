#!/usr/bin/env python3
"""Gera a chave de assinatura do APK de forma determinística a partir de
KEY_SEED (secret do GitHub): mesma semente -> mesma chave e mesmo
certificado em todo build, então o APK novo instala por cima do antigo
sem conflito de pacote. A semente nunca fica no repositório."""
import hashlib, os, subprocess, sys

# Curva P-256
p = 0xffffffff00000001000000000000000000000000ffffffffffffffffffffffff
a = p - 3
b = 0x5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b
Gx = 0x6b17d1f2e12c4247f8bce6e563a440f277037d812deb33a0f4a13945d898c296
Gy = 0x4fe342e2fe1a7f9b8ee7eb4a7c0f9e162bce33576b315ececbb6406837bf51f5
n = 0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551

def inv(x): return pow(x, -1, p)
def add(P, Q):
    if P is None: return Q
    if Q is None: return P
    x1, y1 = P; x2, y2 = Q
    if x1 == x2 and (y1 + y2) % p == 0: return None
    if P == Q: m = (3 * x1 * x1 + a) * inv(2 * y1) % p
    else: m = (y2 - y1) * inv(x2 - x1) % p
    x3 = (m * m - x1 - x2) % p
    return (x3, (m * (x1 - x3) - y1) % p)
def mul(k, P):
    R = None
    while k:
        if k & 1: R = add(R, P)
        P = add(P, P); k >>= 1
    return R

def der_len(l):
    if l < 128: return bytes([l])
    bs = l.to_bytes((l.bit_length() + 7) // 8, 'big')
    return bytes([0x80 | len(bs)]) + bs
def tlv(tag, content): return bytes([tag]) + der_len(len(content)) + content

seed = os.environ['KEY_SEED']
d = int.from_bytes(hashlib.sha256(('banco-de-questoes:' + seed).encode()).digest(), 'big') % (n - 1) + 1
x, y = mul(d, (Gx, Gy))
pub = b'\x04' + x.to_bytes(32, 'big') + y.to_bytes(32, 'big')
# SEC1 ECPrivateKey com curva nomeada P-256 e chave pública
oid_p256 = bytes.fromhex('06082a8648ce3d030107')
ec_priv = tlv(0x30,
    tlv(0x02, b'\x01') +
    tlv(0x04, d.to_bytes(32, 'big')) +
    tlv(0xa0, oid_p256) +
    tlv(0xa1, tlv(0x03, b'\x00' + pub)))
import base64
pem = '-----BEGIN EC PRIVATE KEY-----\n' + '\n'.join(
    base64.b64encode(ec_priv).decode()[i:i+64] for i in range(0, len(base64.b64encode(ec_priv)), 64)) + '\n-----END EC PRIVATE KEY-----\n'
# Certificado X.509 montado à mão com datas/serial fixos e assinatura
# ECDSA determinística (RFC 6979): o certificado sai idêntico em todo build.
import hmac as hmac_mod
def der_int(v):
    bs = v.to_bytes(max(1, (v.bit_length() + 7) // 8), 'big')
    if bs[0] & 0x80: bs = b'\x00' + bs
    return tlv(0x02, bs)
def oid(hexs): return tlv(0x06, bytes.fromhex(hexs))
def name(cn, o, c):
    def rdn(oid_hex, val, tag=0x0c):
        return tlv(0x31, tlv(0x30, oid(oid_hex) + tlv(tag, val.encode())))
    return tlv(0x30, rdn('550406', c, 0x13) + rdn('55040a', o) + rdn('550403', cn))
alg_ecdsa_sha256 = tlv(0x30, oid('2a8648ce3d040302'))
alg_ec_pub = tlv(0x30, oid('2a8648ce3d0201') + oid('2a8648ce3d030107'))
spki = tlv(0x30, alg_ec_pub + tlv(0x03, b'\x00' + pub))
validity = tlv(0x30, tlv(0x17, b'260101000000Z') + tlv(0x18, b'20560101000000Z'))
subject = name('Banco de Questoes', 'Madson', 'BR')
tbs = tlv(0x30,
    tlv(0xa0, der_int(2)) + der_int(1) + alg_ecdsa_sha256 + subject +
    validity + subject + spki)
# ECDSA determinístico (RFC 6979) sobre SHA-256 do TBS
h1 = hashlib.sha256(tbs).digest()
z = int.from_bytes(h1, 'big')
bx = d.to_bytes(32, 'big') + (z % n).to_bytes(32, 'big')
v = b'\x01' * 32; k_mac = b'\x00' * 32
k_mac = hmac_mod.new(k_mac, v + b'\x00' + bx, hashlib.sha256).digest()
v = hmac_mod.new(k_mac, v, hashlib.sha256).digest()
k_mac = hmac_mod.new(k_mac, v + b'\x01' + bx, hashlib.sha256).digest()
v = hmac_mod.new(k_mac, v, hashlib.sha256).digest()
while True:
    v = hmac_mod.new(k_mac, v, hashlib.sha256).digest()
    kk = int.from_bytes(v, 'big')
    if 1 <= kk < n:
        rx, _ = mul(kk, (Gx, Gy))
        r = rx % n
        if r:
            s_sig = pow(kk, -1, n) * (z + r * d) % n
            if s_sig: break
    k_mac = hmac_mod.new(k_mac, v + b'\x00', hashlib.sha256).digest()
    v = hmac_mod.new(k_mac, v, hashlib.sha256).digest()
sig = tlv(0x30, der_int(r) + der_int(s_sig))
cert_der = tlv(0x30, tbs + alg_ecdsa_sha256 + tlv(0x03, b'\x00' + sig))
cert_pem_text = '-----BEGIN CERTIFICATE-----\n' + '\n'.join(
    base64.b64encode(cert_der).decode()[i:i+64] for i in range(0, len(base64.b64encode(cert_der)), 64)) + '\n-----END CERTIFICATE-----\n'

tmp = os.environ.get('RUNNER_TEMP', '/tmp')
os.makedirs(tmp, exist_ok=True)
key_pem = os.path.join(tmp, 'banco-key.pem')
cert_pem = os.path.join(tmp, 'banco-cert.pem')
p12 = os.path.join(tmp, 'banco-release.p12')
open(key_pem, 'w').write(pem)
open(cert_pem, 'w').write(cert_pem_text)
subprocess.run(['openssl', 'pkcs12', '-export', '-inkey', key_pem, '-in', cert_pem,
                '-name', os.environ.get('KEY_ALIAS', 'banco'), '-out', p12,
                '-passout', 'pass:' + os.environ['KEYSTORE_PASSWORD']], check=True)
print('keystore gerada:', p12)
