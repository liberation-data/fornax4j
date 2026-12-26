/**
 * The sharing spec (docs/sharing.md) states each rule once, numbered in its body, and its conformance checklist only
 * names and links those numbers, so the checklist can't say something the rules don't. This checks the shape holds:
 * every MUST or SHOULD in the body is inside a numbered rule, each rule is numbered once in its own section, and the
 * checklist lists each rule once and restates none. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';

const page = readFileSync(new URL('../content/docs/docs/sharing.md', import.meta.url), 'utf8');
const CHECKLIST = '## 11. Conformance checklist';
const AFTER = '## 12. ';
const KEYWORD = /\b(?:MUST|SHOULD)\b/;
const MARK = /<a id="rule-(\d+)-(\d+)" href="#rule-\1-\2">\*\*Rule \1\.\2\*\*<\/a> /;

type Block = { text: string; item: boolean; indent: number; covered: boolean };

/**
 * The body's paragraphs and list items, code left out, each covered when it carries a rule's mark, is an item inside a
 * covered item, or is a top-level item of a list that a covered paragraph ending in ':' introduces.
 */
const blocksOf = (body: string): Block[] => {
    const lines = body.replace(/^(\s*)```[\s\S]*?^\1```\s*$/gm, '').split('\n');
    const blocks: Block[] = [];
    let current: Block | undefined;
    let intro: Block | undefined;
    let blank = true;
    for (const line of lines) {
        const item = /^(\s*)(?:[-*]|\d+\.)\s/.exec(line);
        if (!line.trim()) {
            blank = true;
            continue;
        }
        if (/^\s*(?:#|\|)/.test(line)) {
            current = undefined;
            intro = undefined;
        } else if (item) {
            const indent = item[1].length;
            const parent = indent === 0
                ? (current?.item ? intro : current && current.text.trimEnd().endsWith(':') ? current : undefined)
                : blocks.findLast((b) => b.item && b.indent < indent);
            if (indent === 0) {
                intro = parent;
            }
            current = { text: line, item: true, indent, covered: Boolean(parent?.covered) };
            blocks.push(current);
        } else if (current && !(blank && !/^\s/.test(line))) {
            current.text += `\n${line}`;
        } else {
            current = { text: line, item: false, indent: 0, covered: false };
            intro = undefined;
            blocks.push(current);
        }
        if (MARK.test(current?.text ?? '')) {
            current!.covered = true;
        }
        blank = false;
    }
    return blocks;
};

const body = page.slice(page.indexOf('## 1. '), page.indexOf(CHECKLIST));
const checklist = page.slice(page.indexOf(CHECKLIST), page.indexOf(AFTER));

/** The rules the body numbers, in order, each with the section it sits in. */
const rules = [...body.matchAll(/^## (\d+)\.|<a id="rule-.*?<\/a> ?/gm)].reduce<{ section: string; ids: string[][] }>(
    (acc, m) => {
        if (m[1]) {
            return { ...acc, section: m[1] };
        }
        const mark = MARK.exec(m[0]);
        assert.ok(mark, `a rule's mark not in the form <a id="rule-N-M" href="#rule-N-M">**Rule N.M**</a>: ${m[0]}`);
        return { ...acc, ids: [...acc.ids, [acc.section, mark[1], mark[2]]] };
    }, { section: '', ids: [] }).ids;

test('the sharing spec\'s body numbers its rules once each, in their own sections', () => {
    assert.ok(rules.length > 20, `only ${rules.length} rules`);
    const ids = rules.map(([, s, n]) => `${s}.${n}`);
    assert.deepEqual(ids.filter((id, i) => ids.indexOf(id) !== i), [], 'a rule numbered twice');
    for (const [section, s, n] of rules) {
        assert.equal(s, section, `Rule ${s}.${n} sits in section ${section}`);
    }
});

test('every MUST and SHOULD of the sharing spec\'s body is inside a numbered rule', () => {
    const loose = blocksOf(body).filter((b) => KEYWORD.test(b.text) && !b.covered).map((b) => b.text);
    assert.deepEqual(loose, []);
});

test('the sharing spec\'s checklist links each rule once, and restates none', () => {
    const listed = [...checklist.matchAll(/^- \[Rule (\d+)\.(\d+)\]\(#rule-(\d+)-(\d+)\): [^\n]+$/gm)];
    for (const [line, s, n, as, an] of listed) {
        assert.equal(`${as}.${an}`, `${s}.${n}`, `a checklist link to another rule than it names: ${line}`);
    }
    assert.deepEqual(listed.map(([, s, n]) => `${s}.${n}`), rules.map(([, s, n]) => `${s}.${n}`),
        'the checklist lists the body\'s rules, each once, in order');
    assert.equal(checklist.split('\n').filter((l) => l.startsWith('- ')).length, listed.length, 'a checklist item that is no rule\'s link');
    for (const [line] of listed) {
        assert.doesNotMatch(line, /\b(?:MUST|SHOULD|MAY|never|only)\b/, `a checklist item restates its rule: ${line}`);
    }
});

test('every link to a rule on the sharing spec names the rule it goes to', () => {
    const ids = new Set(rules.map(([, s, n]) => `${s}-${n}`));
    for (const [link, s, n, a] of page.matchAll(/\[Rule (\d+)\.(\d+)\]\(#rule-([^)]*)\)/g)) {
        assert.equal(a, `${s}-${n}`, link);
        assert.ok(ids.has(a), `${link}: no such rule`);
    }
});
