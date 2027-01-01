/**
 * The docs as Markdown: each flattening rule on a small fixture, the index, index.json and the zip; then every real
 * page, which must flatten with no component, import or expression left. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
import { dirname, join, relative, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { COMPONENTS } from './docs-components.ts';
import { studioUrl } from './github.ts';
import { PACKAGES_README, STUDIO_PACKAGE } from './packages.ts';
import {
    FORMAT, FlattenError, SIDEBAR, UNRELEASED, absolute, docsZip, fixVersions, flatten, freezeProblemsOf, fullTextOf,
    fullTextOfZip, indexOf, isVersion, knownVersionsOf, manifestOf, nextLineOf, nextPagesOf, parseFrontMatter,
    releasedVersionOf, sidebarOf, unzip as unzipEntries, urlPathOf, zip, zipPathOf, type FlattenContext, type Page,
} from './docs-markdown.ts';

const URL_ = 'https://fornax4j.org/docs/guides/cli/';
const ctx = (over: Partial<FlattenContext> = {}): FlattenContext => ({
    url: URL_,
    mdx: true,
    readJson: () => ({ date: '2026-11-27', n: 3, machine: { 'llama.cpp': 'abc123' } }),
    components: { Widget: (props) => `| widget | ${String(props.id)} |` },
    ...over,
});
const page = (body: string, front = 'title: A page') => `---\n${front}\n---\n\n${body}\n`;
const body = (out: string) => out.replace(/^# .*\n\n/, '').trim();

test('front matter becomes a # title; its other keys are dropped', () => {
    const out = flatten(page('Text.', "title: 'It''s here'\ndescription: \"Said\"\nprev: false\nsidebar:\n  order: 2"), ctx());
    assert.equal(out, '# It\'s here\n\nText.\n');
    assert.deepEqual(parseFrontMatter('---\ntitle: T\ndescription: >\n  one\n  two\n---\nx').data, { title: 'T', description: 'one two' });
    assert.throws(() => flatten('No front matter.', ctx()), FlattenError);
});

test('pages go to their URL path, and to the zip at that path', () => {
    assert.equal(urlPathOf('index.mdx'), '/docs/');
    assert.equal(urlPathOf('guides/cli.md'), '/docs/guides/cli/');
    assert.equal(urlPathOf('guides/index.md'), '/docs/guides/');
    assert.equal(zipPathOf('/docs/'), 'docs/index.md');
    assert.equal(zipPathOf('/docs/guides/studio/'), 'docs/guides/studio.md');
});

test('links become absolute: site paths, anchors, relative paths and reference definitions', () => {
    assert.equal(body(flatten(page([
        '[a](/docs/models/) [b](#slots) [c](../threading/) [d](https://example.org/x) [e](/install.sh "Title")',
        '',
        '[ref]: /docs/reference/',
    ].join('\n')), ctx())), [
        '[a](https://fornax4j.org/docs/models/) [b](https://fornax4j.org/docs/guides/cli/#slots)'
            + ' [c](https://fornax4j.org/docs/guides/threading/) [d](https://example.org/x) [e](https://fornax4j.org/install.sh "Title")',
        '',
        '[ref]: https://fornax4j.org/docs/reference/',
    ].join('\n'));
    assert.equal(absolute('mailto:x@y.z', URL_), 'mailto:x@y.z');
});

test('a footnote\'s definition is text, not a link to make absolute', () => {
    assert.equal(body(flatten(page('Said.[^1]\n\n[^1]: See the guide.'), ctx())), 'Said.[^1]\n\n[^1]: See the guide.');
});

test('images the site serves are linked absolutely; one beside the page is dropped for its alt text', () => {
    assert.equal(body(flatten(page('![A kiln](/benchmarks/kiln.jpg)\n\n![Local](./local.png)'), ctx())),
        '![A kiln](https://fornax4j.org/benchmarks/kiln.jpg)\n\n*Local*');
});

test('code is kept exactly: fenced blocks, inline spans and what looks like tags, braces or links inside them', () => {
    const src = [
        'Use `List<String>` and `{x}` and `[a](/b)`.',
        '',
        '  ```java',
        '  import java.util.List;',
        '  Map<String, List<Path>> m = new HashMap<>(); // {braces} [a](/b)',
        '  ```',
    ].join('\n');
    assert.equal(body(flatten(page(src), ctx())), src);
});

test('MDX imports and comments are dropped; JSON imports feed expressions', () => {
    const out = body(flatten(page([
        "import { Tabs, TabItem } from '@astrojs/starlight/components';",
        "import data from '../../../data/benchmarks.json';",
        '',
        '{/* snippet: Index#chat */}',
        '<!-- a comment -->',
        '**Machine** ({data.date}): {data.n * 2} cores, <code>{data.machine[\'llama.cpp\']}</code>.{false && \'hidden\'}',
    ].join('\n')), ctx()));
    assert.equal(out, '**Machine** (2026-11-27): 6 cores, `abc123`.');
});

test('in .md, braces and imports are text, as the site shows them', () => {
    assert.equal(body(flatten(page('Set {x} to y.\n\nimport this'), ctx({ mdx: false }))), 'Set {x} to y.\n\nimport this');
});

