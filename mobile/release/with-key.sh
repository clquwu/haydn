#!/bin/sh
# Signs with a key file, or with a YubiKey that holds the key. The same file as in haydn-nodes.
#   ./with-key.sh sign KEY < text > signature
#   ./with-key.sh public KEY > public.pem
# KEY is a file from make-key.sh, or `yubikey` after key-to-yubikey.sh. A YubiKey asks for its PIN and a touch
# each time. It needs Yubico's `yubico-piv-tool`.
set -eu
umask 077
key=${2:?usage: with-key.sh sign|public KEY}
slot=9c
case $1:$key in
public:yubikey) yubico-piv-tool -a read-certificate -s $slot | openssl x509 -pubkey -noout ;;
public:*) openssl pkey -in "$key" -pubout ;;
sign:yubikey)
  work=$(mktemp -d)
  trap 'rm -rf "$work"' EXIT
  cat > "$work/text"
  echo "Enter the PIN of the YubiKey, then touch it when it blinks." >&2
  yubico-piv-tool -a verify-pin --sign -s $slot -A ECCP256 -H SHA256 -i "$work/text" -o "$work/signature" >&2
  # Wrong output would only be noticed on somebody's phone.
  "$0" public yubikey > "$work/public"
  openssl dgst -sha256 -verify "$work/public" -signature "$work/signature" "$work/text" > /dev/null || { echo "The YubiKey didn't sign this" >&2; exit 1; }
  cat "$work/signature"
  ;;
sign:*) openssl dgst -sha256 -sign "$key" ;;
*) sed -n '2,6p' "$0" >&2; exit 1 ;;
esac
