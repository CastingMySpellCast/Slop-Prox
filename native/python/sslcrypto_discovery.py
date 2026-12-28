# Replaces sslcrypto/openssl/discovery.py, which sslcrypto offers for this:
# Android has no libcrypto apps may load, the app ships OpenSSL under this name.
def discover():
    return "libcrypto_python.so"
