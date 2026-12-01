import { cp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { dirname, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { marked } from "marked";

const websiteDir = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(websiteDir, "..");
const outputDir = resolve(repoRoot, "_site");
const basePath = (process.env.SITE_BASE_PATH ?? "/Hikaru").replace(/\/$/, "");
const assetBase = basePath ? `${basePath}/` : "/";
const publicOrigin = (process.env.SITE_URL ?? "https://sa-san49.github.io").replace(/\/$/, "");
const canonicalRoot = `${publicOrigin}${basePath}`;

await rm(outputDir, { recursive: true, force: true });
await mkdir(resolve(outputDir, "assets"), { recursive: true });
await mkdir(resolve(outputDir, "privacy-policy"), { recursive: true });
await mkdir(resolve(outputDir, "privacy"), { recursive: true });
await mkdir(resolve(outputDir, "terms"), { recursive: true });

const staticFiles = [
  "index.html",
  "assets/site.css",
  "assets/site.js",
  "assets/favicon.ico",
  "assets/favicon-48x48.png",
  "assets/favicon-96x96.png",
  "assets/favicon-192x192.png",
  "assets/apple-touch-icon.png",
];
for (const name of staticFiles) {
  await cp(resolve(websiteDir, name), resolve(outputDir, name), { recursive: true });
}
await cp(resolve(websiteDir, "assets/favicon.ico"), resolve(outputDir, "favicon.ico"));
await cp(resolve(repoRoot, ".github/assets/icon.png"), resolve(outputDir, "assets/hikaru-icon.png"));
await cp(resolve(websiteDir, "assets/gallery"), resolve(outputDir, "assets/gallery"), { recursive: true });

const manifest = {
  name: "Hikaru",
  short_name: "Hikaru",
  description: "Hikaru is an open-source, user-controlled personal anime and movie client for Android.",
  start_url: assetBase,
  scope: assetBase,
  display: "standalone",
  background_color: "#09080c",
  theme_color: "#09080c",
  icons: [
    { src: `${assetBase}assets/favicon-48x48.png`, sizes: "48x48", type: "image/png" },
    { src: `${assetBase}assets/favicon-96x96.png`, sizes: "96x96", type: "image/png" },
    { src: `${assetBase}assets/favicon-192x192.png`, sizes: "192x192", type: "image/png" },
    { src: `${assetBase}assets/hikaru-icon.png`, sizes: "432x432", type: "image/png" },
  ],
};
await writeFile(resolve(outputDir, "site.webmanifest"), JSON.stringify(manifest, null, 2));

const robotsTxt = [
  "User-agent: *",
  "Allow: /",
  `Sitemap: ${canonicalRoot}/sitemap.xml`,
  "",
].join("\n");
await writeFile(resolve(outputDir, "robots.txt"), robotsTxt);

const sitemapXml = `<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9">
  <url>
    <loc>${canonicalRoot}/</loc>
  </url>
  <url>
    <loc>${canonicalRoot}/privacy-policy/</loc>
  </url>
  <url>
    <loc>${canonicalRoot}/terms/</loc>
  </url>
</urlset>
`;
await writeFile(resolve(outputDir, "sitemap.xml"), sitemapXml);

const applyTokens = (html) => html
  .replaceAll("{{CANONICAL_HOME}}", `${canonicalRoot}/`)
  .replaceAll("{{CANONICAL_PRIVACY}}", `${canonicalRoot}/privacy-policy/`)
  .replaceAll("{{CANONICAL_TERMS}}", `${canonicalRoot}/terms/`)
  .replaceAll("{{SOCIAL_IMAGE}}", `${canonicalRoot}/assets/hikaru-icon.png`)
  .replaceAll("{{ASSET_BASE}}", assetBase);

const homepage = await readFile(resolve(websiteDir, "index.html"), "utf8");
await writeFile(resolve(outputDir, "index.html"), applyTokens(homepage));

async function renderMarkdownDoc(mdFileName, missingMessage) {
  try {
    const mdText = await readFile(resolve(repoRoot, mdFileName), "utf8");
    const parsed = marked.parse(mdText, { gfm: true, breaks: false });
    if (!parsed.trim()) throw new Error(`${mdFileName} is empty`);
    return { html: parsed, missing: false };
  } catch (error) {
    if (error.code && error.code !== "ENOENT") throw error;
    return {
      html: `<div class="policy-missing" role="status"><strong>Document source not found.</strong><p>${missingMessage}</p></div>`,
      missing: true,
    };
  }
}

const policyDoc = await renderMarkdownDoc(
  "policy.md",
  "The Privacy Policy page is generated directly from the repository-root <code>policy.md</code>.",
);
const privacyTemplate = await readFile(resolve(websiteDir, "privacy-policy.html"), "utf8");
await writeFile(
  resolve(outputDir, "privacy-policy/index.html"),
  applyTokens(privacyTemplate.replace("<!-- POLICY_CONTENT -->", policyDoc.html)),
);

const termsDoc = await renderMarkdownDoc(
  "terms.md",
  "The Terms of Service page is generated directly from the repository-root <code>terms.md</code>.",
);
const termsTemplate = await readFile(resolve(websiteDir, "terms.html"), "utf8");
await writeFile(
  resolve(outputDir, "terms/index.html"),
  applyTokens(termsTemplate.replace("<!-- TERMS_CONTENT -->", termsDoc.html)),
);

// Redirect legacy /privacy/ route cleanly to /privacy-policy/
const legacyRedirect = `<!doctype html>
<html lang="en">
  <head>
    <meta charset="utf-8">
    <meta name="robots" content="noindex,follow">
    <link rel="canonical" href="${canonicalRoot}/privacy-policy/">
    <meta http-equiv="refresh" content="0; url=../privacy-policy/">
    <title>Redirecting to Privacy Policy — Hikaru</title>
  </head>
  <body>
    <p>Redirecting to <a href="../privacy-policy/">Hikaru Privacy Policy</a>…</p>
  </body>
</html>
`;
await writeFile(resolve(outputDir, "privacy/index.html"), legacyRedirect);

console.log(
  `Built ${outputDir} (base: ${basePath || "/"}; policy: ${policyDoc.missing ? "missing" : "policy.md"}; terms: ${termsDoc.missing ? "missing" : "terms.md"})`,
);
