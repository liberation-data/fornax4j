/**
 * The docs as plain Markdown (src/lib/docs-markdown.ts), from website/:
 *
 *   node scripts/docs-markdown.ts release --version <version> [--commit <sha>] --out <dir>
 *       writes a release's <dir>/fornax4j-docs-<version>.zip (its layout is in RELEASING.md) and
 *       <dir>/fornax4j-docs-<version>.md (every page in one file); the commit defaults to git's HEAD
 *   node scripts/docs-markdown.ts site <dir>
 *       writes the site's downloads into <dir>: docs.zip and fornax4j-docs.md for the release the docs name (the
 *       version in their org.fornax4j coordinates), llms.txt and llms-full.txt; `npm run build` runs it into public/
 *   node scripts/docs-markdown.ts check <dist>
 *       fails, naming each, unless the built site has every download, for that version, and the page offering them
 *
 * Each fails, naming every page it can't flatten, rather than leave a page out. Node's standard library only.
 */
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { COMPONENTS } from '../src/lib/docs-components.ts';
import {
    FlattenError, SITE, docsZip, flatten, fullTextOf, indexOf, isVersion, parseFrontMatter, releasedVersionOf, sidebarOf,
    urlPathOf, zipPathOf, type Page,
} from '../src/lib/docs-markdown.ts';
import { DOWNLOADS, checkSite } from '../src/lib/downloads.ts';

const website = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const docsDir = join(website, 'src/content/docs/docs');

const files = (dir: string): string[] =>
    readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
        e.isDirectory() ? files(join(dir, e.name)) : /\.mdx?$/.test(e.name) ? [join(dir, e.name)] : []);

const loadPages = (): Page[] => {
    const pages: Page[] = [];
    const failures: string[] = [];
    for (const file of files(docsDir).sort()) {
        const rel = relative(docsDir, file).split('\\').join('/');
        const source = readFileSync(file, 'utf8');
        const urlPath = urlPathOf(rel);
        const url = SITE + urlPath;
        try {
            const markdown = flatten(source, {
                url,
                mdx: file.endsWith('.mdx'),
                readJson: (from) => JSON.parse(readFileSync(resolve(dirname(file), from), 'utf8')),
                components: COMPONENTS,
            });
            const { data } = parseFrontMatter(source);
            pages.push({ path: zipPathOf(urlPath), title: data.title, description: data.description ?? '', url, markdown });
        } catch (e) {
            if (!(e instanceof FlattenError)) {
                throw e;
            }
            failures.push(`website/src/content/docs/docs/${rel}: ${e.message}`);
        }
    }
    if (failures.length) {
        console.error(`Can't flatten ${failures.length} page${failures.length > 1 ? 's' : ''} to Markdown:\n  ${failures.join('\n  ')}`);
        process.exit(1);
    }
    return pages;
};

const config = readFileSync(join(website, 'astro.config.mjs'), 'utf8');
const sidebar = sidebarOf(config);
const summary = /description:\s*'([^']+)'/.exec(config)?.[1];
if (!summary) {
    throw new Error('astro.config.mjs has no description');
}

/** The release the docs pages name (releasedVersionOf), which the site's downloads are for. */
const docsVersion = (): string =>
    releasedVersionOf(files(docsDir).map((file) => ({ file: relative(website, file), text: readFileSync(file, 'utf8') })));

const headCommit = (): string => execFileSync('git', ['rev-parse', 'HEAD'], { cwd: website, encoding: 'utf8' }).trim();

const [command, ...args] = process.argv.slice(2);
const option = (name: string): string | undefined => {
    const i = args.indexOf(`--${name}`);
    return i >= 0 ? args[i + 1] : undefined;
};
const usage = 'usage: docs-markdown.ts release --version <version> [--commit <sha>] --out <dir> | site <dir> | check <dist>';

const checkCommit = (commit: string): string => {
    if (!/^[0-9a-f]{40}$/.test(commit)) {
        throw new Error(`not a commit: ${commit}`);
    }
    return commit;
};

if (command === 'release') {
    const version = option('version');
    const out = option('out');
    if (!version || !out) {
        throw new Error(usage);
    }
    if (!isVersion(version)) {
        throw new Error(`not a version: ${version}`);
    }
    const commit = checkCommit(option('commit') ?? headCommit());
    const pages = loadPages();
    const about = { summary, version, commit };
    mkdirSync(out, { recursive: true });
    const zipFile = join(out, `fornax4j-docs-${version}.zip`);
    const mdFile = join(out, `fornax4j-docs-${version}.md`);
    writeFileSync(zipFile, docsZip(pages, sidebar, about));
    writeFileSync(mdFile, fullTextOf(pages, sidebar, about));
    console.log(`${zipFile}, ${mdFile}: ${pages.length} pages`);
} else if (command === 'site') {
    const out = args[0];
    if (!out) {
        throw new Error(usage);
    }
    const version = docsVersion();
    const about = { summary, version, commit: checkCommit(headCommit()) };
    const pages = loadPages();
    mkdirSync(out, { recursive: true });
    writeFileSync(join(out, DOWNLOADS.zip), docsZip(pages, sidebar, about));
    writeFileSync(join(out, DOWNLOADS.single), fullTextOf(pages, sidebar, about));
    writeFileSync(join(out, DOWNLOADS.index), indexOf(pages, sidebar, { summary }, 'urls'));
    writeFileSync(join(out, DOWNLOADS.full), fullTextOf(pages, sidebar, { summary }));
    console.log(`${Object.values(DOWNLOADS).map((f) => join(out, f)).join(', ')}: Fornax4j ${version}, ${pages.length} pages`);
} else if (command === 'check') {
    const dist = args[0];
    if (!dist) {
        throw new Error(usage);
    }
    const version = docsVersion();
    const problems = checkSite((path) => (existsSync(join(dist, path)) ? readFileSync(join(dist, path)) : undefined), version);
    if (problems.length) {
        console.error(`The site's docs downloads aren't right:\n  ${problems.join('\n  ')}`);
        process.exit(1);
    }
    console.log(`${dist}: the docs downloads for Fornax4j ${version} are there`);
} else {
    throw new Error(usage);
}
