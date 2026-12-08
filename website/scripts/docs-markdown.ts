/**
 * The docs as plain Markdown (src/lib/docs-markdown.ts), from website/:
 *
 *   node scripts/docs-markdown.ts zip --version <version> [--commit <sha>] --out <dir>
 *       writes <dir>/fornax4j-docs-<version>.zip (its layout is in RELEASING.md); the commit defaults to git's HEAD
 *   node scripts/docs-markdown.ts llms <dir>
 *       writes <dir>/llms.txt and <dir>/llms-full.txt; `npm run build` runs it into dist/
 *
 * Either fails, naming every page it can't flatten, rather than leave a page out. Node's standard library only.
 */
import { execFileSync } from 'node:child_process';
import { mkdirSync, readFileSync, readdirSync, writeFileSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { COMPONENTS } from '../src/lib/docs-components.ts';
import {
    FlattenError, SITE, docsZip, flatten, fullTextOf, indexOf, parseFrontMatter, sidebarOf, urlPathOf, zipPathOf, type Page,
} from '../src/lib/docs-markdown.ts';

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

const [command, ...args] = process.argv.slice(2);
const option = (name: string): string | undefined => {
    const i = args.indexOf(`--${name}`);
    return i >= 0 ? args[i + 1] : undefined;
};
const usage = 'usage: docs-markdown.ts zip --version <version> [--commit <sha>] --out <dir> | llms <dir>';

if (command === 'zip') {
    const version = option('version');
    const out = option('out');
    if (!version || !out) {
        throw new Error(usage);
    }
    if (!/^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$/.test(version)) {
        throw new Error(`not a version: ${version}`);
    }
    const commit = option('commit') ?? execFileSync('git', ['rev-parse', 'HEAD'], { cwd: website, encoding: 'utf8' }).trim();
    if (!/^[0-9a-f]{40}$/.test(commit)) {
        throw new Error(`not a commit: ${commit}`);
    }
    const pages = loadPages();
    mkdirSync(out, { recursive: true });
    const target = join(out, `fornax4j-docs-${version}.zip`);
    writeFileSync(target, docsZip(pages, sidebar, { summary, version, commit }));
    console.log(`${target}: ${pages.length} pages`);
} else if (command === 'llms') {
    const out = args[0];
    if (!out) {
        throw new Error(usage);
    }
    const pages = loadPages();
    mkdirSync(out, { recursive: true });
    writeFileSync(join(out, 'llms.txt'), indexOf(pages, sidebar, { summary }, 'urls'));
    writeFileSync(join(out, 'llms-full.txt'), fullTextOf(pages, sidebar, { summary }));
    console.log(`${join(out, 'llms.txt')}, ${join(out, 'llms-full.txt')}: ${pages.length} pages`);
} else {
    throw new Error(usage);
}
