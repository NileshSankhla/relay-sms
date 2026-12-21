#!/usr/bin/env python3
"""Offline public test fixtures only. No phone, network, file-input payload or real keys."""
import argparse
import ctypes as c
import ctypes.util
import hashlib
import json
import os
from pathlib import Path
import struct

ROOT = Path(__file__).resolve().parents[2]
FIXTURE = ROOT / "protocol" / "vectors" / "wire-v2.json"
SPEC = ROOT / "protocol" / "PROTOCOL.md"
START = "<!-- BEGIN GENERATED VECTORS -->"
END = "<!-- END GENERATED VECTORS -->"
lib = c.CDLL(os.environ.get("SODIUM_LIBRARY") or ctypes.util.find_library("sodium") or "libsodium.so")
if lib.sodium_init() < 0 or not __debug__:
    raise RuntimeError("Use initialized libsodium and Python without -O")

def bind(name, *types):
    fn = getattr(lib, name)
    fn.argtypes = types
    fn.restype = c.c_int
    return fn

ptr, length, size = c.c_void_p, c.c_ulonglong, c.c_size_t
sign_keys = bind("crypto_sign_seed_keypair", ptr, ptr, ptr)
box_keys = bind("crypto_box_seed_keypair", ptr, ptr, ptr)
sign = bind("crypto_sign_detached", ptr, ptr, ptr, length, ptr)
verify = bind("crypto_sign_verify_detached", ptr, ptr, length, ptr)
seal = bind("crypto_box_seal", ptr, ptr, length, ptr)
unseal = bind("crypto_box_seal_open", ptr, ptr, length, ptr, ptr)
generic_hash = bind("crypto_generichash", ptr, size, ptr, length, ptr, size)
buf = c.create_string_buffer

def peer(index):
    # Disjoint, publicly specified fixture seeds. Never use on a device.
    signing, signing_private = buf(32), buf(64)
    box, box_private = buf(32), buf(32)
    offset = index * 64
    assert sign_keys(signing, signing_private, bytes(range(offset, offset+32))) == 0
    assert box_keys(box, box_private, bytes(range(offset+32, offset+64))) == 0
    material = b"relaysms/v2/fp\0" + signing.raw + box.raw
    digest = hashlib.blake2b(material, digest_size=32).digest()
    check = buf(32)
    assert generic_hash(check, 32, material, len(material), None, 0) == 0 and check.raw == digest
    return signing.raw, signing_private.raw, box.raw, box_private.raw, digest[:16]

MSG = struct.Struct(">BB16s16s16s16sQQ16sBH")
WINDOW = struct.Struct(">BB16s16s16sQQQ")
ACK = struct.Struct(">BB16sQ16s16sQQ")
T = 1700000000000
NOW = T + 300000
MAX_TIME = 2**53
MAX_SPAN = 900000
LIMITS = {"msg": 8474, "window": 187, "ack": 187}

def ident(i):
    return bytes(range(16*i, 16*i+16))

A, R, MESSAGE, GRANT, EXTEND, CLOSE, NONCE, B, B_GRANT, B_MESSAGE, UNKNOWN = map(ident, range(11))
# Synthetic receiver ledger. Each vector starts from a separate snapshot.
LEDGER = {
    GRANT: (A, R, 1, T, T+300000, T+270000),
    B_GRANT: (B, R, 1, T, T+300000, None),
}

def domain_bytes(name):
    return ("relaysms/v2/" + name).encode("ascii") + bytes(1)

def truncated(text, limit):
    raw = text.encode("utf-8")
    if len(raw) <= limit:
        return raw, False
    return raw[:limit].decode("utf-8", errors="ignore").encode("utf-8"), True

def message(fp, sender=A, grant=GRANT, message_id=MESSAGE, created=T+1000,
            lifetime=600000, flags=0, address="DEMO", body="Fixture ✓"):
    address, a_cut = truncated(address, 64)
    body, b_cut = truncated(body, 8192)
    flags |= (2 if a_cut else 0) | (1 if b_cut else 0)
    return (MSG.pack(2, 1, sender, R, message_id, grant, created, created+lifetime, fp, flags, len(address))
            + address + struct.pack(">I", len(body)) + body)

def window(kind, gid, seq, issued, expires):
    return WINDOW.pack(2, kind, gid, R, A, seq, issued, expires)

