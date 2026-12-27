/**
 * The sharing spec (docs/sharing.md) states each rule once, numbered in its body, and its conformance checklist only
 * names and links those numbers, so the checklist can't say something the rules don't. Each check on a small fixture
 * first, then on the real page: every MUST or SHOULD in the body is inside a numbered rule, each rule is numbered once
 * in its own section, and the checklist lists each rule once and restates none. Run with `npm test`.
 *
 * The Markdown is read by the parser that renders the site, Sätteri, as Astro and Starlight set it up for docs pages,
 * so the test sees the same paragraphs, lists, quotes, tables, HTML and asides a reader does, and never splits blocks
 * itself.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { pathToFileURL } from 'node:url';

/** A Markdown syntax tree node (mdast), as much of it as the checks read. */
type Node = {
    type: string;
    value?: string;
    url?: string;
    depth?: number;
    children?: Node[];
    position?: { start: { offset: number }; end: { offset: number } };
};

/** Markdown and its top-level blocks, or a run of them. */
type Part = { source: string; nodes: Node[] };

// The very copy of Sätteri that renders the site: the one Astro's Markdown processor resolves, found through astro,
// which package.json declares. Astro's processor turns GFM on and Starlight turns directives (its `:::note` asides) on.
const fromAstro = createRequire(createRequire(import.meta.url).resolve('astro'));
const satteri = await import(pathToFileURL(
    createRequire(fromAstro.resolve('@astrojs/markdown-satteri')).resolve('satteri')).href);
const FEATURES = { features: { gfm: true, directive: true } };

const CHECKLIST = '11. Conformance checklist';
const KEYWORD = /\b(?:MUST|SHOULD)\b/;
const MARK = /^<a id="rule-(\d+)-(\d+)" href="#rule-\1-\2">\*\*Rule \1\.\2\*\*<\/a> /;

const parse = (source: string): Part => ({ source, nodes: satteri.markdownToMdast(source, FEATURES).children });

const sourceOf = (source: string, node: Node) => source.slice(node.position!.start.offset, node.position!.end.offset);

/**
 * A node's text: text, inline code, and HTML as written less its comments, which a reader never sees. A comment ends as
 * a browser ends it: `<!-->` and `<!--->` are whole comments, and `--!>` closes one as `-->` does. HTML that leaves a
 * comment open fails: a browser hides the blocks after it, which the parser reads as text.
 */
const textOf = (node: Node): string => {
    if (node.type !== 'html') {
        return node.type === 'text' || node.type === 'inlineCode' ? node.value!
            : (node.children ?? []).map(textOf).join('');
    }
    const text = node.value!.replace(/<!--(?:-?>|[\s\S]*?--!?>)/g, '');
    assert.ok(!text.includes('<!--'), `a comment left open, hiding what follows it: ${node.value}`);
    return text;
};

/** Whether a node is a paragraph that opens with a rule's mark. */
const opensWithMark = (source: string, node: Node | undefined) =>
    node?.type === 'paragraph' && MARK.test(sourceOf(source, node));

/** Every node of a part, depth first in document order, with its parent. */
function* walk(nodes: Node[], parent?: Node): Generator<[Node, Node | undefined]> {
    for (const node of nodes) {
        yield [node, parent];
        yield* walk(node.children ?? [], node);
    }
}

/**
 * The blocks with a MUST or SHOULD that no rule covers, as their source. A paragraph is covered when it opens with a
 * rule's mark, sits in an item whose first paragraph does, or sits in a list that such a paragraph ending in ':'
 * introduces. A heading, a table, a quote or an HTML block is never covered: a rule is stated in prose. Code and HTML
 * comments are no text; an aside's content is read like the page's.
 */
const looseOf = ({ source, nodes }: Part): string[] => {
    const loose: string[] = [];
    const visit = (node: Node, covered: boolean) => {
        if (node.type === 'code' || node.type === 'yaml') {
            return;
        }
        if (['paragraph', 'heading', 'table', 'blockquote', 'html'].includes(node.type)) {
            const prose = node.type === 'paragraph' && (covered || opensWithMark(source, node));
            if (!prose && KEYWORD.test(textOf(node))) {
                loose.push(sourceOf(source, node));
            }
            return;
        }
        const inside = covered || (node.type === 'listItem' && opensWithMark(source, node.children?.[0]));
        let intro = false;
        for (const child of node.children ?? []) {
            visit(child, inside || (child.type === 'list' && intro));
            intro = child.type === 'paragraph' && (inside || opensWithMark(source, child))
                && sourceOf(source, child).trimEnd().endsWith(':');
        }
    };
    visit({ type: 'root', children: nodes }, false);
    return loose;
};

