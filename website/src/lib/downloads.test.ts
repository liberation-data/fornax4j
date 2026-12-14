/**
 * The site's docs downloads: the sizes the download page shows, what it reads from the zip, and the check that fails
 * the build when a download is missing or for the wrong version. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { docsZip, fullTextOf, zip, type Page } from './docs-markdown.ts';
import { DOWNLOADS, DOWNLOAD_PAGE, checkSite, formatSize, latestOf, releasePageOf, summarizeZip } from './downloads.ts';

test('sizes read as people read them: bytes, whole KB, then MB to one place', () => {
    assert.equal(formatSize(0), '0 bytes');
    assert.equal(formatSize(999), '999 bytes');
    assert.equal(formatSize(1000), '1 KB');
    assert.equal(formatSize(24_499), '24 KB');
    assert.equal(formatSize(751_300), '751 KB');
    assert.equal(formatSize(999_499), '999 KB');
    assert.equal(formatSize(999_600), '1.0 MB');
    assert.equal(formatSize(1_250_000), '1.3 MB');
    assert.equal(formatSize(12_340_000), '12.3 MB');
    for (const bad of [-1, 1.5, Number.NaN]) {
        assert.throws(() => formatSize(bad), RangeError);
    }
});

const pages: Page[] = [
    { path: 'docs/index.md', title: 'Introduction', description: '', url: 'https://fornax4j.org/docs/', markdown: '# Introduction\n\nShort.\n' },
    { path: 'docs/guides/cli.md', title: 'The fornax command', description: '', url: 'https://fornax4j.org/docs/guides/cli/', markdown: `# The fornax command\n\n${'Run it. '.repeat(50)}\n` },
];
const sidebar = [{ label: 'Start here', urls: ['/docs/', '/docs/guides/cli/'] }];
const about = { summary: 'Java and models.', version: '0.4.2', commit: 'c'.repeat(40) };

test('the zip\'s summary: its version, page count and largest page', () => {
    assert.deepEqual(summarizeZip(docsZip(pages, sidebar, about)), { version: '0.4.2', pages: 2, largestPage: Buffer.byteLength(pages[1].markdown) });
    assert.throws(() => summarizeZip(zip([{ name: 'docs/index.md', data: Buffer.from('# x') }])), /no index\.json/);
    const lying = zip([{ name: 'index.json', data: Buffer.from(JSON.stringify({ version: '1.0.0', pages: [{ path: 'docs/gone.md' }] })) }]);
    assert.throws(() => summarizeZip(lying), /lists docs\/gone\.md, which it doesn't hold/);
});

/** A built site's downloads, as `npm run build` leaves them in dist/, with `over` replacing (or, undefined, removing) files. */
const site = (over: Record<string, Buffer | undefined> = {}) => {
    const page = `<a href="/${DOWNLOADS.single}">.</a><a href="/${DOWNLOADS.zip}">.</a><a href="/${DOWNLOADS.index}">.</a>`;
    const files: Record<string, Buffer | undefined> = {
        [DOWNLOADS.zip]: docsZip(pages, sidebar, about),
        [DOWNLOADS.single]: Buffer.from(fullTextOf(pages, sidebar, about)),
        [DOWNLOADS.index]: Buffer.from('# Fornax4j documentation\n'),
        [DOWNLOADS.full]: Buffer.from(fullTextOf(pages, sidebar, { summary: about.summary })),
        'docs/download/index.html': Buffer.from(page),
        ...over,
    };
    return (path: string) => files[path];
};

test('a built site with every download, for the latest release, passes the check', () => {
    assert.equal(DOWNLOAD_PAGE, '/docs/download/');
    assert.deepEqual(checkSite(site(), '0.4.2'), []);
});

test('the build fails when /docs.zip, the one file or another download is missing or empty', () => {
    assert.deepEqual(checkSite(site({ [DOWNLOADS.zip]: undefined }), '0.4.2'), ['docs.zip is missing']);
    assert.deepEqual(checkSite(site({ [DOWNLOADS.single]: undefined }), '0.4.2'), ['fornax4j-docs.md is missing']);
    assert.deepEqual(checkSite(site({ [DOWNLOADS.full]: Buffer.alloc(0) }), '0.4.2'), ['llms-full.txt is empty']);
    assert.deepEqual(checkSite(site({ [DOWNLOADS.index]: undefined, 'docs/download/index.html': undefined }), '0.4.2'),
        ['llms.txt is missing', 'docs/download/index.html is missing']);
});

test('the build fails when the downloads aren\'t the latest release\'s, or the page doesn\'t link one', () => {
    assert.deepEqual(checkSite(site(), '0.4.3'), ['docs.zip is for 0.4.2, not 0.4.3', 'fornax4j-docs.md doesn\'t say it is for Fornax4j 0.4.3']);
    assert.deepEqual(checkSite(site({ [DOWNLOADS.single]: Buffer.from(fullTextOf(pages, sidebar, { summary: 's' })) }), '0.4.2'),
        ['fornax4j-docs.md doesn\'t say it is for Fornax4j 0.4.2']);
    assert.deepEqual(checkSite(site({ [DOWNLOADS.zip]: Buffer.from('not a zip') }), '0.4.2'), ['docs.zip: not a zip: no end of central directory']);
    assert.deepEqual(checkSite(site({ 'docs/download/index.html': Buffer.from(`<a href="/${DOWNLOADS.zip}">`) }), '0.4.2'),
        ['docs/download/index.html doesn\'t link /fornax4j-docs.md', 'docs/download/index.html doesn\'t link /llms.txt']);
});

test('the check holds the site to the release `site` took the docs from, and never passes an unreleased build', () => {
    assert.equal(latestOf(JSON.stringify({ version: '0.4.2', unreleased: false, url: 'https://r' })), '0.4.2');
    assert.throws(() => latestOf(undefined), /no \.docs-release\.json: run `npm run downloads`/);
    assert.throws(() => latestOf(JSON.stringify({ version: 'unreleased', unreleased: true })), /an unreleased build of the working tree/);
    // A newer release than the zip served: the check names both.
    assert.deepEqual(checkSite(site(), latestOf(JSON.stringify({ version: '0.4.3', unreleased: false }))),
        ['docs.zip is for 0.4.2, not 0.4.3', 'fornax4j-docs.md doesn\'t say it is for Fornax4j 0.4.3']);
    assert.equal(releasePageOf('0.4.2'), 'https://github.com/liberation-data/fornax4j/releases/tag/v0.4.2');
});
