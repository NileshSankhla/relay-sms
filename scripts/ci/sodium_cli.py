#!/usr/bin/env python3
"""Native libsodium CLI helper for the synthetic sender driver (`scripts/e2e/t2_synthetic_sender.mjs`).
Reuses the exact system libsodium library and Relay SMS v2 wire protocol formats from `scripts/ci/reference_vectors.py`.
No external dependencies beyond system libsodium and Python 3 stdlib.
"""
import argparse
import ctypes as c
import ctypes.util
import hashlib
import json
import os
import struct
import sys
import tempfile
import zipfile
from pathlib import Path


def _load_libsodium():
    explicit = os.environ.get("SODIUM_LIBRARY")
    if explicit:
        return c.CDLL(explicit)
    found = ctypes.util.find_library("sodium")
    if found:
        return c.CDLL(found)
    for so_name in ("libsodium.so", "libsodium.so.26", "libsodium.so.23"):
        try:
            return c.CDLL(so_name)
        except OSError:
            pass
    # Fallback matching docs/dependencies.md: extract pinned linux64/libsodium.so from Gradle cache.
    cached_so = Path(tempfile.gettempdir()) / "relaysms-lazysodium-5.2.0-linux64.so"
    if not cached_so.is_file():
        gradle_home = Path(os.environ.get("GRADLE_USER_HOME") or (Path.home() / ".gradle"))
        jars = list((gradle_home / "caches/modules-2/files-2.1/com.goterl/lazysodium-java/5.2.0").rglob("lazysodium-java-5.2.0.jar"))
        if not jars:
            raise RuntimeError("System libsodium.so missing and lazysodium-java-5.2.0.jar not in Gradle cache")
        with zipfile.ZipFile(jars[0], "r") as zf:
            cached_so.write_bytes(zf.read("linux64/libsodium.so"))
    return c.CDLL(str(cached_so))


lib = _load_libsodium()
if lib.sodium_init() < 0:
    raise RuntimeError("Failed to initialize libsodium")


def bind(name, *types):
    fn = getattr(lib, name)
    fn.argtypes = types
    fn.restype = c.c_int
    return fn


ptr, length, size = c.c_void_p, c.c_ulonglong, c.c_size_t
sign_keypair = bind("crypto_sign_keypair", ptr, ptr)
box_keypair = bind("crypto_box_keypair", ptr, ptr)
sign_detached = bind("crypto_sign_detached", ptr, ptr, ptr, length, ptr)
verify_detached = bind("crypto_sign_verify_detached", ptr, ptr, length, ptr)
box_seal = bind("crypto_box_seal", ptr, ptr, length, ptr)
box_seal_open = bind("crypto_box_seal_open", ptr, ptr, length, ptr, ptr)
generic_hash = bind("crypto_generichash", ptr, size, ptr, length, ptr, size)
buf = c.create_string_buffer

MSG_HEADER = struct.Struct(">BB16s16s16s16sQQ16sBH")
WINDOW_STRUCT = struct.Struct(">BB16s16s16sQQQ")
ACK_STRUCT = struct.Struct(">BB16sQ16s16sQQ")


def fp_bytes(sign_pk: bytes, box_pk: bytes) -> bytes:
    material = b"relaysms/v2/fp\0" + sign_pk + box_pk
    out = buf(32)
    if generic_hash(out, 32, material, len(material), None, 0) != 0:
        raise RuntimeError("crypto_generichash failed")
    return out.raw[:16]


def cmd_keygen(_args):
    sign_pk, sign_sk = buf(32), buf(64)
    box_pk, box_sk = buf(32), buf(32)
    if sign_keypair(sign_pk, sign_sk) != 0:
        raise RuntimeError("crypto_sign_keypair failed")
    if box_keypair(box_pk, box_sk) != 0:
        raise RuntimeError("crypto_box_keypair failed")
    fp = fp_bytes(sign_pk.raw, box_pk.raw)
    print(json.dumps({
        "sign_pk": sign_pk.raw.hex(),
        "sign_sk": sign_sk.raw.hex(),
        "box_pk": box_pk.raw.hex(),
        "box_sk": box_sk.raw.hex(),
        "fp": fp.hex(),
    }))


def cmd_fp(args):
    fp = fp_bytes(bytes.fromhex(args.sign_pk), bytes.fromhex(args.box_pk))
    print(json.dumps({"fp": fp.hex()}))


def cmd_open_window(args):
    blob = bytes.fromhex(args.blob_hex)
    if len(blob) != 187 or blob[0] != 2:
        raise ValueError(f"Invalid window blob length/version: {len(blob)}")
    sealed = blob[1:]
    box_pk = bytes.fromhex(args.receiver_box_pk)
    box_sk = bytes.fromhex(args.receiver_box_sk)
    plain = buf(len(sealed) - 48)
    if box_seal_open(plain, sealed, len(sealed), box_pk, box_sk) != 0:
        raise ValueError("crypto_box_seal_open failed")
    raw = plain.raw
    payload, sig = raw[:74], raw[74:]
    peer_sign_pk = bytes.fromhex(args.signer_sign_pk)
    signed = b"relaysms/v2/window\0" + payload
    if verify_detached(sig, signed, len(signed), peer_sign_pk) != 0:
        raise ValueError("Ed25519 signature verification failed on window")
    v, typ, gid, receiver_id, sender_id, seq, issued, expires = WINDOW_STRUCT.unpack(payload)
    print(json.dumps({
        "version": v,
        "type": typ,  # 1=open/extend, 2=close
        "grant_id": gid.hex(),
        "receiver": receiver_id.hex(),
        "sender": sender_id.hex(),
        "seq": seq,
        "issued_at_ms": issued,
        "expires_at_ms": expires,
    }))


