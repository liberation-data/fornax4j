/**
 * The docs the site serves at /docs.zip and /fornax4j-docs.md: the latest Fornax4j release's own, taken from its GitHub
 * release when the site is built (scripts/docs-markdown.ts `site`), not built from main's pages. The release is the one
 * FORNAX_DOCS_TAG names, which scripts/docs-from-release.sh exports with the tag whose pages it put in place, so the
 * pages and the downloads are one release's; without it (a pull request's build, `npm run dev`), GitHub's latest
 * (`releases/latest`: published, not a draft or pre-release, as cliRelease in github.ts asks). The release gives
 * fornax4j-docs-<version>.zip, checked against the release's SHA256SUMS and its .sha256, and its index.json must name
 * that version. Its fornax4j-docs-<version>.md is taken the same way; a release that has none (0.4.2 and earlier) gets
 * one made from the zip's pages (fullTextOfZip). Asked once per build; a failure is an error, never quietly the
 * working tree's pages: only `npm run dev`, away from CI, may fall back to those, labelled unreleased (siteDocs).
 */
import { createHash } from 'node:crypto';
import { FORNAX_REPO, githubJson, type Asset } from './github.ts';
import { UNRELEASED, fullTextOfZip, isVersion } from './docs-markdown.ts';
import { summarizeZip } from './downloads.ts';

export class DocsReleaseError extends Error {}

/** The latest release's docs: its version and release page, and the two files, checked. */
export interface DocsRelease {
    version: string;
    url: string;
    zip: Buffer;
    markdown: Buffer;
    /** The release's own fornax4j-docs-<version>.md, or one made from its zip (a release from before the .md). */
    markdownFrom: 'asset' | 'zip';
}

/** The most a docs asset or checksum file may weigh: the zip is under 300 KB today. */
const MAX_ASSET = 50_000_000;

/** `sha256sum`'s lines (`<hash>  <name>`, or `<hash> *<name>`): each file's expected sha256, by name. */
export const checksumsOf = (text: string): Map<string, string> => {
    const sums = new Map<string, string>();
    for (const line of text.split(/\r?\n/)) {
        const m = /^([0-9a-fA-F]{64}) [ *](.+)$/.exec(line.trim());
        if (m) {
            sums.set(m[2], m[1].toLowerCase());
        }
    }
    return sums;
};

/** Where a release's assets are: what GitHub's API lists as each one's browser_download_url. */
const DOWNLOAD_FROM = `https://github.com/${FORNAX_REPO}/releases/download/`;
/** The hosts github.com redirects a release download to, over https. */
const DOWNLOAD_HOSTS = new Set(['github.com', 'objects.githubusercontent.com', 'release-assets.githubusercontent.com']);

/**
 * A release asset's bytes, which must be the size GitHub lists; given up after 60 s. Fetched only from the release's
 * own github.com URL, redirected only to GitHub's download hosts, over https, and with no token (GitHub's API alone gets
 * that, github.ts); never read past the listed size.
 */
const download = async (asset: Asset): Promise<Buffer> => {
    if (!(asset.size > 0 && asset.size <= MAX_ASSET)) {
        throw new DocsReleaseError(`${asset.name} is ${asset.size} bytes, not a docs file's size`);
    }
    if (typeof asset.browser_download_url !== 'string' || !asset.browser_download_url.startsWith(DOWNLOAD_FROM)) {
        throw new DocsReleaseError(`${asset.name}'s URL, ${asset.browser_download_url}, isn't a download from ${DOWNLOAD_FROM}`);
    }
    const response = await fetch(asset.browser_download_url, { signal: AbortSignal.timeout(60_000) });
    if (!response.ok) {
        throw new DocsReleaseError(`GitHub answered ${response.status} for ${asset.name}`);
    }
    const final = new URL(response.url);
    if (final.protocol !== 'https:' || !DOWNLOAD_HOSTS.has(final.hostname)) {
        await response.body?.cancel();
        throw new DocsReleaseError(`${asset.name} was redirected to ${final.origin}, not one of GitHub's download hosts over https`);
    }
    const chunks: Uint8Array[] = [];
    let length = 0;
    // Leaving the loop early cancels the rest of the body.
    for await (const chunk of response.body ?? []) {
        length += chunk.length;
        if (length > asset.size) {
            throw new DocsReleaseError(`${asset.name} came as more than the ${asset.size} bytes the release lists`);
        }
        chunks.push(chunk);
    }
    const data = Buffer.concat(chunks);
    if (data.length !== asset.size) {
        throw new DocsReleaseError(`${asset.name} came as ${data.length} bytes; the release lists ${asset.size}`);
    }
    return data;
};

const sha256 = (data: Buffer): string => createHash('sha256').update(data).digest('hex');

