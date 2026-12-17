"""Build the compact offline Model2Vec (Potion-base-4M) int8 weights for the Rust core."""

import hashlib
import json
import shutil
import struct
import tempfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CACHE = ROOT / ".memory-cache"
OUTPUT = ROOT / "app/memory/assets/potion"
MODEL = "https://huggingface.co/minishlab/potion-base-4M/resolve/9b3cff412d30be9ae8603fe10224c224f3401869/"


def fetch(url: str, digest: str) -> bytes:
    path = CACHE / url.split("/")[-1]
    if not path.exists() or hashlib.sha256(path.read_bytes()).hexdigest() != digest:
        with urllib.request.urlopen(url, timeout=90) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(f"Checksum mismatch for {path.name}")
        path.write_bytes(data)
    return path.read_bytes()


def build_potion(target: Path) -> None:
    target.mkdir(parents=True, exist_ok=True)
    vocab = fetch(
        MODEL + "vocab.txt",
        "1394523a67ddd404a825428018c0582a6998bcfa044ecbcbf1f4d71adb94c61c",
    )
    data = fetch(
        MODEL + "model.safetensors",
        "8a7140edd17ffab30ddcff1135eda127df57abfae856203dbd7b3d061295c31a",
    )
    start = 8 + int.from_bytes(data[:8], "little")
    shape = json.loads(data[8:start])["embeddings"]["shape"]
    if shape != [len(vocab.splitlines()), 128]:
        raise ValueError("Unexpected embedding shape")
    (target / "vocab.txt").write_bytes(vocab)
    # Per-row int8 quantization preserves relative word weighting at ~4.1 MB.
    with (target / "weights.bin").open("wb") as output:
        for row in struct.iter_unpack("<128f", memoryview(data)[start:]):
            scale = max(map(abs, row)) / 127 or 1.0
            output.write(struct.pack("<f128b", scale, *(round(v / scale) for v in row)))


if __name__ == "__main__":
    CACHE.mkdir(exist_ok=True)
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=CACHE) as staging:
        dest = Path(staging) / "potion"
        build_potion(dest)
        if OUTPUT.exists():
            shutil.rmtree(OUTPUT)
        dest.rename(OUTPUT)
    print(f"Prepared Potion weights at {OUTPUT}")
