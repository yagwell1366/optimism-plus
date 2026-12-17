"""Check source candidates before the first commit and in CI. Standard library only."""

import hashlib
import posixpath
import re
import subprocess
import sys
from pathlib import Path, PurePosixPath
from urllib.parse import unquote, urlsplit

ROOT = Path(__file__).resolve().parents[1]
WRAPPER = "android/gradle/wrapper/gradle-wrapper.jar"
# Gradle publishes wrapper checksums at https://gradle.org/release-checksums/
WRAPPER_SHA256 = "cb0da6751c2b753a16ac168bb354870ebb1e162e9083f116729cec9c781156b8"
REQUIRED = {
    WRAPPER, "README.md", "LICENSE", "THIRD_PARTY.md", "CONTRIBUTING.md",
    "SECURITY.md", "CHANGELOG.md", "android/assistant-core/Cargo.lock",
    "android/native-audio/Cargo.lock", "android/prepare_memory.py",
    "android/prepare_voice.py", ".github/workflows/checks.yml",
}
PRIVATE = re.compile(
    r"(^|/)(target|build|\.gradle|\.idea|\.cxx|\.voice-cache|\.memory-cache|secrets)/"
    r"|^android/app/(memory|voice)/|^android/design/legacy/"
    r"|(^|/)(local\.properties|signing\.properties|keystore\.properties|google-services\.json|"
    r"\.env(?!\.example$)(\..*)?)$"
    r"|\.(apk|aab|apks|aar|so|dll|dylib|exe|pem|key|pfx|p12|jks|keystore|onnx|"
    r"bin|safetensors|db(-.*)?|sqlite.*|log|wav|pcm|m4a|hprof)$",
    re.I,
)
# A lightweight tripwire. Do not print matched credentials in CI logs.
SENSITIVE = re.compile(
    rb"-----BEGIN (?:[A-Z0-9 ]+ )?PRIVATE KEY-----|sk-(?:or-v1-|proj-)?[a-zA-Z0-9_-]{24,}"
    rb"|gh[pousr]_[a-zA-Z0-9]{32,}|github_pat_[a-zA-Z0-9_]{30,}"
    rb"|[A-Za-z]:[\\/]Users[\\/][^\\/\s]+[\\/]|/(?:Users|home)/[^/\s]+/"
)
LINK = re.compile(r'!?\[[^\]\n]*\]\(([^)\n]+)\)|<(?:img|a)\b[^>]*?\b(?:src|href)="([^"]+)"')


def candidates():
    if (ROOT / ".git").exists():
        paths = subprocess.check_output(
            ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
            cwd=ROOT,
        )
        return {p.decode("utf-8") for p in paths.split(b"\0") if p}
    # Also support validating an extracted source archive before building.
    return {p.relative_to(ROOT).as_posix() for p in ROOT.rglob("*")
            if p.is_file() and "__pycache__" not in p.parts}


def anchors(path):
    headings = re.findall(r"^#{1,6} +(.+)$", path.read_text("utf-8"), re.M)
    return {re.sub(r"[^\w -]", "", h.lower()).replace(" ", "-") for h in headings}


def main():
    files = candidates()
    errors = [f"Missing {name}" for name in sorted(REQUIRED - files)]
    folders = {str(parent) for f in files for parent in PurePosixPath(f).parents}
    links = 0
    for name in sorted(files):
        path = ROOT / name
        if path.is_symlink() or not path.is_file() or not path.resolve().is_relative_to(ROOT):
            errors.append(f"{name} is missing or is not a regular source file")
            continue
        if PRIVATE.search(name) or path.stat().st_size > 5 * 1024 * 1024:
            errors.append(f"Review private, generated or oversized file {name}")
            continue
        data = path.read_bytes()
        if name == WRAPPER:
            if hashlib.sha256(data).hexdigest() != WRAPPER_SHA256:
                errors.append("Gradle wrapper JAR checksum mismatch")
            continue
        if SENSITIVE.search(data):
            errors.append(f"Possible credential or private path in {name}")
        if not name.endswith(".md"):
            continue
        for match in LINK.finditer(data.decode("utf-8")):
            url = urlsplit(match[1] or match[2])
            if url.scheme or url.netloc:
                continue
            links += 1
            target = name
            if url.path:
                target = posixpath.normpath(posixpath.join(posixpath.dirname(name), unquote(url.path)))
            if target not in files and target not in folders:
                errors.append(f"{name} links to missing {target}")
            elif url.fragment and target.endswith(".md") and target in files:
                if unquote(url.fragment) not in anchors(ROOT / target):
                    errors.append(f"{name} links to missing heading in {target}")
    for error in errors:
        print(error, file=sys.stderr)
    print(f"Checked {len(files)} source files and {links} internal links. {len(errors)} issues.")
    return int(bool(errors))


if __name__ == "__main__":
    sys.exit(main())
