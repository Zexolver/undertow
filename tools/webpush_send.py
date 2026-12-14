#!/usr/bin/env python3
"""Send an RFC 8291 (aes128gcm) encrypted WebPush message, for testing.
usage: webpush_send.py ENDPOINT P256DH AUTH "text" [urgency]"""
import base64, os, struct, sys, urllib.request
from cryptography.hazmat.primitives.asymmetric import ec
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

def b64d(s): return base64.urlsafe_b64decode(s + "=" * (-len(s) % 4))

def hkdf(salt, ikm, info, n):
    return HKDF(hashes.SHA256(), n, salt, info).derive(ikm)

def encrypt(ua_pub_b64, auth_b64, plaintext):
    ua_pub = b64d(ua_pub_b64); auth = b64d(auth_b64)
    as_key = ec.generate_private_key(ec.SECP256R1())
    as_pub = as_key.public_key().public_bytes(serialization.Encoding.X962, serialization.PublicFormat.UncompressedPoint)
    shared = as_key.exchange(ec.ECDH(), ec.EllipticCurvePublicKey.from_encoded_point(ec.SECP256R1(), ua_pub))
    ikm = hkdf(auth, shared, b"WebPush: info\x00" + ua_pub + as_pub, 32)
    salt = os.urandom(16)
    cek = hkdf(salt, ikm, b"Content-Encoding: aes128gcm\x00", 16)
    nonce = hkdf(salt, ikm, b"Content-Encoding: nonce\x00", 12)
    ct = AESGCM(cek).encrypt(nonce, plaintext + b"\x02", None)
    return salt + struct.pack(">IB", 4096, len(as_pub)) + as_pub + ct

endpoint, p256dh, auth, text = sys.argv[1:5]
headers = {"Content-Encoding": "aes128gcm", "TTL": "3600"}
if len(sys.argv) > 5: headers["Urgency"] = sys.argv[5]
req = urllib.request.Request(endpoint, data=encrypt(p256dh, auth, text.encode()), headers=headers, method="POST")
with urllib.request.urlopen(req) as r: print("POST", r.status)