def check_message(p, own_fp, ledger=LEDGER):
    if len(p) < 105:
        return "length"
    v, typ, sender, target, _, gid, created, expires, fp, flags, address_len = MSG.unpack_from(p)
    if (v, typ) != (2, 1):
        return "family"
    if (target, fp) != (R, own_fp):
        return "recipient"
    if flags & ~3:
        return "flags"
    if max(created, expires) >= MAX_TIME:
        return "time"
    if not 0 < expires-created <= MAX_SPAN:
        return "lifetime"
    if created > NOW+120000 or NOW > expires+120000:
        return "freshness"
    address_end = MSG.size + address_len
    if address_len > 64 or address_end+4 > len(p):
        return "address_length"
    body_len, = struct.unpack_from(">I", p, address_end)
    if body_len > 8192:
        return "body_length"
    if address_end+4+body_len != len(p):
        return "length"
    try:
        p[MSG.size:address_end].decode("utf-8")
        p[address_end+4:].decode("utf-8")
    except UnicodeDecodeError:
        return "utf8"
    grant = ledger.get(gid)
    if grant is None:
        return "grant"
    if grant[:2] != (sender,target):
        return "grant_pair"
    _, _, _, issued, deadline, closed = grant
    end = deadline if closed is None else min(deadline, closed)
    return "accept" if issued <= created <= end else "consent"

def fixture_result(kind, p, signature, keys, ledger):
    # Verification oracle for these fixed fixtures, not a device or mailbox.
    key_offset = {"msg": 2, "window": 18, "ack": 26}[kind]
    key = keys.get(p[key_offset:key_offset+16])
    if key is None:
        return "pin"
    signed = domain_bytes(kind) + p
    if verify(signature, signed, len(signed), key[0]) != 0:
        return "signature"
    if kind == "msg":
        return check_message(p, keys[R][4], ledger)
    if len(p) != 74 or p[0] != 2:
        return "length_or_version"
    if kind == "window":
        _, typ, _, receiver, sender, seq, issued, expires = WINDOW.unpack(p)
        if (receiver,sender) != (R,A) or seq == 0:
            return "pair_or_seq"
        if max(issued,expires) >= MAX_TIME:
            return "time"
        if typ == 2:
            return "accept" if expires == issued else "close_expiry"
        if typ != 1:
            return "family"
        # Snapshot observes each grant at its own issue time, before its expiry.
        return "accept" if 0 < expires-issued <= MAX_SPAN else "grant_span"
    _, typ, gid, seq, sender, receiver, accepted, until = ACK.unpack(p)
    if typ != 3 or max(accepted,until) >= MAX_TIME:
        return "family_or_time"
    return "accept" if (gid,seq,sender,receiver)==(GRANT,1,A,R) and T <= accepted <= until <= T+300000 else "ack"

def fits_blob(kind, byte_count):
    return kind in LIMITS and 0 < byte_count <= min(16384, LIMITS[kind])

def check_edges(fp):
    for timestamp, expected in [(T-1,"consent"),(T,"accept"),(T+270000,"accept"),(T+270001,"consent")]:
        assert check_message(message(fp,created=timestamp),fp) == expected
    assert check_message(message(fp,created=T+300001,sender=B,grant=B_GRANT),fp) == "consent"
    assert check_message(message(fp,grant=B_GRANT),fp) == "grant_pair"
    assert check_message(message(fp,lifetime=0),fp) == "lifetime"
    assert check_message(message(fp,created=MAX_TIME-1,lifetime=1),fp) == "time"
    assert check_message(message(fp)[:-1]+bytes([255]),fp) == "utf8"
    clipped = message(fp,address="a"*63+"✓",body="b"*8191+"✓")
    assert MSG.unpack_from(clipped)[-2:] == (3,63)
    assert struct.unpack_from(">I", clipped, MSG.size+63)[0] == 8191
    assert check_message(message(fp,address="a"*63+"✓",body="valid"),fp) == "accept"
    oversize_address = message(fp)[:99] + struct.pack(">H",65) + b"A"*65 + struct.pack(">I",0)
    assert check_message(oversize_address,fp) == "address_length"
    assert check_message(message(fp,address="x",body="")[:-4]+struct.pack(">I",8193)+b"a"*8193,fp) == "body_length"
    assert fits_blob("msg", 8474) and not fits_blob("msg", 8475)
    assert not fits_blob("control", 187)
    for kind in ("window", "ack"):
        assert fits_blob(kind, 187) and not fits_blob(kind, 188)


