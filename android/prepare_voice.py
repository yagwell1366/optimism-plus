"""Prepare pinned Android voice dependencies. Run before Gradle, using Python 3.11+."""

import hashlib
import os
import shutil
import tarfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent
CACHE = Path(os.getenv("VOICE_CACHE", ROOT / ".voice-cache"))
OUT = ROOT / "app/voice"
ASSETS = OUT / "assets"
KWS = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01"
PIPER = "vits-piper-en_US-lessac-low-int8"


def download(release, digest):
    path = CACHE / Path(release).name
    if not path.exists():
        url = "https://github.com/k2-fsa/sherpa-onnx/releases/download/" + release
        print("Downloading", path.name)
        urllib.request.urlretrieve(url, path.with_suffix(".partial"))
        path.with_suffix(".partial").replace(path)
    with path.open("rb") as src:
        if hashlib.file_digest(src, "sha256").hexdigest() != digest.lower():
            raise ValueError(f"Checksum mismatch. Remove {path} and retry.")
    return path


def extract(tag, name, digest, folder, keep):
    path = download(f"{tag}/{name}.tar.bz2", digest)
    with tarfile.open(path, "r|bz2") as archive:
        for item in archive:
            rel = item.name.removeprefix(name + "/")
            target = ASSETS / folder / rel
            if not item.isfile() or not keep(rel):
                continue
            if not target.resolve().is_relative_to(ASSETS.resolve()):
                raise ValueError(item.name)
            target.parent.mkdir(parents=True, exist_ok=True)
            with archive.extractfile(item) as src, target.open("wb") as dst:
                shutil.copyfileobj(src, dst)


if __name__ == "__main__":
    CACHE.mkdir(exist_ok=True)
    ASSETS.mkdir(exist_ok=True, parents=True)
    runtime = download(
        "v1.12.20/sherpa-onnx-1.12.20.aar",
        "E3905B1258B577D8D374DB798618602CEAAFF5805CBF9B356AB25267CD98144D",
    )
    shutil.copyfile(runtime, OUT / "sherpa.aar")
    extract(
        "tts-models",
        PIPER,
        "AF63FBE60D8BDCFCCDEE61BA057304A11DFC077145DA383D4D351EC3C594D5E2",
        "piper",
        lambda name: True,
    )
    extract(
        "kws-models",
        KWS,
        "F170013B4716E41B62B9BFD809687C207CEF798EF9BC6534D524E17AF9B6561A",
        "wake",
        lambda n: (
            n == "tokens.txt"
            or (n.endswith(".int8.onnx") != n.startswith("decoder-") and n.endswith(".onnx"))
        ),
    )
