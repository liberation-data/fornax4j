/**
 * The site's /docs.zip and /fornax4j-docs.md: taken from the newest release that has its docs, or FORNAX_DOCS_TAG's, on a
 * GitHub stubbed here (no network), checked against its sha256s, the one file made from the zip when the release has
 * none, and the rule that only
 * `npm run dev`, away from CI, falls back to the working tree. Run with `npm test`. Each test imports docs-release.ts
 * afresh, since it asks GitHub once per build and keeps the answer.
 */
import { afterEach, beforeEach, test } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { docsZip, fullTextOf, type Page } from './docs-markdown.ts';
import { checksumsOf, compareVersions, docsAssetsOf, isCi, newestWithDocs, siteDocs, type DocsRelease } from './docs-release.ts';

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

/** GitHub's list of releases, which the build picks from without FORNAX_DOCS_TAG. */
const LIST = 'https://api.github.com/repos/liberation-data/fornax4j/releases?per_page=100';
const tagApi = (tag: string) => `https://api.github.com/repos/liberation-data/fornax4j/releases/tags/${tag}`;
const DL = 'https://github.com/liberation-data/fornax4j/releases/download/';
/** Where GitHub's download URLs redirect to, as fetch reports a response's final URL. */
const CDN = 'https://release-assets.githubusercontent.com/github-production-release-asset/';

/** A response as fetch gives it after following redirects to `url`. */
const at = (response: Response, url: string): Response => Object.defineProperty(response, 'url', { value: url });

/** Another release in GitHub's list, beside the stub's own. */
interface Other {
    tag: string;
    files: Record<string, Buffer>;
    draft?: boolean;
    prerelease?: boolean;
}

/**
 * A GitHub whose list of releases has `tag`, with `files` attached (name to bytes), first, then `over.others`; it answers
 * the list, the release by its tag (or at `over.api`), and each asset's download (at <dl><tag>/<name>, as GitHub's), and
 * records every URL asked for.
 */