test('asides, as directives and as <Aside>, become quoted blocks under their kind and title, code included', () => {
    assert.equal(body(flatten(page([
        ':::tip[Just try it]',
        'Run this:',
        '',
        '```sh',
        'fornax pull qwen3-4b',
        '```',
        ':::',
        '',
        ':::caution',
        'Careful.',
        ':::',
    ].join('\n')), ctx())), [
        '> **Tip: Just try it**',
        '>',
        '> Run this:',
        '>',
        '> ```sh',
        '> fornax pull qwen3-4b',
        '> ```',
        '',
        '> **Caution**',
        '>',
        '> Careful.',
    ].join('\n'));
    assert.equal(body(flatten(page([
        "import { Aside } from '@astrojs/starlight/components';",
        '',
        '<Aside type="note" title="On a Mac?">',
        'Nothing to install.',
        '</Aside>',
    ].join('\n')), ctx())), '> **Note: On a Mac?**\n>\n> Nothing to install.');
    assert.throws(() => flatten(page(':::warning\nx\n:::'), ctx()), /:::warning/);
    assert.throws(() => flatten(page(':::note\nx'), ctx()), /never closes/);
});

test('tabs become a bold label over each tab\'s content', () => {
    assert.equal(body(flatten(page([
        "import { Tabs, TabItem } from '@astrojs/starlight/components';",
        '',
        '<Tabs syncKey="distro">',
        '<TabItem label="Fedora">',
        '```sh',
        'sudo dnf install x',
        '```',
        '</TabItem>',
        '<TabItem label="Arch">',
        'Use pacman.',
        '</TabItem>',
        '</Tabs>',
    ].join('\n')), ctx())), '**Fedora**\n\n```sh\nsudo dnf install x\n```\n\n**Arch**\n\nUse pacman.');
});

test('steps keep their list; cards become a list of links, however they are indented', () => {
    assert.equal(body(flatten(page([
        "import { Steps, LinkCard, CardGrid, Card } from '@astrojs/starlight/components';",
        '',
        '<Steps>',
        '1. One',
        '2. Two',
        '</Steps>',
        '',
        '<CardGrid>',
        '    <LinkCard title="Getting started" description="Build it." href="/docs/getting-started/" />',
        '    <LinkCard title="Images" href="../images/" />',
        '</CardGrid>',
        '',
        '<Card title="Fast">',
        'Very.',
        '</Card>',
    ].join('\n')), ctx())), [
        '1. One',
        '2. Two',
        '',
        '- [Getting started](https://fornax4j.org/docs/getting-started/): Build it.',
        '- [Images](https://fornax4j.org/docs/guides/images/)',
        '',
        '**Fast**',
        '',
        'Very.',
    ].join('\n'));
});

test('the site\'s components render from their props, and what they render is left as it is', () => {
    assert.equal(body(flatten(page("import Widget from '../../../components/docs/Widget.astro';\n\n<Widget id=\"chat\" />"), ctx())),
        '| widget | chat |');
    assert.throws(() => flatten(page("import Widget from '../../../components/docs/Widget.astro';\n\n<Widget>x</Widget>"), ctx()),
        /self-closing/);
});

test('BackendMachines lists each backend\'s machine as the page does', () => {
    const backends = JSON.parse(readFileSync(new URL('../data/backends.json', import.meta.url), 'utf8')).backends;
    const out = body(flatten(page("import BackendMachines from '../../../components/docs/BackendMachines.astro';\n\n<BackendMachines />"),
        ctx({ components: COMPONENTS })));
    const lines = out.split('\n');
    assert.equal(lines.length, Object.keys(backends).length);
    for (const [line, b] of lines.map((l, i) => [l, Object.values<any>(backends)[i]] as const)) {
        assert.match(line, /^- \*\*[^*]+\*\* \(\d{4}-\d\d-\d\d\): /);
        assert.ok(line.includes(b.machine.cpu) && line.endsWith(`Peak memory: ${b.memoryMethod}.`));
    }
});

test('the few HTML elements the pages use become Markdown', () => {
    assert.equal(body(flatten(page([
        '<p class="lede">Plain Java, <em>on your GPU</em>, <strong>fast</strong>.</p>',
        '',
        '<a id="an-old-anchor"></a>',
        '<a href="/docs/models/">Models</a>',
        '',
        '| A | <audio controls preload="none" src="/benchmarks/a.mp3"></audio> |',
    ].join('\n')), ctx())), [
        'Plain Java, *on your GPU*, **fast**.',
        '',
        '[Models](https://fornax4j.org/docs/models/)',
        '',
        '| A | [Listen](https://fornax4j.org/benchmarks/a.mp3) |',
    ].join('\n'));
});

test('a screenshot in both themes, a pair of <img>, becomes its light image alone', () => {
    assert.equal(body(flatten(page([
        'Turn it on.',
        '',
        '<img class="dark:sl-hidden" src="/guides/a-light.webp" width="560" height="560" alt="The switch, on" />',
        '<img class="light:sl-hidden" src="/guides/a-dark.webp" width="560" height="560" alt="The switch, on" />',
        '',
        'Then restart.',
    ].join('\n')), ctx())), [
        'Turn it on.',
        '',
        '![The switch, on](https://fornax4j.org/guides/a-light.webp)',
        '',
        'Then restart.',
    ].join('\n'));
    // The dark one first, its class in a list, and a heading straight after it: the heading stays a heading.
    assert.equal(body(flatten(page([
        '<img src="/guides/a-dark.webp" class="shot light:sl-hidden" alt="The switch, on" />',
        '<img src="/guides/a-light.webp" class="shot dark:sl-hidden" alt="The switch, on" />',
        '## Then restart',
    ].join('\n')), ctx())), [
        '![The switch, on](https://fornax4j.org/guides/a-light.webp)',
        '## Then restart',
    ].join('\n'));
    // An attribute is matched by its whole name: data-src is not src, and one after a newline still counts.
    assert.equal(body(flatten(page('<img data-src="/bad.webp"\n src="/good.webp" alt="a" />'), ctx())), '![a](https://fornax4j.org/good.webp)');
});

