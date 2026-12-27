/**
 * The docs as plain Markdown (src/lib/docs-markdown.ts), from website/:
 *
 *   node scripts/docs-markdown.ts release --version <version> [--commit <sha>] --out <dir>
 *       writes a release's <dir>/fornax4j-docs-<version>.zip (its layout is in RELEASING.md) and
 *       <dir>/fornax4j-docs-<version>.md (every page in one file); the commit defaults to git's HEAD
 *   node scripts/docs-markdown.ts site <dir> [--unreleased-ok]
 *       writes the site's downloads into <dir>: docs.zip and fornax4j-docs.md, a release's own, from its GitHub
 *       release (src/lib/docs-release.ts: FORNAX_DOCS_TAG's, or the newest release that has its docs),
 *       and llms.txt and llms-full.txt, the site's current pages (on the published site, the latest release's:
 *       scripts/docs-from-release.sh) with the next release's (the sidebar's Next badge) marked;
 *       `npm run build` runs it into public/. Without GitHub it
 *       fails, unless --unreleased-ok (`npm run dev`) and not on CI: then docs.zip and fornax4j-docs.md are built from
 *       the working tree, labelled an unreleased build. It records the release in website/.docs-release.json
 *   node scripts/docs-markdown.ts check <dist>
 *       fails, naming each, unless the built site has every download, the zip and the one file for the release `site`
 *       took them from (as recorded), and the page offering them
 *   node scripts/docs-markdown.ts version [--fix]
 *       fails, naming each line, unless the docs pages and src/data/*.json are the current release's, CHANGELOG.md's
 *       top heading (freezeProblemsOf): they name no other release but as history, say "Next" with no released
 *       version, and the sidebar badges no page Next. With --fix it first makes each mention of the previous release
 *       it flags (the second heading) the current one, printing each change (fixVersions). The freeze
 *       (`scripts/changelog.sh release`) runs it with --fix; the release workflow without --fix
 *   node scripts/docs-markdown.ts coordinates
 *       prints the one Fornax4j version the pages' org.fornax4j coordinates name (releasedVersionOf), and fails unless
 *       they name exactly one: the release workflow fails unless it is the release's, and scripts/docs-from-release.sh
 *       warns unless a release's docs name its own
 *   node scripts/docs-markdown.ts docs-tag < releases.json
 *       prints the tag of the release the site's docs come from without FORNAX_DOCS_TAG, of GitHub's list of releases
 *       on stdin (newestWithDocs in src/lib/docs-release.ts), and on stderr the line saying it passed over the newest
 *       release for lacking its docs; fails, saying why, if none has them. scripts/docs-from-release.sh picks with it
 *
 * Each fails, naming every page it can't flatten, rather than leave a page out. Node's standard library only.
 */
import { execFileSync } from 'node:child_process';
import { existsSync, mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { COMPONENTS } from '../src/lib/docs-components.ts';
import {
    FlattenError, SIDEBAR, SITE, UNRELEASED, docsZip, fixVersions, flatten, freezeProblemsOf, fullTextOf, indexOf,
    isVersion, knownVersionsOf, nextPagesOf, parseFrontMatter, releasedVersionOf, sidebarOf, unzip, urlPathOf, zipPathOf,
    type Page, type Source,
} from '../src/lib/docs-markdown.ts';
import { docsRelease, isCi, newestWithDocs, siteDocs } from '../src/lib/docs-release.ts';
import { DOWNLOADS, RECORD, checkSite, latestOf, type DocsRecord } from '../src/lib/downloads.ts';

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
const sidebarText = readFileSync(join(website, SIDEBAR), 'utf8');
const sidebar = sidebarOf(sidebarText);
const summary = /description:\s*'([^']+)'/.exec(config)?.[1];
if (!summary) {
    throw new Error('astro.config.mjs has no description');
}

const headCommit = (): string => execFileSync('git', ['rev-parse', 'HEAD'], { cwd: website, encoding: 'utf8' }).trim();