const github = (tag: string, files: Record<string, Buffer>, over: { status?: number; sizes?: Record<string, number>; dl?: string; to?: string; api?: string; others?: Other[] } = {}) => {
    const asked: { url: string; auth: boolean }[] = [];
    const dl = over.dl ?? DL;
    const releases: Other[] = [{ tag, files }, ...(over.others ?? [])];
    const json = (r: Other) => ({
        tag_name: r.tag, html_url: `https://github.com/liberation-data/fornax4j/releases/tag/${r.tag}`,
        draft: r.draft ?? false, prerelease: r.prerelease ?? false,
        assets: Object.entries(r.files).map(([name, data]) => ({ name, size: (r.tag === tag && over.sizes?.[name]) || data.length, browser_download_url: `${dl}${r.tag}/${name}` })),
    });
    globalThis.fetch = (async (input: string | URL, init?: RequestInit) => {
        const url = String(input);
        asked.push({ url, auth: !!(init?.headers as Record<string, string> | undefined)?.Authorization });
        const status = over.status ?? 200;
        if (url === LIST) {
            return new Response(JSON.stringify(releases.map(json)), { status });
        }
        const own = url === (over.api ?? tagApi(tag)) ? releases[0] : over.api ? undefined : releases.find((r) => url === tagApi(r.tag));
        if (own) {
            return new Response(JSON.stringify(json(own)), { status });
        }
        const r = releases.find((it) => url.startsWith(`${dl}${it.tag}/`));
        const name = r ? url.slice(`${dl}${r.tag}/`.length) : undefined;
        const data = r && name ? r.files[name] : undefined;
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

test('a release\'s zip is taken as it is, checked; a release without the .md (named by FORNAX_DOCS_TAG) gets one made from the zip', async () => {
    process.env.FORNAX_DOCS_TAG = 'v0.4.2';
    const r = released('0.4.2', false);
    const asked = github('v0.4.2', r.files);
    const docs = await (await load()).docsRelease();
    assert.equal(docs.version, '0.4.2');
    assert.equal(docs.url, 'https://github.com/liberation-data/fornax4j/releases/tag/v0.4.2');
    assert.deepEqual(docs.zip, r.zip);
    assert.equal(docs.markdownFrom, 'zip');
    assert.equal(docs.markdown.toString(), r.md.toString(), 'the .md made from the zip is the one a release builds');
    assert.ok(!asked.urls().some((u) => u.includes('fornax-cli')), 'only the docs and their checksums are downloaded');
    assert.equal(asked.urls().filter((u) => u === tagApi('v0.4.2')).length, 1);
});

test('FORNAX_DOCS_TAG names the release, the one docs-from-release.sh took the pages from, not GitHub\'s latest', async () => {
    process.env.FORNAX_DOCS_TAG = 'v0.4.3';
    const r = released('0.4.3', true);
    const asked = github('v0.4.3', r.files);
    const docs = await (await load()).docsRelease();
    assert.equal(docs.version, '0.4.3');
    assert.deepEqual(docs.zip, r.zip);
    assert.ok(asked.urls().includes(tagApi('v0.4.3')));
    assert.ok(!asked.urls().includes(LIST), 'never asks for the list');
});

test('a FORNAX_DOCS_TAG that is no release tag, or whose release answers as another, is refused', async () => {
    for (const tag of ['latest', '0.4.3', 'v0.4.3/../../x']) {
        process.env.FORNAX_DOCS_TAG = tag;
        const asked = github('v0.4.3', released('0.4.3', true).files);
        await assert.rejects((await load()).docsRelease(), /FORNAX_DOCS_TAG is .*, not a release tag/);
        assert.deepEqual(asked.urls(), [], `nothing asked for ${tag}`);
    }
    process.env.FORNAX_DOCS_TAG = 'v0.4.3';
    github('v0.4.2', released('0.4.2', true).files, { api: tagApi('v0.4.3') });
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
    assert.equal(asked.urls().filter((u) => u === LIST).length, 1);
});

test('a docs file whose sha256 isn\'t the release\'s, or that has none, is refused', async () => {
    process.env.FORNAX_DOCS_TAG = 'v0.4.2';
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
    process.env.FORNAX_DOCS_TAG = 'v0.4.3';
    github('v0.4.3', released('0.4.3', true, { [md]: Buffer.from(`# Fornax4j documentation\n\nFornax4j 0.4.3 (commit x) evil\n`) }).files);
    await assert.rejects((await load()).docsRelease(), /fornax4j-docs-0\.4\.3\.md's sha256/);
});

test('a release whose zip names another version, has no docs zip yet, or comes short is refused', async () => {
    process.env.FORNAX_DOCS_TAG = 'v0.4.2';
    const zip = docsZip(pages, sidebar, about('0.4.1'));
    const zipName = 'fornax4j-docs-0.4.2.zip';
    github('v0.4.2', { [zipName]: zip, [`${zipName}.sha256`]: Buffer.from(`${sha(zip)}  ${zipName}\n`) });
    await assert.rejects((await load()).docsRelease(), /fornax4j-docs-0\.4\.2\.zip's index\.json names 0\.4\.1, not 0\.4\.2/);

    process.env.FORNAX_DOCS_TAG = 'v0.4.3';
    github('v0.4.3', { 'fornax-cli-x.zip': Buffer.from('cli') });
    const later = await load();
    await assert.rejects(later.docsRelease(), (e: Error) =>
        e instanceof later.DocsReleaseError && /Fornax4j 0\.4\.3's release \(https:.*v0\.4\.3\) has no fornax4j-docs-0\.4\.3\.zip/.test(e.message));

    process.env.FORNAX_DOCS_TAG = 'v0.4.2';
    const r = released('0.4.2', false);
    github('v0.4.2', r.files, { sizes: { [zipName]: r.zip.length + 1 } });
    await assert.rejects((await load()).docsRelease(), /came as \d+ bytes; the release lists \d+/);

    github('not-a-version', r.files, { api: tagApi('v0.4.2') });
    await assert.rejects((await load()).docsRelease(), /has no version tag or page/);

    delete process.env.FORNAX_DOCS_TAG;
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
        assert.deepEqual(asked.authorized(), [LIST]);
    } finally {
        if (token === undefined) delete process.env.GITHUB_TOKEN; else process.env.GITHUB_TOKEN = token;
    }

    // An asset GitHub lists somewhere else is never fetched.
    const elsewhere = github('v0.4.3', r.files, { dl: 'https://evil.example/fornax4j/releases/download/' });
    await assert.rejects((await load()).docsRelease(), /isn't a download from https:\/\/github\.com\/liberation-data\/fornax4j\/releases\/download\//);
    assert.deepEqual(elsewhere.urls(), [LIST]);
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
    process.env.FORNAX_DOCS_TAG = 'v0.4.2';
    const r = released('0.4.2', false);
    const zipName = 'fornax4j-docs-0.4.2.zip';
    let pulled = 0;
    github('v0.4.2', r.files);
    const stubbed = globalThis.fetch;
    globalThis.fetch = (async (input: string | URL, init?: RequestInit) => {
        if (String(input) !== `${DL}v0.4.2/${zipName}`) {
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

/** A release with its docs, as an Other; `drop` leaves those files off, as before docs-assets has attached them. */
const other = (version: string, more: Partial<Other> = {}, drop: string[] = []): Other => {
    const files = { ...released(version, true).files };
    for (const name of drop) {
        delete files[name];
    }
    return { tag: `v${version}`, files, ...more };
};

test('the latest release without its docs zip yet: the one before it is taken, in one line naming both', async (t) => {
    const warn = t.mock.method(console, 'warn', () => {});
    const latest = other('0.4.9', {}, docsAssetsOf('0.4.9'));
    const r = released('0.4.8', true);
    // GitHub's list in an order of its own, an older release with its docs first: the newest by version is taken.
    const asked = github('v0.4.7', released('0.4.7', true).files, { others: [latest, { tag: 'v0.4.8', files: r.files }, other('0.3.16')] });
    const docs = await (await load()).docsRelease();
    assert.equal(docs.version, '0.4.8');
    assert.deepEqual(docs.zip, r.zip);
    assert.deepEqual(docs.markdown, r.md);
    assert.ok(!asked.urls().some((u) => u.includes('/v0.4.9/') || u.includes('/v0.4.7/')), 'only 0.4.8\'s docs are downloaded');
    assert.equal(warn.mock.callCount(), 1);
    const line = String(warn.mock.calls[0].arguments[0]);
    assert.ok(!line.includes('\n'), 'one line');
    assert.match(line, /^Fornax4j 0\.4\.9's release doesn't have its docs yet \(no fornax4j-docs-0\.4\.9\.zip, .*\), so the site's docs are Fornax4j 0\.4\.8's, the newest release that has them$/);

    // Half attached (the zip, not yet the .md): still passed over.
    warn.mock.resetCalls();
    github('v0.4.9', other('0.4.9', {}, ['fornax4j-docs-0.4.9.md', 'fornax4j-docs-0.4.9.md.sha256']).files, { others: [{ tag: 'v0.4.8', files: r.files }] });
    assert.equal((await (await load()).docsRelease()).version, '0.4.8');
    assert.match(String(warn.mock.calls[0].arguments[0]), /\(no fornax4j-docs-0\.4\.9\.md, fornax4j-docs-0\.4\.9\.md\.sha256: /);

    // Once it has them, it is taken, and nothing is said.
    warn.mock.resetCalls();
    github('v0.4.9', released('0.4.9', true).files, { others: [{ tag: 'v0.4.8', files: r.files }] });
    assert.equal((await (await load()).docsRelease()).version, '0.4.9');
    assert.equal(warn.mock.callCount(), 0);
});

test('no release with its docs: the build fails, saying so', async (t) => {
    t.mock.method(console, 'warn', () => {});
    github('v0.4.9', { SHA256SUMS: Buffer.from('') }, { others: [other('0.4.2', {}, ['fornax4j-docs-0.4.2.md']), other('0.4.8', { draft: true })] });
    const { docsRelease, DocsReleaseError } = await load();
    await assert.rejects(docsRelease(), (e: Error) => e instanceof DocsReleaseError
        && /^no published release of liberation-data\/fornax4j \(not a draft or pre-release; 2 in GitHub's list\) has its docs zip and single file/.test(e.message));
    await assert.rejects(siteDocs({ release: docsRelease, fromTree, allowUnreleased: true, ci: true, warn: () => {} }),
        (e: Error) => /^Can't take a Fornax4j release's docs from GitHub \(no published release .*has its docs zip.*a CI build never falls back/.test(e.message));
    github('v0.4.9', {}, { others: [] });
    await assert.rejects((await load()).docsRelease(), /no published release .*\(not a draft or pre-release; 1 in GitHub's list\)/);
});

test('a draft or a pre-release is never taken, nor named as passed over, even with its docs', async (t) => {
    const warn = t.mock.method(console, 'warn', () => {});
    const asked = github('v0.4.8', released('0.4.8', true).files, { others: [other('0.5.0', { draft: true }), other('0.5.0-rc.1', { prerelease: true })] });
    assert.equal((await (await load()).docsRelease()).version, '0.4.8');
    assert.equal(warn.mock.callCount(), 0);
    assert.ok(!asked.urls().some((u) => u.includes('/v0.5.0')));
});

test('FORNAX_DOCS_TAG is that release or nothing: never the list, never another release', async (t) => {
    const warn = t.mock.method(console, 'warn', () => {});
    process.env.FORNAX_DOCS_TAG = 'v0.4.9';
    const asked = github('v0.4.8', released('0.4.8', true).files, { others: [other('0.4.9', {}, docsAssetsOf('0.4.9'))] });
    await assert.rejects((await load()).docsRelease(), /Fornax4j 0\.4\.9's release \(https:.*v0\.4\.9\) has no fornax4j-docs-0\.4\.9\.zip/);
    assert.deepEqual(asked.urls(), [tagApi('v0.4.9')]);
    assert.equal(warn.mock.callCount(), 0);
    // An older release, named, is taken though a newer one has its docs.
    process.env.FORNAX_DOCS_TAG = 'v0.4.8';
    github('v0.4.9', released('0.4.9', true).files, { others: [other('0.4.8')] });
    assert.equal((await (await load()).docsRelease()).version, '0.4.8');
});

test('only a v<version> tag whose own docs files are all there, by exact name, is picked; anything else is passed by', () => {
    const rel = (tag: unknown, names: string[]) => ({ tag_name: tag, draft: false, prerelease: false, assets: names.map((name) => ({ name })) });
    const picked = newestWithDocs([
        null, 'junk', { tag_name: 'v9.0.0', assets: docsAssetsOf('9.0.0').map((name) => ({ name })) },
        rel('docs-test', docsAssetsOf('docs-test')), rel('v-docs', docsAssetsOf('-docs')), rel('2.0.0', docsAssetsOf('2.0.0')), rel(7, []),
        rel('v1.0.10', docsAssetsOf('1.0.9')),
        rel('v1.0.9', docsAssetsOf('1.0.9').map((n) => `${n}.bak`)),
        rel('v1.0.2', docsAssetsOf('1.0.2')), rel('v1.0.2', docsAssetsOf('1.0.2')),
    ]);
    assert.equal(picked.release.tag_name, 'v1.0.2');
    assert.match(picked.skipped ?? '', /^Fornax4j 1\.0\.10's release doesn't have its docs yet \(no fornax4j-docs-1\.0\.10\.zip, /);
    assert.throws(() => newestWithDocs({ message: 'Bad credentials' }), /isn't a list/);
});

test('versions in order: by number, not text; a pre-release before its release', () => {
    const sorted = ['0.4.10', '0.4.9', '0.10.0', '0.5.0-rc.1', '0.5.0', '0.5.0.1', '1.0.0', '0.4.9-rc.2', '0.4.9-rc.10'].sort(compareVersions);
    assert.deepEqual(sorted, ['0.4.9-rc.10', '0.4.9-rc.2', '0.4.9', '0.4.10', '0.5.0-rc.1', '0.5.0', '0.5.0.1', '0.10.0', '1.0.0']);
    assert.equal(compareVersions('0.4.8', '0.4.8'), 0);
    assert.throws(() => compareVersions('v0.4.8', '0.4.8'), /not a version: v0\.4\.8/);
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
        /Can't take a Fornax4j release's docs from GitHub \(fetch failed\)\..*a CI build never falls back/);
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