async function fetchDocsRelease(tag: string | undefined): Promise<DocsRelease> {
    if (tag !== undefined && !(tag.startsWith('v') && isVersion(tag.slice(1)))) {
        throw new DocsReleaseError(`FORNAX_DOCS_TAG is ${JSON.stringify(tag)}, not a release tag (v<version>)`);
    }
    const which = tag ? `${FORNAX_REPO}'s release ${tag}` : `GitHub's latest release of ${FORNAX_REPO}`;
    const release = await githubJson(`repos/${FORNAX_REPO}/releases/${tag ? `tags/${tag}` : 'latest'}`);
    const version = typeof release?.tag_name === 'string' ? release.tag_name.replace(/^v/, '') : '';
    if (!isVersion(version) || typeof release.html_url !== 'string' || (tag && release.tag_name !== tag)) {
        throw new DocsReleaseError(`${which} has no version tag or page${tag ? ' of its own' : ''}`);
    }
    const url: string = release.html_url;
    const assets: Asset[] = Array.isArray(release.assets) ? release.assets : [];
    const named = (name: string) => assets.find((a) => a.name === name);
    const zipName = `fornax4j-docs-${version}.zip`;
    const mdName = `fornax4j-docs-${version}.md`;
    const zipAsset = named(zipName);
    if (!zipAsset) {
        throw new DocsReleaseError(`Fornax4j ${version}'s release (${url}) has no ${zipName}: release.yml's docs-assets attaches `
            + 'it once Maven Central serves the release (RELEASING.md, step 5), and then builds the site again');
    }
    const mdAsset = named(mdName);

    // Every checksum the release gives for the two: SHA256SUMS, and each one's own .sha256. All must agree.
    const expected = new Map<string, string[]>();
    for (const name of ['SHA256SUMS', `${zipName}.sha256`, `${mdName}.sha256`]) {
        const asset = named(name);
        if (asset) {
            for (const [file, hash] of checksumsOf((await download(asset)).toString('utf8'))) {
                expected.set(file, [...(expected.get(file) ?? []), hash]);
            }
        }
    }
    const verified = async (asset: Asset): Promise<Buffer> => {
        const hashes = expected.get(asset.name) ?? [];
        if (!hashes.length) {
            throw new DocsReleaseError(`Fornax4j ${version}'s release gives no sha256 for ${asset.name}, in SHA256SUMS or ${asset.name}.sha256`);
        }
        const data = await download(asset);
        const actual = sha256(data);
        const wrong = hashes.find((h) => h !== actual);
        if (wrong) {
            throw new DocsReleaseError(`${asset.name}'s sha256 is ${actual}, not the release's ${wrong}`);
        }
        return data;
    };

    const zip = await verified(zipAsset);
    let found: string;
    try {
        found = summarizeZip(zip).version;
    } catch (e) {
        throw new DocsReleaseError(`${zipName}: ${(e as Error).message}`);
    }
    if (found !== version) {
        throw new DocsReleaseError(`${zipName}'s index.json names ${found}, not ${version}`);
    }
    const markdown = mdAsset ? await verified(mdAsset) : Buffer.from(fullTextOfZip(zip));
    if (!markdown.toString('utf8', 0, 2000).includes(`Fornax4j ${version} (commit `)) {
        throw new DocsReleaseError(`${mdAsset ? mdName : `the one file made from ${zipName}`} doesn't say it is for Fornax4j ${version}`);
    }
    return { version, url, zip, markdown, markdownFrom: mdAsset ? 'asset' : 'zip' };
}

let docs: Promise<DocsRelease> | undefined;

/**
 * The release's docs (FORNAX_DOCS_TAG's, or the latest's), fetched and checked once per build; rejected, saying why, if
 * they can't be.
 */
export function docsRelease(): Promise<DocsRelease> {
    docs ??= fetchDocsRelease(process.env.FORNAX_DOCS_TAG || undefined);
    return docs;
}

/** What the site serves at /docs.zip and /fornax4j-docs.md, and the release it is, or an unreleased build. */
export interface SiteDocs {
    version: string;
    /** Built from the working tree: `npm run dev` without GitHub. Never published. */
    unreleased: boolean;
    url?: string;
    zip: Buffer;
    markdown: Buffer;
}

/**
 * The site's docs downloads: the latest release's (docsRelease). If they can't be had, the build fails, saying why,
 * unless `allowUnreleased` (`npm run dev`) and not `ci`: then the working tree's pages (`fromTree`), labelled
 * unreleased, with a warning. A CI build never falls back, so the published site never serves them.
 */
export const siteDocs = async (options: {
    release: () => Promise<DocsRelease>;
    fromTree: () => { zip: Buffer; markdown: Buffer };
    allowUnreleased: boolean;
    ci: boolean;
    warn: (message: string) => void;
}): Promise<SiteDocs> => {
    try {
        const r = await options.release();
        return { version: r.version, unreleased: false, url: r.url, zip: r.zip, markdown: r.markdown };
    } catch (e) {
        const why = `Can't take the latest Fornax4j release's docs from GitHub (${(e as Error).message})`;
        if (!options.allowUnreleased || options.ci) {
            throw new DocsReleaseError(`${why}. The site serves a release's docs at /docs.zip and /fornax4j-docs.md, `
                + `never the working tree's${options.ci ? ', and a CI build never falls back to them' : ''}.`);
        }
        options.warn(`${why}.\nServing an UNRELEASED BUILD of the docs from the working tree instead, labelled so on `
            + '/docs/download/ and in fornax4j-docs.md. `npm run build` never does this.');
        return { version: UNRELEASED, unreleased: true, ...options.fromTree() };
    }
};

/** Whether this is a CI build: GitHub Actions, like most CI, sets CI=true. */
export const isCi = (env: Record<string, string | undefined>): boolean => !!env.CI && env.CI !== 'false' && env.CI !== '0';
