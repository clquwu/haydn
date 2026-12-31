# change-app.py MOBILE CA: changes a COPY of the app for the tests with https, see build-app.sh
import os, shutil, sys

mobile, ca = sys.argv[1:]
raw = os.path.join(mobile, 'androidApp/src/debug/res/raw')
os.makedirs(raw, exist_ok=True)
shutil.copy(ca, os.path.join(raw, 'haydn_test_ca.pem'))


def change(file, old, new):
    path = os.path.join(mobile, file)
    text = open(path).read()
    if text.count(old) != 1:
        sys.exit(f'{file} has changed. Look for this place and correct change-app.py: {old}')
    open(path, 'w').write(text.replace(old, new))


# The debug build trusts the made-up certificate.
change('androidApp/src/debug/res/xml/network_security_config.xml', '</network-security-config>',
       '    <debug-overrides><trust-anchors><certificates src="@raw/haydn_test_ca" /></trust-anchors></debug-overrides>\n</network-security-config>')
# This computer, as the emulators call it, counts as a usual server, with the usual time to connect.
shared = 'shared/src/{}/kotlin/chat/haydn/shared/{}'
change(shared.format('commonMain', 'OhttpRoutingPolicy.kt'), ' && host != "127.0.0.1" && host != "10.0.2.2"', ' && host != "127.0.0.1"')
change(shared.format('androidMain', 'HttpRelayClient.kt'), 'if (host == "127.0.0.1" || host == "10.0.2.2" || host == "localhost") 1_500',
       'if (host == "127.0.0.1" || host == "localhost") 1_500')
