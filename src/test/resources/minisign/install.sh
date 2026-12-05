#!/bin/sh
# jeno 0.3.9 installer: download, verify, unpack, then run the bundled install.sh.
set -e

URL="https://github.com/dzb/jeno-cargo/releases/download/v0.3.9/jeno-0.3.9.tar.gz"
SHA="547afc808dc55f7b05d638e3472150e66e5cddb530bad3d2a176dcdea5d27127"
TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT

if command -v curl >/dev/null 2>&1; then
    curl -fsSL "$URL" -o "$TMP/pkg.tar.gz"
elif command -v wget >/dev/null 2>&1; then
    wget -q "$URL" -O "$TMP/pkg.tar.gz"
else
    echo "jeno: need curl or wget" >&2
    exit 1
fi

if command -v sha256sum >/dev/null 2>&1; then
    echo "$SHA  $TMP/pkg.tar.gz" | sha256sum -c - >/dev/null
elif command -v shasum >/dev/null 2>&1; then
    echo "$SHA  $TMP/pkg.tar.gz" | shasum -a 256 -c - >/dev/null
else
    echo "jeno: need sha256sum or shasum" >&2
    exit 1
fi

MINISIGN="$(command -v minisign || true)"
if [ -z "$MINISIGN" ]; then
    echo "jeno: this release is signed — install minisign to verify it" >&2
    exit 1
fi
if command -v curl >/dev/null 2>&1; then
    curl -fsSL "$URL.minisig" -o "$TMP/pkg.tar.minisig"
else
    wget -q "$URL.minisig" -O "$TMP/pkg.tar.minisig"
fi
"$MINISIGN" -V -q -P "RWQy4U2eFFSUVox2uuaOTOifXR2xXfRtcC8m35DwGG0KwEgJhtoc/ETP" -m "$TMP/pkg.tar.gz" -x "$TMP/pkg.tar.minisig"

tar -xzf "$TMP/pkg.tar.gz" -C "$TMP"
"$TMP/jeno-0.3.9/install.sh"
