# LanRemote website

The public website is served from `public/` using Cloudflare Workers static assets. The Worker route covers only `remotelan.rupom.dev/*` and relies on the existing proxied wildcard DNS record. The page is separate from the viewer hosted on each computer.

Run `node check.mjs` with Node 24. Use `wrangler dev` in this directory to preview the site. To publish, select the Cloudflare account that owns rupom.dev using CLOUDFLARE_ACCOUNT_ID and run `wrangler deploy`.

All downloads go directly to versioned GitHub assets. GitHub controls authorization. No token, binary or proxy is deployed. When the repository becomes public the same links work without an account. At that point, remove the temporary access notice in public/app.js and index.html. For a new release, update the version, sizes and filenames in the page, download manifest and tests together.

The two example screenshots show a demo LAN. The mountain artwork is an original generated illustration. Fonts are self-hosted with their licenses in public/fonts.
