# LanRemote website

The public website is served from `public/` using Cloudflare Workers static assets. The Worker serves `lanremote.rupom.dev/*` using the existing proxied wildcard DNS record. The old `remotelan.rupom.dev/*` route permanently redirects to the matching path and query on the new domain. Run the Worker before static assets so old pages also redirect. The page is separate from the viewer hosted on each computer.

Run `node check.mjs` with Node 24. Use `wrangler dev` in this directory to preview the site. To publish, select the Cloudflare account that owns rupom.dev using CLOUDFLARE_ACCOUNT_ID and run `wrangler deploy`.

The Worker caches public release metadata at /api/release for five minutes. It checks the latest stable GitHub release for all required files. If the GitHub API fails it reads the published checksum manifest. If neither is available, visitors can open GitHub Releases directly. No release credentials are needed. Add new package naming patterns in public/downloads.js and update check.mjs when changing the release layout.

The two example screenshots show a demo LAN. The mountain artwork is an original generated illustration. Fonts are self-hosted with their licenses in public/fonts.