const [command, ...args] = process.argv.slice(2);
const option = (name: string): string | undefined => {
    const i = args.indexOf(`--${name}`);
    return i >= 0 ? args[i + 1] : undefined;
};
const usage = 'usage: docs-markdown.ts release --version <version> [--commit <sha>] --out <dir> | site <dir> | check <dist> | version [--fix] | coordinates | docs-tag';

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
    const out = args.find((a) => !a.startsWith('--'));
    if (!out) {
        throw new Error(usage);
    }
    const pages = loadPages();
    let docs;
    try {
        docs = await siteDocs({
            release: docsRelease,
            fromTree: () => {
                const about = { summary, version: UNRELEASED, commit: checkCommit(headCommit()), unreleased: true };
                return { zip: docsZip(pages, sidebar, about), markdown: Buffer.from(fullTextOf(pages, sidebar, about)) };
            },
            allowUnreleased: args.includes('--unreleased-ok'),
            ci: isCi(process.env),
            warn: (message) => console.warn(`\n*** ${message}\n`),
        });
    } catch (e) {
        console.error((e as Error).message);
        process.exit(1);
    }
    const next = { urls: nextPagesOf(sidebarText), latest: docs.unreleased ? undefined : docs.version };
    if (!docs.unreleased) {
        // A page badged Next that the latest release already has: the badge is likely stale (llms*.txt say it isn't in it).
        const manifest = unzip(docs.zip).find((e) => e.name === 'index.json')!;
        const released = new Set((JSON.parse(manifest.data.toString('utf8')).pages as { url: string }[]).map((p) => new URL(p.url).pathname));
        const stale = [...next.urls].filter((u) => released.has(u));
        if (stale.length) {
            console.warn(`The sidebar badges ${stale.length} page${stale.length > 1 ? 's' : ''} Next that Fornax4j ${docs.version}'s docs `
                + `already hold, and llms.txt and llms-full.txt mark them as not in it: ${stale.join(', ')}. If the release has them, `
                + `take the badge off in ${SIDEBAR}.`);
        }
    }
    mkdirSync(out, { recursive: true });
    writeFileSync(join(out, DOWNLOADS.zip), docs.zip);
    writeFileSync(join(out, DOWNLOADS.single), docs.markdown);
    writeFileSync(join(out, DOWNLOADS.index), indexOf(pages, sidebar, { summary }, 'urls', next));
    writeFileSync(join(out, DOWNLOADS.full), fullTextOf(pages, sidebar, { summary }, next));
    const record: DocsRecord = { version: docs.version, unreleased: docs.unreleased, url: docs.url };
    writeFileSync(join(website, RECORD), `${JSON.stringify(record, null, 2)}\n`);
    console.log(`${Object.values(DOWNLOADS).map((f) => join(out, f)).join(', ')}: ${DOWNLOADS.zip} and ${DOWNLOADS.single} `
        + `${docs.unreleased ? 'an UNRELEASED BUILD of the working tree' : `Fornax4j ${docs.version}'s, from ${docs.url}`}; `
        + `${DOWNLOADS.index} and ${DOWNLOADS.full} this tree's ${pages.length} pages, ${next.urls.size} marked Next`);
} else if (command === 'check') {
    const dist = args[0];
    if (!dist) {
        throw new Error(usage);
    }
    let version: string;
    try {
        version = latestOf(existsSync(join(website, RECORD)) ? readFileSync(join(website, RECORD), 'utf8') : undefined);
    } catch (e) {
        console.error(`The site's docs downloads aren't right: ${(e as Error).message}`);
        process.exit(1);
    }
    const problems = checkSite((path) => (existsSync(join(dist, path)) ? readFileSync(join(dist, path)) : undefined), version);
    if (problems.length) {
        console.error(`The site's docs downloads aren't right:\n  ${problems.join('\n  ')}`);
        process.exit(1);
    }
    console.log(`${dist}: the docs downloads are there, /${DOWNLOADS.zip} and /${DOWNLOADS.single} for Fornax4j ${version}, the release they were taken from`);
} else if (command === 'version') {
    const dataDir = join(website, 'src/data');
    const read = (paths: string[]): Source[] => paths.map((file) => ({ file: relative(website, file), text: readFileSync(file, 'utf8') }));
    const sources = () => read([...files(join(website, 'src/content/docs')).sort(),
        ...readdirSync(dataDir).filter((f) => f.endsWith('.json')).sort().map((f) => join(dataDir, f))]);
    const changelog = readFileSync(join(website, '..', 'CHANGELOG.md'), 'utf8');
    const [current, previous] = knownVersionsOf(changelog);
    if (args.includes('--fix')) {
        const { fixed, changes } = fixVersions(sources(), changelog);
        for (const { file, text } of fixed) {
            writeFileSync(join(website, file), text);
        }
        if (previous !== undefined) {
            console.log(changes.length
                ? `${previous} made ${current} in the docs, ${changes.length} line${changes.length > 1 ? 's' : ''}:\n  ${changes.join('\n  ')}`
                : `No mention of ${previous} in the docs to make ${current}`);
        }
    }
    const problems = freezeProblemsOf(sources(), changelog, sidebarText);
    if (problems.length) {
        console.error(`The docs aren't Fornax4j ${current}'s (CHANGELOG.md's top heading). Make each line name ${current}, `
            + `or word a mention of another release as history ("since 0.4.3", "0.4.3 or later") or mark its line `
            + `(RELEASING.md step 1); take off each released Next note and badge:\n  ${problems.join('\n  ')}`);
        process.exit(1);
    }
    console.log(`The docs are Fornax4j ${current}'s: they name no other release but as history, and nothing is marked Next for a released version`);
} else if (command === 'coordinates') {
    const sources = files(docsDir).sort().map((file) => ({ file: relative(website, file), text: readFileSync(file, 'utf8') }));
    try {
        console.log(releasedVersionOf(sources));
    } catch (e) {
        console.error((e as Error).message);
        process.exit(1);
    }
} else if (command === 'docs-tag') {
    try {
        const { release, skipped } = newestWithDocs(JSON.parse(readFileSync(0, 'utf8')));
        if (skipped) {
            console.error(skipped);
        }
        console.log(release.tag_name);
    } catch (e) {
        console.error(`Can't pick the release the site's docs come from: ${(e as Error).message}`);
        process.exit(1);
    }
} else {
    throw new Error(usage);
}
