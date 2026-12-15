Run these commands from this directory to regenerate the offline browser module.

    npm ci
    npx --no-install esbuild entry.js --bundle --format=esm --minify --target=es2020 --outfile=../../web/trust-crypto.js

The LAN viewer runs on HTTP origins where Web Crypto signing may be unavailable. It uses bundled noble libraries for P-256 and SHA-256 and the browser random number generator for key generation. See THIRD_PARTY_LICENSES.md.
