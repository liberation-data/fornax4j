/**
 * The sharing spec (docs/sharing.md) states each rule once, numbered in its body, and its conformance checklist only
 * names and links those numbers, so the checklist can't say something the rules don't. Each check on a small fixture
 * first, then on the real page: every MUST or SHOULD in the body is inside a numbered rule, each rule is numbered once
 * in its own section, and the checklist lists each rule once and restates none. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const CHECKLIST = '## 11. Conformance checklist';
const KEYWORD = /\b(?:MUST|SHOULD)\b/;
const MARK = /<a id="rule-(\d+)-(\d+)" href="#rule-\1-\2">\*\*Rule \1\.\2\*\*<\/a> /;
const ITEM = /^(\s*)(?:[-*+]|\d+[.)])\s/;

type Block = { text: string; content: number; covered: boolean };

/** Whether a paragraph or item opens with a rule's mark. */
const opensWithMark = (line: string) => MARK.exec(line.replace(ITEM, '').trimStart())?.index === 0;

/**
 * The paragraphs and list items of Markdown, as the site's CommonMark nests them; fenced code, HTML comments and
 * admonitions' `:::` lines left out. A heading, a table row, a quote or an HTML block line is a block of its own and
 * never covered: a rule is stated in prose. A paragraph or item is covered when it opens with a rule's mark, is an item
 * inside a covered item, or is a top-level item of a list that a covered paragraph ending in ':' introduces. After a
 * blank line, a line goes on the item it is indented under, or starts a paragraph outside the list.
 */
