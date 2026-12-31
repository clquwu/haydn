#!/usr/bin/env bash
# keys.sh FOLDER: made-up keys for the tests with https and with a signed list of servers, once. They protect nothing.
#   ca.pem, server.pem, server.key   the certificate that only the test build of `build-app.sh https` trusts
#   a, b, c (.key, .pub)             the three keys of the list, of which two have to sign
set -euo pipefail
mkdir -p "$1"; cd "$1"
[ ! -s server.pem ] || [ ! -s c.pub ] || exit 0
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -days 800 -subj "/CN=Haydn phone tests" -keyout ca.key -out ca.pem \
    -addext "basicConstraints=critical,CA:TRUE" -addext "keyUsage=critical,keyCertSign" 2>/dev/null
openssl req -newkey ec -pkeyopt ec_paramgen_curve:P-256 -nodes -subj "/CN=10.0.2.2" -keyout server.key -out server.csr 2>/dev/null
printf 'subjectAltName=IP:10.0.2.2,IP:127.0.0.1\nbasicConstraints=CA:FALSE\nextendedKeyUsage=serverAuth\n' >server.ext
openssl x509 -req -in server.csr -CA ca.pem -CAkey ca.key -CAcreateserial -days 800 -extfile server.ext -out server.pem 2>/dev/null
rm -f server.csr server.ext ca.srl ca.key
for name in a b c; do
    openssl ecparam -name prime256v1 -genkey -noout -out $name.key
    openssl pkey -in $name.key -pubout -outform DER | base64 | tr -d '\n' >$name.pub
done