test('what it can\'t flatten is an error, never dropped text', () => {
    const fails = (src: string, why: RegExp) => assert.throws(() => flatten(page(src), ctx()), (e: Error) => e instanceof FlattenError && why.test(e.message));
    fails('<Unknown />', /doesn't know: <Unknown/);
    fails("import { Badge } from '@astrojs/starlight/components';", /Badge/);
    fails("import Thing from '../../../components/docs/Thing.astro';", /no Markdown renderer/);
    fails("import x from 'somewhere';", /can't follow/);
    fails('export const x = 1;', /export/);
    fails('{items.map((i) => <li>{i}</li>)}', /JSX inside an expression/);
    fails('{nope.at.all}', /doesn't evaluate/);
    fails('{ {a: 1} }', /isn't text/);
    fails('<details><summary>More</summary>x</details>', /HTML the flattener doesn't know: <details>/);
    fails('```sh\nnever closed', /never closes/);
});

const pages: Page[] = [
    { path: 'docs/index.md', title: 'Introduction', description: 'What it is.', url: 'https://fornax4j.org/docs/', markdown: '# Introduction\n\nHi.\n' },
    { path: 'docs/guides/cli.md', title: 'The fornax command', description: '', url: 'https://fornax4j.org/docs/guides/cli/', markdown: '# The fornax command\n\nRun it.\n' },
    { path: 'docs/extra.md', title: 'Extra', description: 'Not in the sidebar.', url: 'https://fornax4j.org/docs/extra/', markdown: '# Extra\n' },
];
const sidebar = sidebarOf(`export const sidebar = [
    { label: 'Start here', items: [{ label: 'Introduction', link: '/docs/' }] },
    { label: 'Guides', items: [{ slug: 'docs/guides/cli', badge: { text: 'Next', variant: 'default' } }, 'docs/guides/gone'] },
]`);

test('the sidebar gives the sections and their order; a page it doesn\'t list goes under More', () => {
    assert.deepEqual(sidebar, [
        { label: 'Start here', urls: ['/docs/'] },
        { label: 'Guides', urls: ['/docs/guides/cli/', '/docs/guides/gone/'] },
    ]);
    const files = indexOf(pages, sidebar, { summary: 'Java and models.', version: '0.3.9', commit: 'c'.repeat(40) }, 'files');
    assert.match(files, /^# Fornax4j documentation\n\n> Java and models\.\n\nFornax4j 0\.3\.9, commit c{40}\./);
    assert.match(files, /## Start here\n\n- \[Introduction\]\(docs\/index\.md\) \(https:\/\/fornax4j\.org\/docs\/\): What it is\.\n\n## Guides\n\n- \[The fornax command\]\(docs\/guides\/cli\.md\) \(https:\/\/fornax4j\.org\/docs\/guides\/cli\/\)\n\n## More\n\n- \[Extra\]/);
    const llms = indexOf(pages, sidebar, { summary: 'Java and models.' }, 'urls');
    assert.match(llms, /- \[Introduction\]\(https:\/\/fornax4j\.org\/docs\/\): What it is\./);
    assert.match(llms, /llms-full\.txt/);
    const full = fullTextOf(pages, sidebar, { summary: 'Java and models.' });
    assert.ok(full.indexOf('Source: https://fornax4j.org/docs/\n\n# Introduction') < full.indexOf('Source: https://fornax4j.org/docs/guides/cli/'));
});

test('the one-file docs name their version and commit when they have one; llms-full.txt names neither', () => {
    const full = fullTextOf(pages, sidebar, { summary: 'Java and models.' });
    assert.match(full, /^# Fornax4j documentation\n\n> Java and models\.\n\nEvery page of https:\/\/fornax4j\.org\/docs\/, as Markdown\.\n/);
    const versioned = fullTextOf(pages, sidebar, { summary: 'Java and models.', version: '0.3.9', commit: 'c'.repeat(40) });
    assert.match(versioned, /\n\nEvery page of https:\/\/fornax4j\.org\/docs\/, Fornax4j 0\.3\.9 \(commit c{40}\), as Markdown\.\n/);
    assert.equal(versioned.slice(versioned.indexOf('---')), full.slice(full.indexOf('---')));
});

test('the sidebar\'s Next badges give the next release\'s pages, by slug or link, the badge\'s keys in any order', () => {
    const next = nextPagesOf(`export const sidebar = [
        { label: 'Guides', items: [
            { slug: 'docs/guides/cli', badge: { text: 'Next', variant: 'default' } },
            { badge: { variant: 'note', text: 'Next' }, label: 'Server', link: '/docs/guides/server' },
            { slug: 'docs/guides/beta', badge: { text: 'Beta', variant: 'caution' } },
            { slug: 'docs/guides/plain' },
            'docs/guides/bare',
            { slug: 'docs/guides/short', badge: 'Next' },
            { slug: 'docs/guides/new', badge: 'New' },
        ] },
    ]`);
    assert.deepEqual([...next], ['/docs/guides/cli/', '/docs/guides/server/', '/docs/guides/short/']);
    assert.throws(() => nextPagesOf("sidebar: [{ label: 'Out', badge: { text: 'Next' } }]"), /Next badge on a sidebar item with no docs slug/);
});

test('llms.txt and llms-full.txt mark the next release\'s pages, naming the latest release when known', () => {
    const next = { urls: new Set(['/docs/guides/cli/']), latest: '0.4.2' };
    const llms = indexOf(pages, sidebar, { summary: 'Java and models.' }, 'urls', next);
    assert.match(llms, /^- \[The fornax command\]\(https:\/\/fornax4j\.org\/docs\/guides\/cli\/\) \(next release\)$/m);
    assert.match(llms, /^- \[Introduction\]\(https:\/\/fornax4j\.org\/docs\/\): What it is\.$/m);
    const withDescription = indexOf(pages, sidebar, { summary: 's' }, 'urls', { urls: new Set(['/docs/']) });
    assert.match(withDescription, /^- \[Introduction\]\(https:\/\/fornax4j\.org\/docs\/\) \(next release\): What it is\.$/m);

    const full = fullTextOf(pages, sidebar, { summary: 'Java and models.' }, next);
    assert.ok(full.includes('Source: https://fornax4j.org/docs/guides/cli/\n\n# The fornax command\n\n'
        + 'Next: this page describes what\'s coming in the next release; it isn\'t in the latest release, 0.4.2.\n\nRun it.\n'));
    assert.equal(full.split('Next: ').length, 2, 'only the Next page is marked');
    assert.equal(nextLineOf(), 'Next: this page describes what\'s coming in the next release; it isn\'t in the latest release.');
    // Unmarked without Next pages, as a release's own files are.
    assert.equal(fullTextOf(pages, sidebar, { summary: 'Java and models.' }, { urls: new Set() }), fullTextOf(pages, sidebar, { summary: 'Java and models.' }));
});

test('a release\'s one file made from its zip is the one file built with it, from the zip alone', () => {
    const about = { summary: 'Java and models.', version: '0.4.2', commit: 'c'.repeat(40) };
    const z = docsZip(pages, sidebar, about);
    assert.equal(fullTextOfZip(z), fullTextOf(pages, sidebar, about));
    assert.match(fullTextOfZip(z), /Every page of https:\/\/fornax4j\.org\/docs\/, Fornax4j 0\.4\.2 \(commit c{40}\), as Markdown\./);
    assert.throws(() => fullTextOfZip(zip([{ name: 'index.md', data: Buffer.from('# x\n\n> s\n') }])), /without its index\.json and index\.md/);
    const lying = zip([
        { name: 'index.md', data: Buffer.from('# x\n\n> s\n') },
        { name: 'index.json', data: Buffer.from(JSON.stringify({ version: '0.4.2', commit: 'c', pages: [{ path: 'docs/gone.md', title: 'G', url: 'https://fornax4j.org/docs/gone/' }] })) },
    ]);
    assert.throws(() => fullTextOfZip(lying), /lists docs\/gone\.md, which it doesn't hold/);
});

test('an unreleased build says so in its first line', () => {
    const about = { summary: 's', version: UNRELEASED, commit: 'c'.repeat(40), unreleased: true };
    assert.match(fullTextOf(pages, sidebar, about), /^# Fornax4j documentation \(unreleased build: not a release's docs\)\n/);
    assert.match(indexOf(pages, sidebar, about, 'files'), /^# Fornax4j documentation \(unreleased build: not a release's docs\)\n/);
    assert.match(fullTextOf(pages, sidebar, { summary: 's' }), /^# Fornax4j documentation\n/);
});

test('a title\'s brackets and backslashes are escaped in the index lines, not in index.json', () => {
    const odd: Page[] = [{ ...pages[0], title: 'Models [beta] \\ more' }];
    const label = 'Models \\[beta\\] \\\\ more';
    assert.match(indexOf(odd, sidebar, { summary: 's', version: '1', commit: 'c' }, 'files'), new RegExp(`- \\[${label.replace(/[\\[\]]/g, '\\$&')}\\]\\(docs/index\\.md\\)`));
    assert.ok(indexOf(odd, sidebar, { summary: 's' }, 'urls').includes(`- [${label}](https://fornax4j.org/docs/)`));
    assert.equal(JSON.parse(manifestOf(odd, sidebar, '1', 'c')).pages[0].title, 'Models [beta] \\ more');
});

test('index.json: the format, version, commit and every page with its path, title and URL', () => {
    assert.deepEqual(JSON.parse(manifestOf(pages, sidebar, '0.3.9', 'c'.repeat(40))), {
        format: FORMAT,
        version: '0.3.9',
        commit: 'c'.repeat(40),
        pages: [
            { path: 'docs/index.md', title: 'Introduction', url: 'https://fornax4j.org/docs/' },
            { path: 'docs/guides/cli.md', title: 'The fornax command', url: 'https://fornax4j.org/docs/guides/cli/' },
            { path: 'docs/extra.md', title: 'Extra', url: 'https://fornax4j.org/docs/extra/' },
        ],
    });
});

/** A zip's entries as text, by name, read back with the lib's own reader. */
const unzip = (z: Buffer): Map<string, string> => new Map(unzipEntries(z).map((e) => [e.name, e.data.toString()]));

test('the zip holds index.md, index.json and each page at its path, and the same pages make the same bytes', () => {
    const about = { summary: 'Java and models.', version: '0.3.9', commit: 'c'.repeat(40) };
    const z = docsZip(pages, sidebar, about);
    const entries = unzip(z);
    assert.deepEqual([...entries.keys()], ['index.md', 'index.json', 'docs/index.md', 'docs/guides/cli.md', 'docs/extra.md']);
    assert.equal(entries.get('docs/guides/cli.md'), '# The fornax command\n\nRun it.\n');
    assert.equal(JSON.parse(entries.get('index.json')!).pages.length, 3);
    assert.deepEqual(docsZip(pages, sidebar, about), z);
});

test('a zip entry\'s name can only be a relative path inside the zip', () => {
    const data = Buffer.from('x');
    for (const name of ['', '/etc/passwd', '../x.md', 'docs/../../x.md', 'docs/./x.md', 'docs//x.md', 'docs\\x.md', 'C:x.md']) {
        assert.throws(() => zip([{ name, data }]), FlattenError, name);
    }
    assert.deepEqual([...unzip(zip([{ name: 'docs/guides/cli.md', data }])).keys()], ['docs/guides/cli.md']);
});

/** A zip's bytes with every copy of one entry name (its local and central records' own) swapped for another as long. */
const renamed = (z: Buffer, from: string, to: string): Buffer =>
    Buffer.from(z.toString('latin1').split(from).join(to), 'latin1');

test('unzip refuses an entry named outside the zip, as zip() does', () => {
    const z = zip([{ name: 'aa/x.md', data: Buffer.from('x') }, { name: 'b.md', data: Buffer.from('y') }]);
    for (const name of ['../x.md', '/aa/x.m', 'aa\\x.md']) {
        assert.throws(() => unzipEntries(renamed(z, 'aa/x.md', name)), (e: Error) => e instanceof FlattenError && /not a path for a zip entry/.test(e.message), name);
    }
});

test('unzip refuses a zip that inflates beyond its records, or past the limit in all', () => {
    const big = zip([{ name: 'a.md', data: Buffer.alloc(1_000_000) }, { name: 'b.md', data: Buffer.alloc(1_000_000) }]);
    assert.equal(unzipEntries(big).length, 2);
    assert.throws(() => unzipEntries(big, 1_500_000), (e: Error) => e instanceof FlattenError && /more than 1500000 bytes unzipped/.test(e.message));
    // The central record says 10 bytes; the data inflates to a million.
    const bomb = Buffer.from(big);
    const central = bomb.indexOf(Buffer.from([0x50, 0x4b, 0x01, 0x02]));
    bomb.writeUInt32LE(10, central + 24);
    assert.throws(() => unzipEntries(bomb), FlattenError);
});

test('a zip that isn\'t one, or is damaged, is an error rather than a partial read', () => {
    const z = zip([{ name: 'a.md', data: Buffer.from('hello hello hello') }]);
    assert.throws(() => unzipEntries(Buffer.from('not a zip')), FlattenError);
    const damaged = Buffer.from(z);
    damaged[40] ^= 0xff; // inside the deflated data
    assert.throws(() => unzipEntries(damaged));
});

test('the docs\' version is the one their org.fornax4j coordinates name, and only one', () => {
    const doc = (file: string, text: string) => ({ file, text });
    assert.equal(releasedVersionOf([
        doc('a.md', 'implementation(platform("org.fornax4j:fornax-bom:0.4.2"))'),
        doc('b.md', 'jbang org.fornax4j:fornax-cli:0.4.2`. And org.fornax4j:fornax-llama:0.4.2.'),
        doc('c.md', 'No coordinates here; <version>9.9.9</version> is not one either.'),
    ]), '0.4.2');
    assert.throws(() => releasedVersionOf([doc('a.md', 'org.fornax4j:fornax-bom:0.4.2'), doc('b.md', 'org.fornax4j:fornax-cli:0.4.1')]),
        /more than one Fornax4j version: 0\.4\.2 \(a\.md\); 0\.4\.1 \(b\.md\)/);
    assert.throws(() => releasedVersionOf([doc('a.md', 'no version')]), /name no Fornax4j version/);
    assert.throws(() => releasedVersionOf([doc('a.md', 'org.fornax4j:fornax-bom:0.4.3-SNAPSHOT')]), /not a release's version/);
    assert.ok(isVersion('0.5.0-rc.1') && !isVersion('v0.4.2') && !isVersion('0.4'));
});

test('the docs\' version: a pre-release counts, a code block\'s other numbers don\'t, and every module is read', () => {
    const doc = (file: string, text: string) => ({ file, text });
    assert.equal(releasedVersionOf([
        doc('a.md', '```kotlin\nimplementation(platform("org.fornax4j:fornax-bom:0.5.0-rc1"))\njvmTarget = "21.0.1"\n```'),
        doc('b.md', 'org.fornax4j:fornax-cli:0.5.0-rc1, as `java -version` 25.0.1 says.'),
    ]), '0.5.0-rc1');
    // The selector POM fornax-natives is at the release's version, like any module.
    assert.throws(() => releasedVersionOf([
        doc('a.md', 'org.fornax4j:fornax-bom:0.4.2'), doc('b.md', 'org.fornax4j:fornax-natives:0.4.1'),
    ]), /more than one Fornax4j version: 0\.4\.2 \(a\.md\); 0\.4\.1 \(b\.md\)/);
    // The platform natives jars (the engines', ONNX Runtime's, ffmpeg's) have a version of their own (RELEASING.md), not the release's.
    assert.equal(releasedVersionOf([
        doc('n.md', 'org.fornax4j:fornax-natives-linux-x86_64-vulkan:0.4.1'),
        doc('a.md', 'org.fornax4j:fornax-bom:0.4.2 and org.fornax4j:fornax-onnxruntime:0.4.2'),
        doc('b.md', 'org.fornax4j:fornax-onnxruntime-linux-aarch64:1.29.0-1, org.fornax4j:fornax-onnxruntime-linux-x86_64:1.29.0-1'),
        doc('c.md', 'org.fornax4j:fornax-ffmpeg-macos-aarch64:9.1-1'),
    ]), '0.4.2');
});

// The freeze's check: the docs name no release but the current one, CHANGELOG.md's top heading, except as history.
const CHANGELOG = '# Changelog\n\n## Unreleased\n\n## 0.4.6 (2026-12-20)\n\n- Six.\n\n## 0.4.5 (2026-12-19)\n\n## 0.4.4 (2026-12-17)\n\n## 0.3.8\n';
const src = (file: string, text: string) => ({ file, text });
/** The problems of one file, each without its quoted line. */
const problemsOf = (file: string, text: string, sidebar?: string): string[] =>
    freezeProblemsOf([src(file, text)], CHANGELOG, sidebar).map((p) => p.replace(/: ".*"$/, ''));

test('the released versions are CHANGELOG.md\'s X.Y.Z headings, newest first; none is an error', () => {
    assert.deepEqual(knownVersionsOf(CHANGELOG), ['0.4.6', '0.4.5', '0.4.4', '0.3.8']);
    assert.throws(() => knownVersionsOf('# Changelog\n\n## Unreleased\n'), FlattenError);
});

test('the freeze\'s check flags another release, with or without v or -SNAPSHOT, never part of a longer number', () => {
    assert.deepEqual(problemsOf('a.md', [
        'org.fornax4j:fornax-bom:0.4.6, v0.4.6, 0.4.6-SNAPSHOT and fornax4j-docs-0.4.6.zip are current.',
        'org.fornax4j:fornax-bom:0.4.5',
        'git checkout v0.4.4 && build',
        'V=0.4.5-SNAPSHOT',
        'It ends 0.3.8.',
        '127.0.4.5, 0.4.50, 10.4.5, 0.4.5.1, 2.0.4.4, 0.4.5-rc.1 and 0.4.5-M1 are other numbers; 0.4.7 is no release yet.',
        'fornax-studio_0.4.5_amd64.deb, fornax-studio-0.4.4-1.x86_64.rpm',
        '0.4.4-0.4.5',
        'compare/v0.4.4...v0.4.5 and 0.4.4..0.4.5',
    ].join('\n')), [
        'a.md:2 names 0.4.5, not 0.4.6',
        'a.md:3 names v0.4.4, not 0.4.6',
        'a.md:4 names 0.4.5-SNAPSHOT, not 0.4.6',
        'a.md:5 names 0.3.8, not 0.4.6',
        'a.md:7 names 0.4.5, not 0.4.6',
        'a.md:7 names 0.4.4, not 0.4.6',
        'a.md:8 names 0.4.4, not 0.4.6',
        'a.md:8 names 0.4.5, not 0.4.6',
        'a.md:9 names v0.4.4, not 0.4.6',
        'a.md:9 names v0.4.5, not 0.4.6',
        'a.md:9 names 0.4.4, not 0.4.6',
        'a.md:9 names 0.4.5, not 0.4.6',
    ]);
    // In a data file too.
    assert.deepEqual(problemsOf('d.json', '{\n  "version": "0.4.5"\n}'), ['d.json:2 names 0.4.5, not 0.4.6']);
});

test('history passes: each allow-phrase, any case, covers the mention it is next to', () => {
    for (const line of ['since 0.4.5', 'From 0.4.5', 'up to 0.3.8', 'until v0.4.5', 'before 0.4.4', 'after 0.4.4', 'on 0.3.8',
        '0.4.5 or later', '0.4.4 or newer', '0.3.8 Or Earlier', '0.4.5 or older', 'Studio (0.4.1 or later)']) {
        assert.deepEqual(problemsOf('a.md', `It works ${line}.`), [], line);
    }
    // Only the mention it covers: the coordinates on the same line are flagged.
    assert.deepEqual(problemsOf('a.md', 'Since 0.4.4, org.fornax4j:fornax-bom:0.4.5 has it'), ['a.md:1 names 0.4.5, not 0.4.6']);
    // A phrase that isn't next to the mention doesn't cover it.
    assert.deepEqual(problemsOf('a.md', 'since then, 0.4.5'), ['a.md:1 names 0.4.5, not 0.4.6']);
});

test('history passes: a trailing marker, .md\'s HTML comment and .mdx\'s JSX one, covers its line', () => {
    assert.deepEqual(problemsOf('a.md', 'A real run of fornax 0.3.8. <!-- version-history -->'), []);
    assert.deepEqual(problemsOf('a.mdx', 'A real run of fornax 0.3.8. {/* version-history */}'), []);
    // Each file's own: MDX can't hold an HTML comment, and .md would show the JSX one.
    assert.deepEqual(problemsOf('a.mdx', 'fornax 0.3.8 <!-- version-history -->'), ['a.mdx:1 names 0.3.8, not 0.4.6']);
    assert.deepEqual(problemsOf('a.md', 'fornax 0.3.8 {/* version-history */}'), ['a.md:1 names 0.3.8, not 0.4.6']);
    // Trailing only, and only its own line.
    assert.deepEqual(problemsOf('a.md', '<!-- version-history --> fornax 0.3.8\nfornax 0.3.8'),
        ['a.md:1 names 0.3.8, not 0.4.6', 'a.md:2 names 0.3.8, not 0.4.6']);
});

test('a marker on a line of its own covers the fenced code block just after it, and only that block', () => {
    const text = [
        'Run before 0.4.5:', //             1
        '<!-- version-history -->', //      2
        '```sh', //                         3
        'fornax --version   # 0.4.4', //    4
        '```', //                           5
        '```sh', //                         6
        'jbang org.fornax4j:fornax-cli:0.4.4', // 7
        '```', //                           8
        '<!-- version-history -->', //      9
        '', //                             10
        '```sh', //                        11
        'fornax 0.4.4', //                 12
        '```', //                          13
    ].join('\n');
    assert.deepEqual(problemsOf('a.md', text), ['a.md:7 names 0.4.4, not 0.4.6', 'a.md:12 names 0.4.4, not 0.4.6']);
    assert.deepEqual(problemsOf('a.mdx', '{/* version-history */}\n~~~\n0.4.4\n```\n0.4.5\n~~~\n0.4.5'), ['a.mdx:7 names 0.4.5, not 0.4.6']);
    // Inside a block, a marker would be published with the code.
    assert.deepEqual(problemsOf('a.md', '```sh\nfornax 0.4.4 <!-- version-history -->\n```'), [
        'a.md:2 has a version-history marker inside a code block, where it would show: put it on a line of its own just before the block',
    ]);
});

test('a line saying next with a released version is a stale Next note; a later version\'s note stays', () => {
    assert.deepEqual(problemsOf('a.md', [
        ':::note[Next: 0.4.6]', //                            1: the current release
        '(next release, 0.4.5)', //                           2: an earlier one
        'Next: 0.4.7, not out yet.', //                       3: a later one
        'NEXT time, since 0.4.4', //                          4: any case, history or not
        'onNext(0.4.6) and nextToken 0.4.6', //               5: not the word
        'From the next start: 0.4.4 <!-- version-history -->', // 6: a marker covers it
    ].join('\n')), [
        'a.md:1 is a Next note for a released version (0.4.6)',
        'a.md:2 is a Next note for a released version (0.4.5)',
        'a.md:2 names 0.4.5, not 0.4.6',
        'a.md:4 is a Next note for a released version (0.4.4)',
    ]);
    assert.deepEqual(problemsOf('d.json', '{"note": "Next: 0.4.6"}'), ['d.json:1 is a Next note for a released version (0.4.6)']);
});

test('given the sidebar, the check flags a page it still badges Next', () => {
    assert.deepEqual(problemsOf('a.md', 'fine', "export const sidebar = [{ label: 'G', items: [{ slug: 'docs/guides/cli' }] }]"), []);
    assert.deepEqual(problemsOf('a.md', 'fine', "export const sidebar = [{ label: 'G', items: [{ slug: 'docs/guides/cli', badge: 'Next' }] }]"),
        [`${SIDEBAR} still badges 1 page Next: /docs/guides/cli/`]);
});

test('the freeze\'s fix makes the previous release\'s flagged mentions current, and touches nothing else', () => {
    const before = [
        'implementation(platform("org.fornax4j:fornax-bom:0.4.5")) and v0.4.5, twice: 0.4.5', // 1: all three
        'Since 0.4.5, it streams; 0.4.5 or later.', //       2: history
        'Studio 0.4.5 <!-- version-history -->', //          3: marked
        'org.fornax4j:fornax-bom:0.4.4', //                  4: flagged, but not the previous release: by hand
        'V=0.4.5-SNAPSHOT and 127.0.4.5', //                 5
        'org.fornax4j:fornax-bom:0.4.6', //                  6: current
    ].join('\n');
    const { fixed, changes } = fixVersions([src('a.md', before), src('b.md', 'since 0.4.5'), src('d.json', '"0.4.5"')], CHANGELOG);
    assert.deepEqual(fixed, [
        src('a.md', [
            'implementation(platform("org.fornax4j:fornax-bom:0.4.6")) and v0.4.6, twice: 0.4.6',
            'Since 0.4.5, it streams; 0.4.5 or later.',
            'Studio 0.4.5 <!-- version-history -->',
            'org.fornax4j:fornax-bom:0.4.4',
            'V=0.4.6-SNAPSHOT and 127.0.4.5',
            'org.fornax4j:fornax-bom:0.4.6',
        ].join('\n')),
        src('d.json', '"0.4.6"'),
    ]);
    assert.deepEqual(changes, [
        'a.md:1: implementation(platform("org.fornax4j:fornax-bom:0.4.5")) and v0.4.5, twice: 0.4.5 -> '
            + 'implementation(platform("org.fornax4j:fornax-bom:0.4.6")) and v0.4.6, twice: 0.4.6',
        'a.md:5: V=0.4.5-SNAPSHOT and 127.0.4.5 -> V=0.4.6-SNAPSHOT and 127.0.4.5',
        'd.json:1: "0.4.5" -> "0.4.6"',
    ]);
    // What is left is what the fix can't know: the release before the previous one.
    assert.deepEqual(freezeProblemsOf(fixed, CHANGELOG).map((p) => p.replace(/: ".*"$/, '')), ['a.md:4 names 0.4.4, not 0.4.6']);
    assert.deepEqual(fixVersions([src('a.md', '0.4.5')], '## 0.4.5\n'), { fixed: [], changes: [] });
});

test('version-history markers are left out of the docs zip, its one file and llms-full.txt', () => {
    const marked = (mdx: boolean) => flatten(page([
        `A real run of fornax 0.3.8. ${mdx ? '{/* version-history */}' : '<!-- version-history -->'}`,
        '',
        mdx ? '{/* version-history */}' : '<!-- version-history -->',
        '```sh',
        'fornax 0.4.4',
        '```',
    ].join('\n')), ctx({ mdx }));
    for (const mdx of [false, true]) {
        assert.equal(body(marked(mdx)), 'A real run of fornax 0.3.8.\n\n```sh\nfornax 0.4.4\n```', mdx ? '.mdx' : '.md');
    }
    const flat: Page[] = [{ ...pages[0], markdown: marked(false) }, { ...pages[1], markdown: marked(true) }];
    const about = { summary: 'Java and models.', version: '0.4.6', commit: 'c'.repeat(40) };
    for (const out of [...unzipEntries(docsZip(flat, sidebar, about)).map((e) => e.data.toString()), fullTextOf(flat, sidebar, about),
        fullTextOf(flat, sidebar, { summary: 'Java and models.' })]) {
        assert.doesNotMatch(out, /version-history/);
    }
});

// The real docs: every page flattens, and nothing of MDX is left outside code.
const website = resolve(dirname(fileURLToPath(import.meta.url)), '../..');
const docsDir = join(website, 'src/content/docs/docs');
const files = (dir: string): string[] =>
    readdirSync(dir, { withFileTypes: true }).flatMap((e) =>
        e.isDirectory() ? files(join(dir, e.name)) : /\.mdx?$/.test(e.name) ? [join(dir, e.name)] : []);

test('StudioDownloads points at the latest release, and on Linux at the package repository\'s package and README', () => {
    const out = body(flatten(page("import StudioDownloads from '../../../components/docs/StudioDownloads.astro';\n\n<StudioDownloads />"),
        ctx({ components: COMPONENTS })));
    assert.ok(out.includes(`${studioUrl}/releases/latest`), out);
    assert.ok(out.includes(`\`${STUDIO_PACKAGE}\``) && out.endsWith(PACKAGES_README), out);
});

test('every real docs page flattens, with no component, import, expression or comment left outside code', () => {
    const all = files(docsDir);
    assert.ok(all.length > 20, `only ${all.length} docs pages`);
    for (const file of all) {
        const rel = relative(docsDir, file);
        const md = flatten(readFileSync(file, 'utf8'), {
            url: `https://fornax4j.org${urlPathOf(rel)}`,
            mdx: file.endsWith('.mdx'),
            readJson: (from) => JSON.parse(readFileSync(resolve(dirname(file), from), 'utf8')),
            components: COMPONENTS,
        });
        // Outside fenced code and inline code spans:
        const prose = md.replace(/^\s*(?:> )*(```|~~~)[\s\S]*?^\s*(?:> )*\1\s*$/gm, '').replace(/`[^`\n]+`/g, '');
        assert.doesNotMatch(prose, /<\/?[A-Z][A-Za-z]*[\s/>]/, `${rel}: a component left`);
        assert.doesNotMatch(prose, /^import\s/m, `${rel}: an import left`);
        assert.doesNotMatch(prose, /\{\/\*|<!--|:::/, `${rel}: a comment or directive left`);
        assert.doesNotMatch(prose, /\]\((?!https?:|mailto:)/, `${rel}: a link not absolute`);
        if (file.endsWith('.mdx')) {
            assert.doesNotMatch(prose, /\{[^}\n]*\}/, `${rel}: an expression left`);
        }
        assert.match(md, /^# \S/, `${rel}: no title`);
    }
});

test('the real docs are the current release\'s, CHANGELOG.md\'s top heading: no other release but as history, no stale Next note', () => {
    const dataDir = join(website, 'src/data');
    const sources = [...files(join(website, 'src/content/docs')),
        ...readdirSync(dataDir).filter((f) => f.endsWith('.json')).map((f) => join(dataDir, f))]
        .map((file) => ({ file: relative(website, file), text: readFileSync(file, 'utf8') }));
    assert.ok(sources.some((s) => s.file.endsWith('.json')));
    assert.deepEqual(freezeProblemsOf(sources, readFileSync(join(website, '..', 'CHANGELOG.md'), 'utf8')), []);
});

test('the real docs name one released version', () => {
    const all = files(docsDir).map((file) => ({ file, text: readFileSync(file, 'utf8') }));
    assert.match(releasedVersionOf(all), /^[0-9]+\.[0-9]+\.[0-9]+$/);
});

test('the real sidebar, read as text, is the one astro.config.mjs imports', async () => {
    type Item = string | { slug?: string; link?: string };
    const { sidebar: real } = (await import('../sidebar.mjs')) as { sidebar: { label: string; items: Item[] }[] };
    const urlOf = (item: Item): string => {
        const url = typeof item === 'string' ? `/${item}` : item.link ?? `/${item.slug}`;
        return url.endsWith('/') ? url : `${url}/`;
    };
    assert.deepEqual(sidebarOf(readFileSync(join(website, SIDEBAR), 'utf8')),
        real.map((s) => ({ label: s.label, urls: s.items.map(urlOf) })));
    const config = readFileSync(join(website, 'astro.config.mjs'), 'utf8');
    assert.match(config, /import \{ sidebar \} from '\.\/src\/sidebar\.mjs';/);
    assert.match(config, /^\s+sidebar$/m, 'astro.config.mjs gives Starlight the imported sidebar');
});

test('every page the real sidebar badges Next is a docs page', () => {
    const next = nextPagesOf(readFileSync(join(website, SIDEBAR), 'utf8'));
    const urls = new Set(files(docsDir).map((file) => urlPathOf(relative(docsDir, file))));
    for (const url of next) {
        assert.ok(urls.has(url), `${url} is badged Next but is no docs page`);
    }
});