const blocksOf = (markdown: string): Block[] => {
    const blocks: Block[] = [];
    let list: Block[] = [];
    let current: Block | undefined;
    let intro: Block | undefined;
    let blank = true;
    let fence: string | undefined;
    let comment = false;
    const end = () => {
        current = undefined;
        intro = undefined;
        list = [];
    };
    for (const line of markdown.split('\n')) {
        const opens = /^\s*(`{3,}|~{3,})/.exec(line);
        if (fence !== undefined) {
            if (opens && opens[1].startsWith(fence) && !line.trim().slice(opens[1].length).trim()) {
                fence = undefined;
            }
            continue;
        }
        if (comment) {
            comment = !line.includes('-->');
            continue;
        }
        if (opens || /^\s*(?:<!--|:::)/.test(line)) {
            fence = opens?.[1];
            comment = /^\s*<!--/.test(line) && !line.includes('-->');
            end();
            continue;
        }
        if (!line.trim()) {
            blank = true;
            continue;
        }
        const indent = /^\s*/.exec(line)![0].length;
        const item = ITEM.exec(line);
        const under = list.findLast((b) => b.content <= indent);
        // Inside a paragraph, only a bullet or "1." starts a list: "2." there is the paragraph's own text.
        const starts = blank || !current || indent < current.content || /^\s*(?:[-*+]|1[.)])\s/.test(line);
        if (/^\s*(?:#{1,6}(?:\s|$)|\||>|<\/?(?:aside|details|div|figure|p|section|table)\b)/.test(line)) {
            blocks.push({ text: line, content: 0, covered: false });
            end();
        } else if (item && starts) {
            if (!list.length) {
                intro = current?.text.trimEnd().endsWith(':') ? current : undefined;
            }
            const covered = opensWithMark(line) || Boolean((under ?? intro)?.covered);
            current = { text: line, content: item[0].length, covered };
            list.push(current);
            blocks.push(current);
        } else if (current && !blank) {
            current.text += `\n${line}`;
        } else if (under) {
            current = under;
            current.text += `\n${line}`;
        } else {
            end();
            current = { text: line, content: 0, covered: opensWithMark(line) };
            blocks.push(current);
        }
        blank = false;
    }
    return blocks;
};

/** The blocks with a MUST or SHOULD that no rule covers. */
const looseOf = (markdown: string) =>
    blocksOf(markdown).filter((b) => KEYWORD.test(b.text) && !b.covered).map((b) => b.text);

/** The rules a body numbers, in order, each as [the section it sits in, its section number, its number]. */
const rulesOf = (body: string) => [...body.matchAll(/^## (\d+)\.|<a id="rule-.*?<\/a> ?/gm)]
    .reduce<{ section: string; ids: string[][] }>((acc, m) => {
        if (m[1]) {
            return { ...acc, section: m[1] };
        }
        const mark = MARK.exec(m[0]);
        assert.ok(mark, `a rule's mark not in the form <a id="rule-N-M" href="#rule-N-M">**Rule N.M**</a>: ${m[0]}`);
        return { ...acc, ids: [...acc.ids, [acc.section, mark[1], mark[2]]] };
    }, { section: '', ids: [] }).ids;

/** What is wrong with a checklist that should link each of these rules ("2.6") once, in order, and say nothing else. */
const checklistProblemsOf = (checklist: string, rules: string[]): string[] => {
    const problems: string[] = [];
    const listed: string[] = [];
    for (const line of checklist.split('\n')) {
        if (KEYWORD.test(line)) {
            problems.push(`a MUST or SHOULD in the checklist: ${line}`);
        }
        if (!ITEM.test(line)) {
            continue;
        }
        const link = /^- \[Rule (\d+)\.(\d+)\]\(#rule-(\d+)-(\d+)\): [^\n]+$/.exec(line);
        if (!link) {
            problems.push(`a checklist item that is no rule's link: ${line}`);
        } else if (`${link[3]}.${link[4]}` !== `${link[1]}.${link[2]}`) {
            problems.push(`a checklist link to another rule than it names: ${line}`);
        } else if (/\b(?:MAY|never|only)\b/.test(line)) {
            problems.push(`a checklist item restates its rule: ${line}`);
        } else {
            listed.push(`${link[1]}.${link[2]}`);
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

test('a MUST or SHOULD is covered by a mark opening its paragraph or item, or the paragraph before its list', () => {
    assert.deepEqual(looseOf([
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
    ].join('\n')), []);
    assert.deepEqual(looseOf([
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
    ].join('\n')), ['An app MUST do this unnumbered.', '- an item that MUST hold.',
        '- a next item that SHOULD hold.']);
});

test('a MUST is covered as CommonMark nests it: by a mark opening its block, or the item it sits under', () => {
    assert.deepEqual(looseOf([
        `${mark('1.1')}A rule, as planned in`,
        '#1216, over a step',
        '2. that MUST hold.',
        '',
        `- ${mark('1.2')}An item.`,
        '',
        '  Its second paragraph SHOULD hold.',
    ].join('\n')), []);
    assert.deepEqual(looseOf([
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
    ].join('\n')), [`An app MUST do this, as in\n${mark('1.1')}a rule further on.`,
        '  An indented paragraph that MUST hold.', '- An item.\n  The item\'s own paragraph, which MUST hold.',
        '  - so this item that MUST hold starts a new one.']);
});

test('a quote, an HTML block or text after a note starts a block with no blank line; a comment is no rule', () => {
    assert.deepEqual(looseOf([
        `${mark('1.1')}A rule.`,
        '> A quote that MUST hold.',
        '',
        `${mark('1.2')}A rule.`,
        '<div>HTML that MUST hold.</div>',
        '',
        ':::note',
        `${mark('1.3')}A rule in a note.`,
        ':::',
        'Text after the note that MUST hold.',
        '',
        '<!-- an old wording: apps MUST do this',
        '     and SHOULD do that -->',
    ].join('\n')), ['> A quote that MUST hold.', '<div>HTML that MUST hold.</div>',
        'Text after the note that MUST hold.']);
});

test('a MUST in a heading or a table is loose, whatever covers the text above; one in fenced code is no rule', () => {
    assert.deepEqual(looseOf([
        `${mark('1.1')}Say these:`,
        '',
        '| State | What it MUST say |',
        '|---|---|',
        '',
        '### Apps MUST read this',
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
    ].join('\n')), ['| State | What it MUST say |', '### Apps MUST read this',
        'An app SHOULD see this after the code.']);
});

test('rules are read with the section they sit in; a mark not in the one form fails', () => {
    assert.deepEqual(rulesOf(`## 2. Two\n\n${mark('2.1')}A.\n\n## 3. Three\n\n- ${mark('2.2')}B.`),
        [['2', '2', '1'], ['3', '2', '2']]);
    assert.throws(() => rulesOf('## 2. Two\n\n<a id="rule-2-1" href="#rule-2-2">**Rule 2.1**</a> A.'));
});

test('a checklist that restates, adds, leaves out or reorders a rule fails', () => {
    const good = 'The rules, each linked.\n\n**Group**\n\n'
        + '- [Rule 1.1](#rule-1-1): formats\n- [Rule 2.1](#rule-2-1): the home\n';
    assert.deepEqual(checklistProblemsOf(good, ['1.1', '2.1']), []);
    assert.equal(checklistProblemsOf(good, ['1.1', '2.1', '2.2']).length, 1);
    assert.equal(checklistProblemsOf(good, ['2.1', '1.1']).length, 1);
    assert.equal(checklistProblemsOf(`${good}- [Rule 2.1](#rule-2-1): again\n`, ['1.1', '2.1']).length, 1);
    assert.equal(checklistProblemsOf(`${good}1. Never logs the token.\n`, ['1.1', '2.1']).length, 1);
    assert.equal(checklistProblemsOf(`${good}\nAn app MUST also do this.\n`, ['1.1', '2.1']).length, 1);
    assert.equal(checklistProblemsOf(good.replace('the home', 'never `HOME`'), ['1.1', '2.1']).length, 2);
    assert.equal(checklistProblemsOf(good.replace('(#rule-2-1)', '(#rule-2-2)'), ['1.1', '2.1']).length, 2);
});

const page = readFileSync(new URL('../content/docs/docs/sharing.md', import.meta.url), 'utf8');
const [first, list, after] = ['\n## 1. ', `\n${CHECKLIST}\n`, '\n## 12. '].map((heading) => page.indexOf(heading));
const body = page.slice(first + 1, list);
const checklist = page.slice(list + CHECKLIST.length + 1, after);
const rules = rulesOf(body);
const ids = rules.map(([, s, n]) => `${s}.${n}`);

test('the sharing spec\'s body numbers its rules once each, in their own sections', () => {
    assert.ok(first >= 0 && first < list && list < after, 'sections 1, 11 and 12 aren\'t found, in that order');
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
    const anchors = new Set(ids.map((id) => `rule-${id.replace('.', '-')}`));
    for (const [link, a] of page.matchAll(/\]\(#(rule-[^)]*)\)/g)) {
        assert.ok(anchors.has(a), `${link}: no such rule`);
    }
    for (const [link, s, n, a] of page.matchAll(/\[Rule (\d+)\.(\d+)\]\(#rule-([^)]*)\)/g)) {
        assert.equal(a, `${s}-${n}`, link);
    }
});