def wire_result(kind, blob, keys, target, ledger):
    if not fits_blob(kind, len(blob)):
        return "size"
    if blob[:1] != b"\x02" or len(blob) < 1 + 48 + 64:
        return "framing"
    cipher = blob[1:]
    plain = buf(len(cipher) - 48)
    if unseal(plain, cipher, len(cipher), keys[target][2], keys[target][3]) != 0:
        return "seal"
    return fixture_result(kind, plain.raw[:-64], plain.raw[-64:], keys, ledger)


def generate(golden=None):
    keys = {A: peer(0), R: peer(1), B: peer(2)}
    fp = keys[R][4]
    check_edges(fp)
    p = message(fp)
    good = [
        ("msg", "msg", p, A, R),
        ("msg_b", "msg", message(fp,sender=B,grant=B_GRANT,message_id=B_MESSAGE), B, R),
        ("open", "window", window(1,GRANT,1,T,T+300000), R, A),
        ("extend", "window", window(1,EXTEND,2,T+240000,T+540000), R, A),
        ("close", "window", window(2,CLOSE,3,T+270000,T+270000), R, A),
        ("ack", "ack", ACK.pack(2,3,GRANT,1,A,R,T+250,T+300000), A, R),
        ("default_5m_message", "msg", message(fp, lifetime=300000, message_id=ident(11)), A, R),
        ("truncated_utf8_message", "msg", message(fp, message_id=ident(12), address="a"*63+"✓", body="b"*8191+"✓"), A, R),
    ]
    bad = [
        ("a_signed_by_b","msg",p,B,R,"msg","signature"),
        ("unsupported_flag","msg",message(fp,flags=4),A,R,"msg","flags"),
        ("lifetime_over_15_min","msg",message(fp,lifetime=MAX_SPAN+1),A,R,"msg","lifetime"),
        ("trailing_byte","msg",p+bytes(1),A,R,"msg","length"),
        ("wrong_domain","msg",p,A,R,"window","signature"),
        ("unequal_close_times","window",window(2,CLOSE,3,T+270000,T+270001),R,A,"window","close_expiry"),
        ("unknown_grant","msg",message(fp,grant=UNKNOWN),A,R,"msg","grant"),
    ]
    maximum = message(fp, address="a"*64, body="b"*8192)
    good.append(("maximum_message", "msg", maximum, A, R))
    bad.append(("oversize_by_one", "msg", maximum + bytes(1), A, R, "msg", "size"))
    # Every case starts with the documented ledger and an empty seen-ID set.
    closed_at = LEDGER[GRANT][5]
    expires_at = LEDGER[B_GRANT][4]
    edges = [
        ("at_close", A, GRANT, closed_at, "accept", "created_at equals closed_at"),
        ("after_close", A, GRANT, closed_at+1, "consent", "created_at is 1 ms after closed_at"),
        ("before_issue", A, GRANT, T-1, "consent", "created_at is 1 ms before issued_at"),
        ("at_expiry", B, B_GRANT, expires_at, "accept", "created_at equals unclosed expires_at"),
        ("after_expiry", B, B_GRANT, expires_at+1, "consent", "created_at is 1 ms after unclosed expires_at"),
        ("other_senders_grant", A, B_GRANT, T+1, "grant_pair", "grant belongs to B but A signed"),
        ("dropped_grant", A, GRANT, T+1, "grant", "the right-pair ledger entry was dropped"),
    ]
    causes = {}
    for label, sender, gid, created, expected, cause in edges:
        payload = message(fp, sender=sender, grant=gid, created=created)
        case = (label, "msg", payload, sender, R)
        if expected == "accept":
            good.append(case)
        else:
            bad.append((*case, "msg", expected))
        causes[label] = cause
    output = {"peers": {}, "pair_nonce_hex": NONCE.hex(), "pair_nonce_sha256_hex": hashlib.sha256(NONCE).hexdigest(),
              "receiver_grants": [], "objects": {}, "must_reject": {}}
    for label, ident_ in [("A",A),("R",R),("B",B)]:
        k = keys[ident_]
        output["peers"][label] = {"id_hex":ident_.hex(),"sign_pk_hex":k[0].hex(),"box_pk_hex":k[2].hex(),"fp_hex":k[4].hex()}
    for gid, (sender,receiver,seq,issued,expires,closed) in LEDGER.items():
        output["receiver_grants"].append({"id":gid.hex(),"sender":sender.hex(),"receiver":receiver.hex(),
            "seq":seq,"issued_at_ms":issued,"expires_at_ms":expires,"closed_at_ms":closed})
    cases = [(label,kind,data,sender,target,kind,"accept") for label,kind,data,sender,target in good] + bad
    for label,kind,data,signer,target,domain,expected in cases:
        group = "objects" if expected=="accept" else "must_reject"
        prefix = domain_bytes(domain)
        signed = prefix + data
        signature = buf(64)
        assert sign(signature,None,signed,len(signed),keys[signer][1]) == 0
        assert verify(signature,signed,len(signed),keys[signer][0]) == 0
        assert verify(signature,signed+b"!",len(signed)+1,keys[signer][0]) != 0
        assert verify(signature,signed,len(signed),keys[target][0]) != 0
        inner = data + signature.raw
        if golden is None or label not in golden.get(group, {}):
            encrypted = buf(len(inner)+48)
            assert seal(encrypted,inner,len(inner),keys[target][2]) == 0
            cipher = encrypted.raw
        else:
            blob = bytes.fromhex(golden[group][label]["mailbox_blob_hex"])
            assert blob[:1] == bytes([2])
            cipher = blob[1:]
        blob = bytes([2]) + cipher
        assert len(cipher) == len(inner)+48
        plain = buf(len(inner))
        assert unseal(plain,cipher,len(cipher),keys[target][2],keys[target][3]) == 0 and plain.raw == inner
        ledger = LEDGER.copy()
        if label == "dropped_grant":
            assert wire_result(kind, blob, keys, target, ledger) == "accept"
            del ledger[GRANT]
        if label == "oversize_by_one":
            assert len(blob) == 8475
            # No keys or ledger available: the outer-size decision must suffice.
            assert wire_result(kind, blob, {}, None, {}) == "size"
        if label == "maximum_message":
            assert len(blob) == 8474
        assert wire_result(kind, blob, keys, target, ledger) == expected, label
        assert unseal(plain,cipher,len(cipher),keys[signer][2],keys[signer][3]) != 0
        tampered = cipher[:-1] + bytes([cipher[-1]^1])
        assert unseal(plain,tampered,len(tampered),keys[target][2],keys[target][3]) != 0
        output[group][label] = {"kind":kind, "expect":expected,"domain_hex":prefix.hex(),"payload_hex":data.hex(),
            "sig_hex":signature.raw.hex(),"sealed_hex":cipher.hex(),"mailbox_blob_hex":blob.hex()}
        if label in causes:
            output[group][label]["cause"] = causes[label]
        if label == "dropped_grant":
            output[group][label]["drop_before_verification"] = GRANT.hex()
    output["list_control_example"] = {"control": [
        {"id": ident(13 + idx).hex(), "type": action, "peer": A.hex(), "issued_at_ms": NOW}
        for idx, action in enumerate(("close", "peer_revoked"))
    ]}
    return output

