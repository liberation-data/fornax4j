/**
 * The docs the site serves at /docs.zip and /fornax4j-docs.md: a Fornax4j release's own, taken from its GitHub release
 * when the site is built (scripts/docs-markdown.ts `site`), not built from main's pages. The release is the one
 * FORNAX_DOCS_TAG names, which scripts/docs-from-release.sh exports with the tag whose pages it put in place, so the
 * pages and the downloads are one release's; that tag or nothing. Without it (a pull request's build, `npm run dev`),
 * the release docs-from-release.sh would pick too (newestWithDocs): the newest by version of GitHub's list that is
 * published (not a draft or pre-release) and has its docs, which release.yml's docs-assets attaches only once Maven
 * Central serves it (RELEASING.md step 5). Until then the release before it, saying so. The release gives
 * fornax4j-docs-<version>.zip, checked against the release's SHA256SUMS and its .sha256, and its index.json must name
 * that version. Its fornax4j-docs-<version>.md is taken the same way; a release that has none (0.4.2 and earlier, only
 * ever named by FORNAX_DOCS_TAG) gets one made from the zip's pages (fullTextOfZip). Asked once per build; a failure
 * is an error, never quietly the working tree's pages: only `npm run dev`, away from CI, may fall back to those,
 * labelled unreleased (siteDocs).
 */
import { createHash } from 'node:crypto';
import { FORNAX_REPO, githubJson, type Asset } from './github.ts';
import { UNRELEASED, fullTextOfZip, isVersion } from './docs-markdown.ts';
import { summarizeZip } from './downloads.ts';

export class DocsReleaseError extends Error {}

/** A release's docs: its version and release page, and the two files, checked. */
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

/**
 * The files release.yml's docs-assets attaches to a release in one upload (RELEASING.md step 5): a release has its docs
 * once it has every one.
 */
export const docsAssetsOf = (version: string): string[] => {
    const zip = `fornax4j-docs-${version}.zip`;
    const md = `fornax4j-docs-${version}.md`;
    return [zip, `${zip}.sha256`, md, `${md}.sha256`];
};

/**
 * Two versions' order (isVersion's): by major, minor and patch as numbers, then a `-` suffix (0.5.0-rc.1) before none,
 * and a `.` one (0.5.0.1) after; suffixes of one kind by text.
 */
export const compareVersions = (a: string, b: string): number => {
    const parts = (v: string) => {
        const m = /^(\d+)\.(\d+)\.(\d+)(.*)$/.exec(v);
        if (!m || !isVersion(v)) {
            throw new RangeError(`not a version: ${v}`);
        }
        const suffix = m[4];
        return { numbers: [Number(m[1]), Number(m[2]), Number(m[3])], rank: suffix === '' ? 1 : suffix.startsWith('-') ? 0 : 2, suffix };
    };
    const [x, y] = [parts(a), parts(b)];
    for (let i = 0; i < 3; i++) {
        if (x.numbers[i] !== y.numbers[i]) {
            return x.numbers[i] - y.numbers[i];
        }
    }
    return x.rank !== y.rank ? x.rank - y.rank : x.suffix < y.suffix ? -1 : x.suffix > y.suffix ? 1 : 0;
};

/** The newest release that has its docs (the one picked), and, when that isn't the newest published release, why. */
export interface NewestWithDocs {
    release: any;
    /** Set when the newest published release was passed over for lacking its docs: one line naming both. */
    skipped?: string;
}

/**
 * The release the site's docs come from without FORNAX_DOCS_TAG, of `releases`, GitHub's list of them
 * (`releases?per_page=100`, the newest by creation first): the newest by version (compareVersions, so neither the
 * list's order nor a date can put an old release first) that is published, not a draft or a pre-release, and has its
 * docs (docsAssetsOf). docs-from-release.sh picks with this too (docs-markdown.ts `docs-tag`), so the deploy's pages
 * and downloads are the release a pull request's build takes. None is an error, saying so.
 */
export const newestWithDocs = (releases: unknown): NewestWithDocs => {
    if (!Array.isArray(releases)) {
        throw new DocsReleaseError(`GitHub's list of ${FORNAX_REPO}'s releases isn't a list`);
    }
    const versionOf = (r: any): string => r.tag_name.slice(1);
    const published = releases
        .filter((r) => r?.draft === false && r?.prerelease === false && typeof r.tag_name === 'string'
            && r.tag_name.startsWith('v') && isVersion(r.tag_name.slice(1)))
        .sort((a, b) => compareVersions(versionOf(b), versionOf(a)));
    const missing = (r: any): string[] => {
        const names = new Set((Array.isArray(r.assets) ? r.assets : []).map((a: Asset) => a?.name));
        return docsAssetsOf(versionOf(r)).filter((n) => !names.has(n));
    };
    const release = published.find((r) => missing(r).length === 0);
    if (!release) {
        throw new DocsReleaseError(`no published release of ${FORNAX_REPO} (not a draft or pre-release; ${published.length} `
            + `in GitHub's list) has its docs zip and single file with their .sha256 files (${docsAssetsOf('<version>').join(', ')})`);
    }
    const newest = published[0];
    return newest === release ? { release } : {
        release,
        skipped: `Fornax4j ${versionOf(newest)}'s release doesn't have its docs yet (no ${missing(newest).join(', ')}: release.yml's `
            + 'docs-assets attaches them once Maven Central serves the release, RELEASING.md step 5), so the site\'s docs are '
            + `Fornax4j ${versionOf(release)}'s, the newest release that has them`,
    };
};

async function fetchDocsRelease(tag: string | undefined, log: (line: string) => void): Promise<DocsRelease> {
    if (tag !== undefined && !(tag.startsWith('v') && isVersion(tag.slice(1)))) {
        throw new DocsReleaseError(`FORNAX_DOCS_TAG is ${JSON.stringify(tag)}, not a release tag (v<version>)`);
    }
    let release: any;
    if (tag) {
        release = await githubJson(`repos/${FORNAX_REPO}/releases/tags/${tag}`);
    } else {
        const picked = newestWithDocs(await githubJson(`repos/${FORNAX_REPO}/releases?per_page=100`));
        if (picked.skipped) {
            log(picked.skipped);
        }
        release = picked.release;
    }
    const which = tag ? `${FORNAX_REPO}'s release ${tag}` : `${FORNAX_REPO}'s newest release with its docs`;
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
 * The release's docs (FORNAX_DOCS_TAG's, or the newest release's that has them, saying on stderr when that isn't the
 * newest release), fetched and checked once per build; rejected, saying why, if they can't be.
 */
export function docsRelease(): Promise<DocsRelease> {
    docs ??= fetchDocsRelease(process.env.FORNAX_DOCS_TAG || undefined, (line) => console.warn(line));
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
 * The site's docs downloads: a release's (docsRelease). If they can't be had, the build fails, saying why,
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
        const why = `Can't take a Fornax4j release's docs from GitHub (${(e as Error).message})`;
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