/**
 * The rules a part numbers, in order, each as [the section it sits in, its section number, its number]. A rule's
 * anchor that doesn't open a paragraph in the one form of a mark fails.
 */
const rulesOf = ({ source, nodes }: Part): string[][] => {
    const rules: string[][] = [];
    let section = '';
    for (const [node, parent] of walk(nodes)) {
        if (node.type === 'heading' && node.depth === 2) {
            section = /^(\d+)\./.exec(textOf(node))?.[1] ?? '';
        } else if (node.type === 'html' && /\bid="rule-/.test(textOf(node))) {
            const mark = parent?.type === 'paragraph' && parent.children![0] === node
                ? MARK.exec(sourceOf(source, parent)) : null;
            assert.ok(mark, `a rule's mark not opening its paragraph as <a id="rule-N-M" href="#rule-N-M">**Rule N.M**</a>: `
                + (parent ? sourceOf(source, parent) : node.value));
            rules.push([section, mark[1], mark[2]]);
        }
    }
    return rules;
};

/** What is wrong with a checklist that should link each of these rules ("2.6") once, in order, and say nothing else. */
const checklistProblemsOf = ({ source, nodes }: Part, rules: string[]): string[] => {
    const problems: string[] = [];
    const listed: string[] = [];
    for (const node of nodes) {
        for (const block of node.type === 'list' ? node.children! : [node]) {
            const text = sourceOf(source, block);
            if (KEYWORD.test(textOf(block))) {
                problems.push(`a MUST or SHOULD in the checklist: ${text}`);
            }
            if (block.type !== 'listItem') {
                continue;
            }
            const link = /^- \[Rule (\d+)\.(\d+)\]\(#rule-(\d+)-(\d+)\): [^\n]+$/.exec(text);
            if (!link) {
                problems.push(`a checklist item that is no rule's link: ${text}`);
            } else if (`${link[3]}.${link[4]}` !== `${link[1]}.${link[2]}`) {
                problems.push(`a checklist link to another rule than it names: ${text}`);
            } else if (/\b(?:MAY|never|only)\b/.test(text)) {
                problems.push(`a checklist item restates its rule: ${text}`);
            } else {
                listed.push(`${link[1]}.${link[2]}`);
            }
        }
    }
    if (listed.join() !== rules.join()) {
        problems.push(`the checklist lists ${listed.join(' ')}, not the body's ${rules.join(' ')} once each in order`);
    }
    return problems;
};

const mark = (id: string) => {
    const anchor = `rule-${id.replace('.', '-')}`;
    return `<a id="${anchor}" href="#${anchor}">**Rule ${id}**</a> `;
};
const looseIn = (lines: string[]) => looseOf(parse(lines.join('\n')));

test('a MUST or SHOULD is covered by a mark opening its paragraph or item, or the paragraph before its list', () => {
    assert.deepEqual(looseIn([
        `${mark('1.1')}An app MUST do this,`,
        'and SHOULD do that.',
        '',
        `${mark('1.2')}An app MUST:`,
        '',
        '1. step one, which MUST hold;',
        '   - with a sub-item that SHOULD hold.',
        '',
        `- ${mark('1.3')}An item that MUST hold,`,
        '  over two lines that SHOULD read as one.',
    ]), []);
    assert.deepEqual(looseIn([
        `${mark('1.1')}A rule.`,
        'Its paragraph goes on.',
        '',
        'An app MUST do this unnumbered.',
        '',
        `${mark('1.2')}A rule that introduces nothing.`,
        '',
        '- an item that MUST hold.',
        '',
        `- ${mark('1.3')}A rule as an item.`,
        '- a next item that SHOULD hold.',
    ]), ['An app MUST do this unnumbered.', 'an item that MUST hold.', 'a next item that SHOULD hold.']);
});

test('a MUST is covered as CommonMark nests it: by a mark opening its block, or the item it sits under', () => {
    assert.deepEqual(looseIn([
        `${mark('1.1')}A rule, as planned in`,
        '#1216, over a step',
        '2. that MUST hold.',
        '',
        `- ${mark('1.2')}An item.`,
        '',
        '  Its second paragraph SHOULD hold.',
    ]), []);
    assert.deepEqual(looseIn([
        'An app MUST do this, as in',
        `${mark('1.1')}a rule further on.`,
        '',
        `${mark('1.2')}A rule.`,
        '',
        '  An indented paragraph that MUST hold.',
        '',
        '- An item.',
        `  - ${mark('1.3')}A sub-item.`,
        '',
        '  The item\'s own paragraph, which MUST hold.',
        '',
        `- ${mark('1.4')}A covered item.`,
        '',
        'A paragraph ends that list.',
        '',
        '  - so this item that MUST hold starts a new one.',
    ]), [`An app MUST do this, as in\n${mark('1.1')}a rule further on.`, 'An indented paragraph that MUST hold.',
        'The item\'s own paragraph, which MUST hold.', 'so this item that MUST hold starts a new one.']);
});

test('a quote, an HTML block or text after a note starts a block with no blank line; a comment is no rule', () => {
    assert.deepEqual(looseIn([
        `${mark('1.1')}A rule.`,
        '> A quote that MUST hold.',
        '',
        `${mark('1.2')}A rule.`,
        '<div>HTML that MUST hold.</div>',
        '',
        ':::note',
        `${mark('1.3')}A rule in a note, which MUST hold.`,
        'An aside\'s own text that MUST hold.',
        ':::',
        'Text after the note that MUST hold.',
        '',
        '<!-- an old wording: apps MUST do this',
        '     and SHOULD do that -->',
        '',
        '<!-- a note --> An app MUST see text after a comment on its line.',
        '',
        '> <p>A quoted HTML block that MUST hold.</p>',
        '',
        '<!--> An app MUST see text after an empty comment. <!-- a note -->',
        '',
        '<!-- a note --!> An app MUST see text after a comment closed so. -->',
    ]), ['> A quote that MUST hold.', '<div>HTML that MUST hold.</div>', 'Text after the note that MUST hold.',
        '<!-- a note --> An app MUST see text after a comment on its line.',
        '> <p>A quoted HTML block that MUST hold.</p>',
        '<!--> An app MUST see text after an empty comment. <!-- a note -->',
        '<!-- a note --!> An app MUST see text after a comment closed so. -->']);
    assert.deepEqual(looseIn([':::note', 'An aside that MUST hold.', ':::']), ['An aside that MUST hold.']);
});

test('a MUST in a heading or a table is loose, whatever covers the text above; one in fenced code is no rule', () => {
    assert.deepEqual(looseIn([
        `${mark('1.1')}Say these:`,
        '',
        '| State | What it MUST say |',
        '|---|---|',
        '',
        '### Apps MUST read this',
        '',
        `- ${mark('1.2')}An item with a table:`,
        '',
        '  | Then | It SHOULD say |',
        '  |---|---|',
        '',
        '  ```text',
        '  MUST, in code',
        '  ```',
        '',
        '~~~',
        'SHOULD, in code',
        '```',
        'still code: a fence closes only with its own kind',
        '~~~',
        '',
        'An app SHOULD see this after the code.',
    ]), ['| State | What it MUST say |\n|---|---|', '### Apps MUST read this', '| Then | It SHOULD say |\n  |---|---|',
        'An app SHOULD see this after the code.']);
});

test('rules are read with the section they sit in; a mark not in the one form, or not opening a paragraph, fails', () => {
    assert.deepEqual(rulesOf(parse(`## 2. Two\n\n${mark('2.1')}A.\n\n## 3. Three\n\n- ${mark('2.2')}B.`)),
        [['2', '2', '1'], ['3', '2', '2']]);
    assert.deepEqual(rulesOf(parse(`## 2. Two\n\n\`\`\`\n${mark('2.1')}A.\n\`\`\``)), []);
    assert.deepEqual(rulesOf(parse(`## 2. Two\n\n<!-- ${mark('2.1')}A rule taken out. -->\n\nText <!-- ${mark('2.2')} -->.`)), []);
    assert.throws(() => rulesOf(parse(`## 2. Two\n\n<div>\n<!-- old\n\n${mark('2.1')}A.\n\n--></div>`)));
    assert.throws(() => rulesOf(parse('## 2. Two\n\n<a id="rule-2-1" href="#rule-2-2">**Rule 2.1**</a> A.')));
    assert.throws(() => rulesOf(parse(`## 2. Two\n\nAs in ${mark('2.1')}A.`)));
    assert.throws(() => rulesOf(parse(`## 2. Two\n\n| ${mark('2.1')}A. |\n|---|`)));
});

test('a checklist that restates, adds, leaves out or reorders a rule fails', () => {
    const good = 'The rules, each linked.\n\n**Group**\n\n'
        + '- [Rule 1.1](#rule-1-1): formats\n- [Rule 2.1](#rule-2-1): the home\n';
    const problems = (markdown: string, rules = ['1.1', '2.1']) => checklistProblemsOf(parse(markdown), rules);
    assert.deepEqual(problems(good), []);
    assert.equal(problems(good, ['1.1', '2.1', '2.2']).length, 1);
    assert.equal(problems(good, ['2.1', '1.1']).length, 1);
    assert.equal(problems(`${good}- [Rule 2.1](#rule-2-1): again\n`).length, 1);
    assert.equal(problems(`${good}1. Never logs the token.\n`).length, 1);
    assert.equal(problems(`${good}  - [Rule 2.2](#rule-2-2): nested under another\n`).length, 2);
    assert.equal(problems(`${good}\nAn app MUST also do this.\n`).length, 1);
    assert.equal(problems(`${good}\n<p>An app MUST also do this.</p>\n`).length, 1);
    assert.equal(problems(good.replace('the home', 'never `HOME`')).length, 2);
    assert.equal(problems(good.replace('(#rule-2-1)', '(#rule-2-2)')).length, 2);
});

// A deploy builds the latest release's docs (scripts/docs-from-release.sh exports FORNAX_DOCS_TAG), and a release from
// before the spec has no such page: its checks wait for the release that has it. Anywhere else the page must be there.
const PAGE = new URL('../content/docs/docs/sharing.md', import.meta.url);
const release = process.env.FORNAX_DOCS_TAG;
if (!existsSync(PAGE) && release) {
    test('the sharing spec\'s page', { skip: `the docs of ${release} have no sharing spec yet` }, () => {});
} else {
    const page = parse(readFileSync(PAGE, 'utf8'));
    const headings = page.nodes.filter((n) => n.type === 'heading' && n.depth === 2).map(textOf);
    const [first, list, after] = [/^1\. /, CHECKLIST, /^12\. /]
        .map((h) => page.nodes.findIndex((n) => n.type === 'heading' && n.depth === 2
            && (typeof h === 'string' ? textOf(n) === h : h.test(textOf(n)))));
    const body: Part = { source: page.source, nodes: page.nodes.slice(first, list) };
    const checklist: Part = { source: page.source, nodes: page.nodes.slice(list + 1, after) };
    const rules = rulesOf(body);
    const ids = rules.map(([, s, n]) => `${s}.${n}`);

    test('the sharing spec\'s body numbers its rules once each, in their own sections', () => {
        assert.ok(first >= 0 && first < list && list < after, `sections 1, 11 and 12 aren't found, in that order: ${headings}`);
        assert.ok(rules.length > 20, `only ${rules.length} rules`);
        assert.deepEqual(ids.filter((id, i) => ids.indexOf(id) !== i), [], 'a rule numbered twice');
        for (const [section, s, n] of rules) {
            assert.equal(s, section, `Rule ${s}.${n} sits in section ${section}`);
        }
    });

    test('every MUST and SHOULD of the sharing spec\'s body is inside a numbered rule', () => {
        assert.deepEqual(looseOf(body), []);
    });

    test('the sharing spec\'s checklist links each rule once, in order, and restates none', () => {
        assert.deepEqual(checklistProblemsOf(checklist, ids), []);
    });

    test('every link to a rule on the sharing spec goes to a rule there, and one that names a rule names that one', () => {
        const anchors = new Set(ids.map((id) => `#rule-${id.replace('.', '-')}`));
        for (const [link] of walk(page.nodes)) {
            if (link.type !== 'link') {
                continue;
            }
            if (link.url!.startsWith('#rule-')) {
                assert.ok(anchors.has(link.url!), `${sourceOf(page.source, link)}: no such rule`);
            }
            const named = /^Rule (\d+)\.(\d+)$/.exec(textOf(link));
            if (named) {
                assert.equal(link.url, `#rule-${named[1]}-${named[2]}`, sourceOf(page.source, link));
            }
        }
    });
}