def rendered(data):
    lines = []
    for name,fields in data["peers"].items():
        lines += [f"{name}.{k} = {v}" for k,v in fields.items()]
    lines += [f"{k} = {data[k]}" for k in ("pair_nonce_hex","pair_nonce_sha256_hex")]
    for group in ("objects","must_reject"):
        for name,fields in data[group].items():
            lines += [""] + [f"{group}.{name}.{k} = {v}" for k,v in fields.items()]
    return "\n\n```text\n" + "\n".join(lines) + "\n```\n\n"

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--generate",action="store_true",help="replace randomized synthetic seals")
    args = parser.parse_args()
    golden = json.loads(FIXTURE.read_text()) if FIXTURE.exists() else None
    data = generate(golden if args.generate or not args.generate else None)
    if args.generate and os.environ.get("RESEAL_ALL") == "1":
        data = generate(None)
    before,remainder = SPEC.read_text().split(START)
    current,after = remainder.split(END)
    if args.generate:
        FIXTURE.write_text(json.dumps(data,indent=2)+"\n")
        SPEC.write_text(before+START+rendered(data)+END+after)
    else:
        assert data == golden and current == rendered(data), "JSON or Markdown fixture drift"
    print(f"PASS: {len(data['objects'])} accepted, {len(data['must_reject'])} rejected with expected causes")

if __name__ == "__main__":
    main()