def cmd_build_msg(args):
    sender_id = bytes.fromhex(args.sender_id)
    receiver_id = bytes.fromhex(args.receiver_id)
    msg_id = bytes.fromhex(args.msg_id)
    grant_id = bytes.fromhex(args.grant_id)
    receiver_fp = bytes.fromhex(args.receiver_fp)
    receiver_box_pk = bytes.fromhex(args.receiver_box_pk)
    sender_sign_sk = bytes.fromhex(args.sender_sign_sk)

    addr = args.address.encode("utf-8")[:64]
    body = args.body.encode("utf-8")[:8192]
    payload = (
        MSG_HEADER.pack(
            2, 1, sender_id, receiver_id, msg_id, grant_id,
            args.created_ms, args.expires_ms, receiver_fp, 0, len(addr)
        )
        + addr
        + struct.pack(">I", len(body))
        + body
    )
    signed = b"relaysms/v2/msg\0" + payload
    sig = buf(64)
    if sign_detached(sig, None, signed, len(signed), sender_sign_sk) != 0:
        raise RuntimeError("crypto_sign_detached failed")
    inner = payload + sig.raw
    sealed = buf(len(inner) + 48)
    if box_seal(sealed, inner, len(inner), receiver_box_pk) != 0:
        raise RuntimeError("crypto_box_seal failed")
    blob = bytes([2]) + sealed.raw
    print(json.dumps({"blob_hex": blob.hex(), "size": len(blob)}))


def cmd_build_ack(args):
    sender_id = bytes.fromhex(args.sender_id)
    receiver_id = bytes.fromhex(args.receiver_id)
    grant_id = bytes.fromhex(args.grant_id)
    receiver_box_pk = bytes.fromhex(args.receiver_box_pk)
    sender_sign_sk = bytes.fromhex(args.sender_sign_sk)

    payload = ACK_STRUCT.pack(2, 3, grant_id, args.seq, sender_id, receiver_id, args.created_ms, args.expires_ms)
    signed = b"relaysms/v2/ack\0" + payload
    sig = buf(64)
    if sign_detached(sig, None, signed, len(signed), sender_sign_sk) != 0:
        raise RuntimeError("crypto_sign_detached failed")
    inner = payload + sig.raw
    sealed = buf(len(inner) + 48)
    if box_seal(sealed, inner, len(inner), receiver_box_pk) != 0:
        raise RuntimeError("crypto_box_seal failed")
    blob = bytes([2]) + sealed.raw
    print(json.dumps({"blob_hex": blob.hex(), "size": len(blob)}))


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("keygen")
    fp_p = sub.add_parser("fp")
    fp_p.add_argument("sign_pk")
    fp_p.add_argument("box_pk")
    ow = sub.add_parser("open-window")
    ow.add_argument("--receiver-box-pk", required=True)
    ow.add_argument("--receiver-box-sk", required=True)
    ow.add_argument("--signer-sign-pk", required=True)
    ow.add_argument("--blob-hex", required=True)
    bm = sub.add_parser("build-msg")
    bm.add_argument("--sender-id", required=True)
    bm.add_argument("--receiver-id", required=True)
    bm.add_argument("--msg-id", required=True)
    bm.add_argument("--grant-id", required=True)
    bm.add_argument("--created-ms", type=int, required=True)
    bm.add_argument("--expires-ms", type=int, required=True)
    bm.add_argument("--receiver-fp", required=True)
    bm.add_argument("--receiver-box-pk", required=True)
    bm.add_argument("--sender-sign-sk", required=True)
    bm.add_argument("--address", required=True)
    bm.add_argument("--body", required=True)
    ba = sub.add_parser("build-ack")
    ba.add_argument("--sender-id", required=True)
    ba.add_argument("--receiver-id", required=True)
    ba.add_argument("--grant-id", required=True)
    ba.add_argument("--seq", type=int, required=True)
    ba.add_argument("--created-ms", type=int, required=True)
    ba.add_argument("--expires-ms", type=int, required=True)
    ba.add_argument("--receiver-box-pk", required=True)
    ba.add_argument("--sender-sign-sk", required=True)

    args = p.parse_args()
    {
        "keygen": cmd_keygen,
        "fp": cmd_fp,
        "open-window": cmd_open_window,
        "build-msg": cmd_build_msg,
        "build-ack": cmd_build_ack,
    }[args.cmd](args)


if __name__ == "__main__":
    main()
