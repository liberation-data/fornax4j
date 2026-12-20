/**
 * The site's /docs.zip and /fornax4j-docs.md: taken from the latest release on a GitHub stubbed here (no network),
 * checked against its sha256s, the one file made from the zip when the release has none, and the rule that only
 * `npm run dev`, away from CI, falls back to the working tree. Run with `npm test`. Each test imports docs-release.ts
 * afresh, since it asks GitHub once per build and keeps the answer.
 */
import { afterEach, beforeEach, test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { docsZip, fullTextOf, type Page } from './docs-markdown.ts';
import { checksumsOf, isCi, siteDocs, type DocsRelease } from './docs-release.ts';

const realFetch = globalThis.fetch;
// The Website workflow exports FORNAX_DOCS_TAG before `npm test`; each test here sets its own.
beforeEach(() => {
    delete process.env.FORNAX_DOCS_TAG;
});
afterEach(() => {
    globalThis.fetch = realFetch;
});

let fresh = 0;
const load = (): Promise<typeof import('./docs-release.ts')> => import(`./docs-release.ts?fresh=${fresh++}`);

const pages: Page[] = [
    { path: 'docs/index.md', title: 'Introduction', description: '', url: 'https://fornax4j.org/docs/', markdown: '# Introduction\n\nHi.\n' },
    { path: 'docs/guides/cli.md', title: 'The fornax command', description: '', url: 'https://fornax4j.org/docs/guides/cli/', markdown: '# The fornax command\n\nRun it.\n' },
];
const sidebar = [{ label: 'Start here', urls: ['/docs/', '/docs/guides/cli/'] }];
const about = (version: string) => ({ summary: 'Java and models.', version, commit: 'c'.repeat(40) });
const sha = (data: Buffer) => createHash('sha256').update(data).digest('hex');

const API = 'https://api.github.com/repos/liberation-data/fornax4j/releases/latest';
const DL = 'https://github.com/liberation-data/fornax4j/releases/download/';
/** Where GitHub's download URLs redirect to, as fetch reports a response's final URL. */
const CDN = 'https://release-assets.githubusercontent.com/github-production-release-asset/';

/** A response as fetch gives it after following redirects to `url`. */
const at = (response: Response, url: string): Response => Object.defineProperty(response, 'url', { value: url });

/**
 * A GitHub whose latest release (or the release `over.api` asks for) is `tag` with `files` attached (name to bytes), answering the API and each asset's
 * download, and recording every URL asked for.
 */
const github = (tag: string, files: Record<string, Buffer>, over: { status?: number; sizes?: Record<string, number>; dl?: string; to?: string; api?: string } = {}) => {
    const asked: { url: string; auth: boolean }[] = [];
    const dl = over.dl ?? DL;
    const api = over.api ?? API;
    globalThis.fetch = (async (input: string | URL, init?: RequestInit) => {
        const url = String(input);
        asked.push({ url, auth: !!(init?.headers as Record<string, string> | undefined)?.Authorization });
        if (url === api) {
            const assets = Object.entries(files).map(([name, data]) => ({ name, size: over.sizes?.[name] ?? data.length, browser_download_url: dl + name }));
            return new Response(JSON.stringify({ tag_name: tag, html_url: `https://github.com/liberation-data/fornax4j/releases/tag/${tag}`, assets }), { status: over.status ?? 200 });
        }
        const name = url.startsWith(dl) ? url.slice(dl.length) : undefined;
        const data = name ? files[name] : undefined;
        return data ? at(new Response(data), (over.to ?? CDN) + name) : new Response('Not Found', { status: 404 });
    }) as typeof fetch;
    return {
        urls: () => asked.map((a) => a.url),
        authorized: () => asked.filter((a) => a.auth).map((a) => a.url),
    };
};

/** A release's docs as release.yml attaches them: the zip, optionally the .md, SHA256SUMS and a .sha256 each. */
const released = (version: string, withMd: boolean, tamper: Record<string, Buffer> = {}) => {
    const zip = docsZip(pages, sidebar, about(version));
    const md = Buffer.from(fullTextOf(pages, sidebar, about(version)));
    const zipName = `fornax4j-docs-${version}.zip`;
    const mdName = `fornax4j-docs-${version}.md`;
    const files: Record<string, Buffer> = {
        'fornax-cli-x.zip': Buffer.from('cli'),
        [zipName]: zip,
        [`${zipName}.sha256`]: Buffer.from(`${sha(zip)}  ${zipName}\n`),
        SHA256SUMS: Buffer.from(`${sha(Buffer.from('cli'))}  fornax-cli-x.zip\n${sha(zip)}  ${zipName}\n${withMd ? `${sha(md)}  ${mdName}\n` : ''}`),
    };
    if (withMd) {
        files[mdName] = md;
        files[`${mdName}.sha256`] = Buffer.from(`${sha(md)}  ${mdName}\n`);
    }
    return { files: { ...files, ...tamper }, zip, md };
};

test('the latest release\'s zip is taken as it is, checked; a release without the .md gets one made from the zip', async () => {
    const r = released('0.4.2', false);
    const asked = github('v0.4.2', r.files);
    const docs = await (await load()).docsRelease();
    assert.equal(docs.version, '0.4.2');
    assert.equal(docs.url, 'https://github.com/liberation-data/fornax4j/releases/tag/v0.4.2');
    assert.deepEqual(docs.zip, r.zip);
    assert.equal(docs.markdownFrom, 'zip');
    assert.equal(docs.markdown.toString(), r.md.toString(), 'the .md made from the zip is the one a release builds');
    assert.ok(!asked.urls().some((u) => u.includes('fornax-cli')), 'only the docs and their checksums are downloaded');
    assert.equal(asked.urls().filter((u) => u === API).length, 1);
});

test('FORNAX_DOCS_TAG names the release, the one docs-from-release.sh took the pages from, not GitHub\'s latest', async () => {
    process.env.FORNAX_DOCS_TAG = 'v0.4.3';
    const r = released('0.4.3', true);
    const tagApi = 'https://api.github.com/repos/liberation-data/fornax4j/releases/tags/v0.4.3';
    const asked = github('v0.4.3', r.files, { api: tagApi });
    const docs = await (await load()).docsRelease();
    assert.equal(docs.version, '0.4.3');
    assert.deepEqual(docs.zip, r.zip);
    assert.ok(asked.urls().includes(tagApi));
    assert.ok(!asked.urls().includes(API), 'never asks for the latest');
});

test('a FORNAX_DOCS_TAG that is no release tag, or whose release answers as another, is refused', async () => {
    for (const tag of ['latest', '0.4.3', 'v0.4.3/../../x']) {
        process.env.FORNAX_DOCS_TAG = tag;
        const asked = github('v0.4.3', released('0.4.3', true).files);
        await assert.rejects((await load()).docsRelease(), /FORNAX_DOCS_TAG is .*, not a release tag/);
        assert.deepEqual(asked.urls(), [], `nothing asked for ${tag}`);
    }
    process.env.FORNAX_DOCS_TAG = 'v0.4.3';
    github('v0.4.2', released('0.4.2', true).files, { api: 'https://api.github.com/repos/liberation-data/fornax4j/releases/tags/v0.4.3' });
    await assert.rejects((await load()).docsRelease(), /release v0\.4\.3 has no version tag or page of its own/);
});

test('a release with its own .md serves that file, checked too, and GitHub is asked once per build', async () => {
    const r = released('0.4.3', true);
    const asked = github('v0.4.3', r.files);
    const { docsRelease } = await load();
    const docs = await docsRelease();
    assert.equal(docs.markdownFrom, 'asset');
    assert.deepEqual(docs.markdown, r.md);
    await docsRelease();
    assert.equal(asked.urls().filter((u) => u === API).length, 1);
});

test('a docs file whose sha256 isn\'t the release\'s, or that has none, is refused', async () => {
    const zipName = 'fornax4j-docs-0.4.2.zip';
    const other = docsZip(pages.slice(0, 1), sidebar, about('0.4.2'));
    // Swapped zip: SHA256SUMS and its .sha256 both name the original.
    github('v0.4.2', released('0.4.2', false, { [zipName]: other }).files);
    await assert.rejects((await load()).docsRelease(), /fornax4j-docs-0\.4\.2\.zip's sha256 is [0-9a-f]{64}, not the release's [0-9a-f]{64}/);
    // The two checksums disagree.
    github('v0.4.2', released('0.4.2', false, { [`${zipName}.sha256`]: Buffer.from(`${sha(other)}  ${zipName}\n`) }).files);
    await assert.rejects((await load()).docsRelease(), /sha256 is .*not the release's/);
    // No checksum at all.
    const { files } = released('0.4.2', false);
    delete files.SHA256SUMS;
    delete files[`${zipName}.sha256`];
    github('v0.4.2', files);
    await assert.rejects((await load()).docsRelease(), /gives no sha256 for fornax4j-docs-0\.4\.2\.zip, in SHA256SUMS or fornax4j-docs-0\.4\.2\.zip\.sha256/);
    // A tampered .md.
    const md = 'fornax4j-docs-0.4.3.md';
    github('v0.4.3', released('0.4.3', true, { [md]: Buffer.from(`# Fornax4j documentation\n\nFornax4j 0.4.3 (commit x) evil\n`) }).files);
    await assert.rejects((await load()).docsRelease(), /fornax4j-docs-0\.4\.3\.md's sha256/);
});

test('a release whose zip names another version, has no docs zip yet, or comes short is refused', async () => {
    const zip = docsZip(pages, sidebar, about('0.4.1'));
    const zipName = 'fornax4j-docs-0.4.2.zip';
    github('v0.4.2', { [zipName]: zip, [`${zipName}.sha256`]: Buffer.from(`${sha(zip)}  ${zipName}\n`) });
    await assert.rejects((await load()).docsRelease(), /fornax4j-docs-0\.4\.2\.zip's index\.json names 0\.4\.1, not 0\.4\.2/);

    github('v0.4.3', { 'fornax-cli-x.zip': Buffer.from('cli') });
    const later = await load();
    await assert.rejects(later.docsRelease(), (e: Error) =>
        e instanceof later.DocsReleaseError && /Fornax4j 0\.4\.3's release \(https:.*v0\.4\.3\) has no fornax4j-docs-0\.4\.3\.zip/.test(e.message));

    const r = released('0.4.2', false);
    github('v0.4.2', r.files, { sizes: { [zipName]: r.zip.length + 1 } });
    await assert.rejects((await load()).docsRelease(), /came as \d+ bytes; the release lists \d+/);

    github('not-a-version', r.files);
    await assert.rejects((await load()).docsRelease(), /has no version tag or page/);

    github('v0.4.2', r.files, { status: 403 });
    await assert.rejects((await load()).docsRelease(), /GitHub answered 403/);
});

test('docs are downloaded only from the release\'s own github.com URLs, over https, and GitHub\'s token goes to its API alone', async () => {
    const r = released('0.4.3', true);
    const token = process.env.GITHUB_TOKEN;
    process.env.GITHUB_TOKEN = 'secret';
    try {
        const asked = github('v0.4.3', r.files);
        await (await load()).docsRelease();
        assert.deepEqual(asked.authorized(), [API]);
    } finally {
        if (token === undefined) delete process.env.GITHUB_TOKEN; else process.env.GITHUB_TOKEN = token;
    }

    // An asset GitHub lists somewhere else is never fetched.
    const elsewhere = github('v0.4.3', r.files, { dl: 'https://evil.example/fornax4j/releases/download/' });
    await assert.rejects((await load()).docsRelease(), /isn't a download from https:\/\/github\.com\/liberation-data\/fornax4j\/releases\/download\//);
    assert.deepEqual(elsewhere.urls(), [API]);
    for (const dl of ['http://github.com/liberation-data/fornax4j/releases/download/', 'https://github.com/someone/else/releases/download/']) {
        github('v0.4.3', r.files, { dl });
        await assert.rejects((await load()).docsRelease(), /isn't a download from/);
    }

    // A redirect off GitHub's hosts, or to plain http, is refused.
    for (const to of ['https://evil.example/', 'http://release-assets.githubusercontent.com/']) {
        github('v0.4.3', r.files, { to });
        await assert.rejects((await load()).docsRelease(), /was redirected to .*not one of GitHub's download hosts over https/);
    }
    github('v0.4.3', r.files, { to: 'https://objects.githubusercontent.com/x/' });
    assert.equal((await (await load()).docsRelease()).version, '0.4.3');
});

test('a download bigger than the release lists is cut off, not read whole', async () => {
    const r = released('0.4.2', false);
    const zipName = 'fornax4j-docs-0.4.2.zip';
    let pulled = 0;
    github('v0.4.2', r.files);
    const stubbed = globalThis.fetch;
    globalThis.fetch = (async (input: string | URL, init?: RequestInit) => {
        if (String(input) !== DL + zipName) {
            return stubbed(input, init);
        }
        // An endless body: the zip, then zeros for ever.
        const body = new ReadableStream<Uint8Array>({
            pull(controller) {
                controller.enqueue(pulled++ === 0 ? new Uint8Array(r.zip) : new Uint8Array(65536));
            },
        });
        return at(new Response(body), CDN + zipName);
    }) as typeof fetch;
    await assert.rejects((await load()).docsRelease(), /fornax4j-docs-0\.4\.2\.zip came as more than the \d+ bytes the release lists/);
    assert.ok(pulled < 10, `read ${pulled} chunks`);
});

test('sha256sum\'s lines, text or binary mode', () => {
    const h = 'a'.repeat(64);
    assert.deepEqual([...checksumsOf(`${h}  a.zip\n${'B'.repeat(64)} *b.md\nnot a line\n`)], [['a.zip', h], ['b.md', 'b'.repeat(64)]]);
});

const fromTree = () => ({ zip: Buffer.from('tree zip'), markdown: Buffer.from('# Fornax4j documentation (unreleased build: not a release\'s docs)\n') });
const offline = () => Promise.reject(new TypeError('fetch failed'));
const release = (): Promise<DocsRelease> =>
    Promise.resolve({ version: '0.4.2', url: 'https://r', zip: Buffer.from('z'), markdown: Buffer.from('m'), markdownFrom: 'zip' });

test('with GitHub there, the site serves the release\'s docs, in dev and on CI alike', async () => {
    for (const [allowUnreleased, ci] of [[false, true], [true, false], [true, true]]) {
        const docs = await siteDocs({ release, fromTree, allowUnreleased, ci, warn: () => assert.fail('no warning') });
        assert.deepEqual(docs, { version: '0.4.2', unreleased: false, url: 'https://r', zip: Buffer.from('z'), markdown: Buffer.from('m') });
    }
});

test('without GitHub a CI build fails, and so does `npm run build`; only `npm run dev` off CI falls back, labelled', async () => {
    await assert.rejects(siteDocs({ release: offline, fromTree, allowUnreleased: true, ci: true, warn: () => {} }),
        /Can't take the latest Fornax4j release's docs from GitHub \(fetch failed\)\..*a CI build never falls back/);
    await assert.rejects(siteDocs({ release: offline, fromTree, allowUnreleased: false, ci: false, warn: () => {} }),
        /never the working tree's\.$/);
    const warnings: string[] = [];
    const docs = await siteDocs({ release: offline, fromTree, allowUnreleased: true, ci: false, warn: (m) => warnings.push(m) });
    assert.equal(docs.unreleased, true);
    assert.equal(docs.version, 'unreleased');
    assert.match(docs.markdown.toString(), /^# Fornax4j documentation \(unreleased build/);
    assert.match(warnings.join(), /UNRELEASED BUILD/);
});

test('CI is CI=true, as GitHub Actions sets it', () => {
    assert.equal(isCi({ CI: 'true' }), true);
    assert.equal(isCi({ CI: '1' }), true);
    assert.equal(isCi({}), false);
    assert.equal(isCi({ CI: 'false' }), false);
    assert.equal(isCi({ CI: '' }), false);
});
