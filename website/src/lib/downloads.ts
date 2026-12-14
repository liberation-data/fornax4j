/**
 * The docs as downloads on fornax4j.org: what `npm run build` serves beside the pages (scripts/docs-markdown.ts
 * `site` writes them into public/, and `check` looks for them in dist/), the sizes the download page shows, and the
 * check that fails the build when one is missing. Node's standard library only, so `npm test` covers it.
 */
import { unzip } from './docs-markdown.ts';

/** The site's downloads, at fixed paths: a tool looks for /docs.zip, then /llms-full.txt, then /llms.txt. */
export const DOWNLOADS = {
    /** Every page in one Markdown file, under a name a person knows when they attach it. */
    single: 'fornax4j-docs.md',
    /** The latest release's docs zip, as each GitHub release attaches it (RELEASING.md). */
    zip: 'docs.zip',
    /** The llms.txt index: the pages, a line each, linking their URLs. */
    index: 'llms.txt',
    /** llms-full.txt: the single file's pages, under the llms.txt convention's name. */
    full: 'llms-full.txt',
} as const;

/** The download page, which offers them (src/pages/docs/download.astro). */
export const DOWNLOAD_PAGE = '/docs/download/';

/**
 * A size the way the page shows it, in decimal units as GitHub and file managers do: bytes under 1 KB, whole KB under
 * 1 MB, then MB to one decimal place (two under 10 MB would be noise).
 */
export const formatSize = (bytes: number): string => {
    if (!Number.isInteger(bytes) || bytes < 0) {
        throw new RangeError(`not a size: ${bytes}`);
    }
    if (bytes < 1000) {
        return `${bytes} bytes`;
    }
    // 999,600 bytes rounds to 1,000 KB: say 1.0 MB instead.
    if (Math.round(bytes / 1000) < 1000) {
        return `${Math.round(bytes / 1000)} KB`;
    }
    return `${(bytes / 1_000_000).toFixed(1)} MB`;
};

/** What the download page says about the zip: its version, its page count and its largest page's size. */
export interface ZipSummary {
    version: string;
    pages: number;
    largestPage: number;
}

/** The docs zip's index.json version, its pages, and the largest page's size in bytes. */
export const summarizeZip = (z: Buffer): ZipSummary => {
    const entries = unzip(z);
    const manifest = entries.find((e) => e.name === 'index.json');
    if (!manifest) {
        throw new Error('the docs zip has no index.json');
    }
    const { version, pages } = JSON.parse(manifest.data.toString('utf8'));
    const files = new Map(entries.map((e) => [e.name, e.data.length]));
    const sizes = (pages as { path: string }[]).map((p) => {
        const size = files.get(p.path);
        if (size === undefined) {
            throw new Error(`the docs zip's index.json lists ${p.path}, which it doesn't hold`);
        }
        return size;
    });
    return { version, pages: sizes.length, largestPage: Math.max(0, ...sizes) };
};

/**
 * What's wrong with a built site's downloads, by file: an empty list when /docs.zip, the single file, llms.txt,
 * llms-full.txt and the download page are all there, the zip and the single file are for `version`, and the page links
 * each download. `read` gives a file under dist/, or undefined when there's none.
 */
export const checkSite = (read: (path: string) => Buffer | undefined, version: string): string[] => {
    const problems: string[] = [];
    const present = (path: string): Buffer | undefined => {
        const data = read(path);
        if (!data?.length) {
            problems.push(`${path} is ${data ? 'empty' : 'missing'}`);
            return undefined;
        }
        return data;
    };
    const zip = present(DOWNLOADS.zip);
    if (zip) {
        try {
            const found = summarizeZip(zip).version;
            if (found !== version) {
                problems.push(`${DOWNLOADS.zip} is for ${found}, not ${version}`);
            }
        } catch (e) {
            problems.push(`${DOWNLOADS.zip}: ${(e as Error).message}`);
        }
    }
    const single = present(DOWNLOADS.single);
    if (single && !single.toString('utf8', 0, 2000).includes(`Fornax4j ${version} (commit `)) {
        problems.push(`${DOWNLOADS.single} doesn't say it is for Fornax4j ${version}`);
    }
    present(DOWNLOADS.index);
    present(DOWNLOADS.full);
    const pagePath = `${DOWNLOAD_PAGE.replace(/^\//, '')}index.html`;
    const page = present(pagePath);
    if (page) {
        const html = page.toString('utf8');
        for (const file of [DOWNLOADS.single, DOWNLOADS.zip, DOWNLOADS.index]) {
            if (!html.includes(`href="/${file}"`)) {
                problems.push(`${pagePath} doesn't link /${file}`);
            }
        }
    }
    return problems;
};
