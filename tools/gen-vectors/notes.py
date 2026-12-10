"""Conformance cases 26-28: notes (crypto-format.md "Notes").

Kept apart from generate.py so the cases can be appended to the committed manifest
without re-running the whole generator, whose streaming and RSA fixtures use random
salts and padding and would be rewritten (crypto-format.md "Conformance vectors": add new
cases to the manifest rather than regenerating). Needs only `cryptography`.

    python3 tools/gen-vectors/notes.py          # append (or replace) cases 26-28

generate.py calls `add_note_cases` too, so a full regeneration keeps them.
"""
from __future__ import annotations

import hashlib
import json
import struct
import sys
import unicodedata
from pathlib import Path

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

OUT_DIR = Path(__file__).resolve().parents[2] / "testdata" / "vectors"
PHOTO_ID = "01K5A2Q8ZCV1D9KXM3BQNR7T2F"
NOTE_BLOCK = 32
TAG = 16

# Multi-byte on purpose: é and É are two bytes, the em dash three, the emoji four. 52
# code points, 59 UTF-8 bytes, so the padding (5 bytes) crosses no block boundary.
NOTE_TEXT = "Cousins' wedding — église Saint-Étienne, June 1998 🎉"


def derive_bytes(label: str, length: int) -> bytes:
    out = bytearray()
    counter = 0
    while len(out) < length:
        out += hashlib.sha256(label.encode("utf-8") + struct.pack(">I", counter)).digest()
        counter += 1
    return bytes(out[:length])


def pad_note(text: str) -> bytes:
    """UTF-8 of the NFC text, then 0x80, then zeros to a multiple of 32 bytes."""
    raw = unicodedata.normalize("NFC", text).encode("utf-8")
    padded = raw + b"\x80"
    padded += b"\x00" * (-len(padded) % NOTE_BLOCK)
    return padded


def unpad_note(padded: bytes) -> str:
    end = len(padded)
    while end > 0 and padded[end - 1] == 0:
        end -= 1
    if end == 0 or padded[end - 1] != 0x80:
        raise ValueError("no 0x80 padding marker")
    return padded[: end - 1].decode("utf-8")


def add_note_cases(write, add) -> None:
    """`write(name, bytes)` stores a fixture, `add(entry)` a manifest entry."""
    dek = derive_bytes("dek:note", 32)
    aad = f"archivist:1:{PHOTO_ID}:n"

    iv26 = derive_bytes("iv:26-note", 12)
    padded = pad_note(NOTE_TEXT)
    assert len(padded) % NOTE_BLOCK == 0
    ct26 = AESGCM(dek).encrypt(iv26, padded, aad.encode())
    assert len(ct26) == len(padded) + TAG
    assert unpad_note(AESGCM(dek).decrypt(iv26, ct26, aad.encode())) == NOTE_TEXT
    write("26-note.cipher", ct26)
    add({
        "case": 26,
        "id": "26-note",
        "mode": "note",
        "dek": dek.hex(),
        "iv": iv26.hex(),
        "aad": aad,
        "paddedHex": padded.hex(),
        "text": NOTE_TEXT,
        "files": {"cipher": "26-note.cipher"},
        "expect": "decrypt",
        "note": "decrypt to paddedHex exactly, then unpad to text",
    })

    # 27: case 26's ciphertext presented as the EXIF blob.
    as_exif = f"archivist:1:{PHOTO_ID}:x"
    try:
        AESGCM(dek).decrypt(iv26, ct26, as_exif.encode())
        raise AssertionError("case 27 was expected to fail to decrypt")
    except AssertionError:
        raise
    except Exception:
        pass
    write("27-note-as-exif.cipher", ct26)
    add({
        "case": 27,
        "id": "27-note-as-exif",
        "mode": "note",
        "dek": dek.hex(),
        "iv": iv26.hex(),
        "aad": as_exif,
        "files": {"cipher": "27-note-as-exif.cipher"},
        "expect": "fail",
        "note": "cipher is case 26's, unmodified; aad names it as the EXIF blob",
    })

    # 28: authentic ciphertext whose plaintext has no padding marker. Decryption
    # succeeds; unpadding must reject it rather than return a truncated note.
    iv28 = derive_bytes("iv:28-note-unpadded", 12)
    unpadded = (b"no marker here" + b"\x00" * 18)
    assert len(unpadded) == NOTE_BLOCK
    try:
        unpad_note(unpadded)
        raise AssertionError("case 28's plaintext was expected to fail unpadding")
    except ValueError:
        pass
    ct28 = AESGCM(dek).encrypt(iv28, unpadded, aad.encode())
    write("28-note-no-padding-marker.cipher", ct28)
    add({
        "case": 28,
        "id": "28-note-no-padding-marker",
        "mode": "note",
        "dek": dek.hex(),
        "iv": iv28.hex(),
        "aad": aad,
        "files": {"cipher": "28-note-no-padding-marker.cipher"},
        "expect": "fail",
        "note": "authenticates; unpadding must reject (no 0x80 before the trailing zeros)",
    })


def main() -> None:
    manifest_path = OUT_DIR / "manifest.json"
    manifest = json.loads(manifest_path.read_text())
    cases = [c for c in manifest["cases"] if c.get("case") not in (26, 27, 28)]

    def write(name: str, data: bytes) -> None:
        (OUT_DIR / name).write_bytes(data)

    add_note_cases(write, cases.append)
    manifest["cases"] = cases
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"manifest now holds {len(cases)} cases")


if __name__ == "__main__":
    sys.exit(main())
