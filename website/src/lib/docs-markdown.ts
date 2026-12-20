/**
 * The docs as plain Markdown: each page under src/content/docs/docs/ flattened (front matter to a `# Title`, Starlight
 * and site components to text, links made absolute), and what is made from them: a release's docs zip
 * (fornax4j-docs-<version>.zip, its layout documented in RELEASING.md) and single file (.md), and the site's
 * /llms.txt and /llms-full.txt (the site's /docs.zip and /fornax4j-docs.md are the latest release's own: docs-release.ts).
 * One pipeline for all of them; scripts/docs-markdown.ts runs it. A page it can't flatten (an unknown component, JSX in
 * an expression, an import it can't resolve) is an error naming the page, never quietly dropped text.
 *
 * Pure functions of their inputs, Node's standard library only, so `npm test` covers them without the site's packages.
 */
import { crc32, deflateRawSync, inflateRawSync } from 'node:zlib';

export const SITE = 'https://fornax4j.org';
/** The zip's format, in index.json. Raised on any change that breaks a reader of the previous one (RELEASING.md). */
export const FORMAT = 1;

/** A component of the site's own, rendered as Markdown from its props. */
export type Renderer = (props: Record<string, unknown>) => string;

export interface FlattenContext {
    /** The page's canonical URL, absolute: links and anchors resolve against it. */
    url: string;
    /** .mdx: imports, components and `{expressions}` are MDX; in .md, braces are plain text (a capitalised tag is still an error: the site's Markdown would swallow it as HTML). */
    mdx: boolean;
    /** An imported .json, by its import path as the page spells it. */
    readJson: (from: string) => unknown;
    /** The site's components, by the name of the .astro file the page imports. */
    components: Record<string, Renderer>;
}

export interface Page {
    /** Where the page lives in the zip: docs/guides/cli.md. */
    path: string;
    title: string;
    description: string;
    /** Its canonical URL, as the site serves it: https://fornax4j.org/docs/guides/cli/. */
    url: string;
    markdown: string;
}

export class FlattenError extends Error {}

// ---------------------------------------------------------------------------------------------------------------------
// Pages, URLs and paths

/** A docs file's URL path: guides/cli.md is /docs/guides/cli/, index.mdx is /docs/ (Starlight's slugs, trailing slash). */
export const urlPathOf = (file: string): string => {
    const slug = file.replace(/\.mdx?$/, '').replace(/(^|\/)index$/, '');
    return slug ? `/docs/${slug}/` : '/docs/';
};

/** Where a page goes in the zip: /docs/guides/cli/ is docs/guides/cli.md, /docs/ is docs/index.md. */
export const zipPathOf = (urlPath: string): string =>
    urlPath === '/docs/' ? 'docs/index.md' : `${urlPath.replace(/^\/|\/$/g, '')}.md`;

/**
 * Front matter's top-level scalar keys (title, description, ...); nested keys and lists are skipped. A folded or
 * literal block (`>` or `|`) is joined into one line.
 */
export const parseFrontMatter = (source: string): { data: Record<string, string>; body: string } => {
    const m = /^---\r?\n([\s\S]*?)\r?\n---[ \t]*(?:\r?\n|$)/.exec(source);
    if (!m) {
        return { data: {}, body: source };
    }
    const data: Record<string, string> = {};
    const lines = m[1].split(/\r?\n/);
    for (let i = 0; i < lines.length; i++) {
        const kv = /^([A-Za-z_][\w-]*):\s*(.*)$/.exec(lines[i]);
        if (!kv) {
            continue;
        }
        let value = kv[2].trim();
        if (/^[>|][+-]?$/.test(value)) {
            const block: string[] = [];
            while (i + 1 < lines.length && (/^\s+\S/.test(lines[i + 1]) || lines[i + 1].trim() === '')) {
                block.push(lines[++i].trim());
            }
            value = block.filter(Boolean).join(' ');
        } else if (/^'.*'$/.test(value)) {
            value = value.slice(1, -1).replace(/''/g, "'");
        } else if (/^".*"$/.test(value)) {
            value = JSON.parse(value);
        }
        data[kv[1]] = value;
    }
    return { data, body: source.slice(m[0].length) };
};

/** A link's target made absolute: site paths onto fornax4j.org, `#anchor` and relative paths against the page. */
export const absolute = (target: string, pageUrl: string): string => {
    if (/^[a-z][a-z0-9+.-]*:/i.test(target)) {
        return target;
    }
    return new URL(target, target.startsWith('/') ? SITE : pageUrl).href;
};

// ---------------------------------------------------------------------------------------------------------------------
// Flattening one page

const ASIDE_TITLES: Record<string, string> = { note: 'Note', tip: 'Tip', caution: 'Caution', danger: 'Danger' };
const STARLIGHT = '@astrojs/starlight/components';
/** Starlight's components the flattener knows; any other component is an error unless the site renders it. */
const BUILT_IN = new Set(['Aside', 'Tabs', 'TabItem', 'Steps', 'CardGrid', 'Card', 'LinkCard']);

// Placeholders for what the text passes mustn't touch. NUL can't occur in a page, so they can't collide with it.
const hold = (kind: string, n: number): string => `\u0000${kind}${n}\u0000`;
const ASIDE_OPEN = '\u0001aside:';
const ASIDE_CLOSE = '\u0001/aside';

/** One page's Markdown: `# Title`, then its body with every component and expression flattened. */
export const flatten = (source: string, ctx: FlattenContext): string => {
    const { data, body } = parseFrontMatter(source);
    if (!data.title) {
        throw new FlattenError('no title in its front matter');
    }

    // Fenced code is kept exactly as written, indentation included.
    const blocks: string[] = [];
    const text: string[] = [];
    let fence: { char: string; length: number } | undefined;
    let block: string[] = [];
    for (const line of body.split(/\r?\n/)) {
        const f = /^\s*(`{3,}|~{3,})/.exec(line);
        if (!fence && f) {
            fence = { char: f[1][0], length: f[1].length };
            block = [line];
        } else if (fence) {
            block.push(line);
            const close = /^\s*(`{3,}|~{3,})\s*$/.exec(line);
            if (close && close[1][0] === fence.char && close[1].length >= fence.length) {
                text.push(hold('B', blocks.push(block.join('\n')) - 1));
                fence = undefined;
            }
        } else {
            text.push(line);
        }
    }
    if (fence) {
        throw new FlattenError('a code block that never closes');
    }
    let md = text.join('\n');

    // Comments: snippet markers and the like.
    md = md.replace(/<!--[\s\S]*?-->/g, '');
    if (ctx.mdx) {
        md = md.replace(/\{\/\*[\s\S]*?\*\/\}/g, '');
    }

    // Inline code, held so tags, braces and links inside it stay as they are.
    const spans: string[] = [];
    const holdSpan = (s: string) => hold('S', spans.push(s) - 1);
    md = md.replace(/``(?:[^`]|`(?!`))+?``/g, holdSpan).replace(/`(?:[^`\n]|\n(?![ \t]*\n))+?`/g, holdSpan);
    // Autolinks (<https://...>) aren't tags.
    md = md.replace(/<[a-z][a-z0-9+.-]*:[^\s<>]*>/gi, holdSpan);

    // Imports: JSON becomes a binding for expressions, components become renderers.
    const bindings: Record<string, unknown> = {};
    const components: Record<string, Renderer> = {};
    const builtIns = new Set<string>();
    if (ctx.mdx) {
        md = md.replace(/^import\s+([\s\S]+?)\s+from\s+(['"])(.+?)\2;?[ \t]*$/gm, (_, what: string, _q, from: string) => {
            if (from === STARLIGHT) {
                for (const name of what.replace(/[{}\s]/g, '').split(',').filter(Boolean)) {
                    if (!BUILT_IN.has(name)) {
                        throw new FlattenError(`imports ${name} from ${STARLIGHT}, which the flattener doesn't know`);
                    }
                    builtIns.add(name);
                }
            } else if (from.endsWith('.json') && /^\w+$/.test(what)) {
                bindings[what] = ctx.readJson(from);
            } else if (from.endsWith('.astro') && /^\w+$/.test(what)) {
                const name = from.replace(/^.*\//, '').replace(/\.astro$/, '');
                const render = ctx.components[name];
                if (!render) {
                    throw new FlattenError(`imports ${name}, a component with no Markdown renderer: add one for ${name} to COMPONENTS in src/lib/docs-components.ts`);
                }
                components[what] = render;
            } else {
                throw new FlattenError(`an import the flattener can't follow: import ${what} from '${from}'`);
            }
            return '';
        });
        if (/^export\s/m.test(md)) {
            throw new FlattenError('an export, which the flattener can\'t follow');
        }
    }

    const evaluate = (expr: string): unknown => {
        if (/<[A-Za-z>]/.test(expr.replace(/(['"`])(?:\\.|(?!\1)[^\\])*\1/g, ''))) {
            throw new FlattenError(`JSX inside an expression, which only a component can render: {${expr.trim().slice(0, 60)}}`);
        }
        try {
            return new Function(...Object.keys(bindings), `return (${expr});`)(...Object.values(bindings));
        } catch (e) {
            throw new FlattenError(`an expression that doesn't evaluate: {${expr.trim().slice(0, 60)}}: ${(e as Error).message}`);
        }
    };

    // Starlight's asides as directives (:::tip[Title] ... :::).
    md = md.replace(/^[ \t]*:::(\w+)(?:\[(.*)\])?[ \t]*$/gm, (_, kind: string, title?: string) => {
        if (!ASIDE_TITLES[kind]) {
            throw new FlattenError(`an aside of a kind the flattener doesn't know: :::${kind}`);
        }
        return `${ASIDE_OPEN}${ASIDE_TITLES[kind]}${title ? `: ${title}` : ''}`;
    }).replace(/^[ \t]*:::[ \t]*$/gm, ASIDE_CLOSE);

    // Components: <Name prop="..." prop={...}> ... </Name>, or self-closing.
    if (ctx.mdx) {
        const attr = String.raw`\s+[\w:-]+(?:\s*=\s*(?:"[^"]*"|'[^']*'|\{(?:[^{}]|\{[^{}]*\})*\}))?`;
        // A tag's indentation goes with it: an indented <LinkCard /> mustn't become an indented code block.
        const tag = new RegExp(String.raw`(?:^[ \t]+)?<(\/?)([A-Z][\w.]*)((?:${attr})*)\s*(\/?)>`, 'gm');
        md = md.replace(tag, (whole, closing: string, name: string, attrs: string, selfClosing: string) => {
            const props = parseProps(attrs, evaluate);
            if (components[name]) {
                if (closing || !selfClosing) {
                    throw new FlattenError(`<${name}> must be self-closing: the flattener renders it from its props alone`);
                }
                // Finished Markdown, links absolute already: held, so the passes below leave it alone.
                return `\n\n${holdSpan(components[name](props).trim())}\n\n`;
            }
            if (!builtIns.has(name)) {
                throw new FlattenError(`a component the flattener doesn't know: ${whole.trim().slice(0, 60)}`);
            }
            return builtIn(name, closing === '/', props, ctx.url);
        });
    }
    if (/<\/?[A-Z]/.test(md)) {
        const left = /<\/?[A-Z][^>\n]{0,58}/.exec(md)![0];
        throw new FlattenError(`a tag the flattener couldn't take apart: ${left}`);
    }

    // Expressions: {data.date} and the like, over the page's JSON imports.
    if (ctx.mdx) {
        md = replaceExpressions(md, (expr) => {
            const v = evaluate(expr);
            if (typeof v === 'string' || typeof v === 'number') {
                return String(v);
            }
            if (v === undefined || v === null || typeof v === 'boolean') {
                return '';
            }
            throw new FlattenError(`an expression that isn't text: {${expr.trim().slice(0, 60)}}`);
        });
    }

    md = html(md, ctx.url);
    md = links(md, ctx.url);

    // Back in: inline code, then the code blocks; then asides become block quotes, code inside them too.
    md = md.replace(/\u0000S(\d+)\u0000/g, (_, n) => spans[+n]);
    md = md.replace(/\u0000B(\d+)\u0000/g, (_, n) => blocks[+n]);
    md = quoteAsides(md);

    md = md.split('\n').map((l) => l.replace(/[ \t]+$/, '')).join('\n').replace(/\n{3,}/g, '\n\n').trim();
    return `# ${data.title}\n\n${md}\n`;
};

/** A tag's attributes: strings as written, `{...}` evaluated, a bare name as true. */
const parseProps = (attrs: string, evaluate: (expr: string) => unknown): Record<string, unknown> => {
    const props: Record<string, unknown> = {};
    const re = /([\w:-]+)(?:\s*=\s*(?:"([^"]*)"|'([^']*)'|\{((?:[^{}]|\{[^{}]*\})*)\}))?/g;
    for (const m of attrs.matchAll(re)) {
        props[m[1]] = m[2] ?? m[3] ?? (m[4] !== undefined ? evaluate(m[4]) : true);
    }
    return props;
};

/** Starlight's own components as Markdown. */
const builtIn = (name: string, closing: boolean, props: Record<string, unknown>, pageUrl: string): string => {
    const str = (k: string) => (props[k] === undefined ? '' : String(props[k]));
    switch (name) {
        case 'Aside': {
            if (closing) {
                return `\n${ASIDE_CLOSE}\n`;
            }
            const kind = str('type') || 'note';
            if (!ASIDE_TITLES[kind]) {
                throw new FlattenError(`an Aside of a type the flattener doesn't know: ${kind}`);
            }
            return `\n${ASIDE_OPEN}${ASIDE_TITLES[kind]}${props.title ? `: ${str('title')}` : ''}\n`;
        }
        case 'Tabs':
        case 'Steps':
        case 'CardGrid':
            return '';
        case 'TabItem':
        case 'Card':
            return closing ? '\n' : `\n\n**${str(name === 'TabItem' ? 'label' : 'title')}**\n\n`;
        case 'LinkCard':
            return `- [${str('title')}](${absolute(str('href'), pageUrl)})${props.description ? `: ${str('description')}` : ''}`;
        default:
            throw new FlattenError(`a component the flattener doesn't know: ${name}`);
    }
};

/** Each top-level `{...}` in the text replaced; braces inside strings and template literals don't count. */
const replaceExpressions = (md: string, replace: (expr: string) => string): string => {
    let out = '';
    let i = 0;
    while (i < md.length) {
        const open = md.indexOf('{', i);
        if (open < 0) {
            break;
        }
        let depth = 0;
        let j = open;
        let quote: string | undefined;
        for (; j < md.length; j++) {
            const c = md[j];
            if (quote) {
                if (c === '\\') {
                    j++;
                } else if (c === quote) {
                    quote = undefined;
                }
            } else if (c === '"' || c === "'" || c === '`') {
                quote = c;
            } else if (c === '{') {
                depth++;
            } else if (c === '}' && --depth === 0) {
                break;
            }
        }
        if (j >= md.length) {
            throw new FlattenError(`a { that never closes: ${md.slice(open, open + 40)}`);
        }
        out += md.slice(i, open) + replace(md.slice(open + 1, j));
        i = j + 1;
    }
    return out + md.slice(i);
};

/** The few HTML elements the pages use, as Markdown; any other is an error. */
const html = (md: string, pageUrl: string): string => {
    const attr = (attrs: string, name: string) => new RegExp(String.raw`(?:^|\s)${name}\s*=\s*"([^"]*)"`).exec(attrs)?.[1];
    md = md
        .replace(/<code>([\s\S]*?)<\/code>/g, (_, c: string) => `\`${c}\``)
        .replace(/<\/?(?:strong|b)>/g, '**')
        .replace(/<\/?(?:em|i)>/g, '*')
        .replace(/<br\s*\/?>/g, '\n')
        .replace(/<\/?p(?:\s[^>]*)?>/g, '\n')
        .replace(/<a((?:\s[^>]*)?)>([\s\S]*?)<\/a>/g, (_, attrs: string, inner: string) => {
            const href = attr(attrs, 'href');
            return href ? `[${inner}](${absolute(href, pageUrl)})` : inner;
        })
        .replace(/<(audio|video)((?:\s[^>]*)?)>(?:\s*<\/\1>)?/g, (_, kind: string, attrs: string) => {
            const src = attr(attrs, 'src');
            if (!src) {
                throw new FlattenError(`an <${kind}> with no src`);
            }
            return `[${kind === 'audio' ? 'Listen' : 'Watch'}](${absolute(src, pageUrl)})`;
        })
        // A screenshot shown in both themes is a pair of <img>, one hidden in each (Starlight's light:sl-hidden and
        // dark:sl-hidden): the light one stands for both, so the dark one, hidden in the light theme, is dropped. A dark
        // image is only ever written as half of such a pair; the blank lines it leaves are collapsed with the rest.
        .replace(/<img((?:\s[^>]*)?)\/?>/g, (_, attrs: string) => {
            const src = attr(attrs, 'src');
            if ((attr(attrs, 'class') ?? '').split(/\s+/).includes('light:sl-hidden')) {
                return '';
            }
            return src ? `![${attr(attrs, 'alt') ?? ''}](${src})` : '';
        });
    const left = /<\/?[a-z][a-z0-9]*(?=[\s/>])[^>\n]{0,50}>?/.exec(md);
    if (left) {
        throw new FlattenError(`HTML the flattener doesn't know: ${left[0]}`);
    }
    return md;
};

/**
 * Links and images made absolute. An image the site serves from public/ (a path from /) is linked on fornax4j.org;
 * one beside the page, which the site's build renames, is dropped, leaving its alt text.
 */
const links = (md: string, pageUrl: string): string =>
    md
        .replace(/(!?)\[((?:[^\[\]]|\[[^\[\]]*\])*)\]\(\s*<?([^\s)>]+)>?((?:\s+"[^"]*")?)\s*\)/g,
            (_, bang: string, label: string, target: string, title: string) => {
                if (bang && !target.startsWith('/') && !/^[a-z][a-z0-9+.-]*:/i.test(target)) {
                    return label ? `*${label}*` : '';
                }
                return `${bang}[${label}](${absolute(target, pageUrl)}${title})`;
            })
        .replace(/^([ \t]*\[(?!\^)[^\]]+\]:[ \t]*)(\S+)/gm, (_, head: string, target: string) => head + absolute(target, pageUrl));

/** Between aside markers, each line quoted, under a bold title. */
const quoteAsides = (md: string): string => {
    const out: string[] = [];
    let depth = 0;
    for (const line of md.split('\n')) {
        const trimmed = line.trim();
        if (trimmed.startsWith(ASIDE_OPEN)) {
            out.push('', `${'> '.repeat(depth)}> **${trimmed.slice(ASIDE_OPEN.length)}**`, `${'> '.repeat(depth)}>`);
            depth++;
        } else if (trimmed === ASIDE_CLOSE) {
            if (depth === 0) {
                throw new FlattenError('an aside closed that was never opened');
            }
            depth--;
            out.push('');
        } else {
            out.push(depth ? `${'> '.repeat(depth)}${line}`.replace(/ +$/, '') : line);
        }
    }
    if (depth) {
        throw new FlattenError('an aside that never closes');
    }
    // Runs of blank quoted lines become one, and those just before a quote's end go, so it reads as one block.
    return out.join('\n').replace(/^(>[ >]*)\n(?:>[ >]*\n)+/gm, '$1\n').replace(/\n(?:>[ >]*\n)+\n/g, '\n\n');
};

// ---------------------------------------------------------------------------------------------------------------------
// The sidebar, the index, llms.txt

export interface Section { label: string; urls: string[] }

/** The docs sidebar's file, relative to website/: its own, so it can come with the docs pages (#1083). */
export const SIDEBAR = 'src/sidebar.mjs';

/** Where the sidebar's array starts in its file's text: `sidebar = [`, or `sidebar: [` in a config object. */
const sidebarStart = (text: string): number => {
    const m = /\bsidebar\s*[:=]\s*\[/.exec(text);
    if (!m) {
        throw new FlattenError(`${SIDEBAR} has no sidebar`);
    }
    return m.index;
};

/**
 * The docs sidebar's sections and their pages' URL paths, in order, read from the text of src/sidebar.mjs (SIDEBAR),
 * which astro.config.mjs imports, from `sidebar = [` (or `sidebar: [`) on: `label: '...'` followed by `items`, then
 * each `link: '/docs/...'`, `slug: 'docs/...'` or bare `'docs/...'` entry. Read as text, so this pipeline needs no Astro.
 */
export const sidebarOf = (config: string): Section[] => {
    const start = sidebarStart(config);
    const sections: Section[] = [];
    const re = /label:\s*'([^']+)',\s*items|link:\s*'(\/docs\/[^']*)'|slug:\s*'(docs\/[^']*)'|'(docs\/[^']*)'/g;
    for (const m of config.slice(start).matchAll(re)) {
        if (m[1]) {
            sections.push({ label: m[1], urls: [] });
        } else if (sections.length) {
            const url = m[2] ?? `/${m[3] ?? m[4]}/`;
            sections[sections.length - 1].urls.push(url.endsWith('/') ? url : `${url}/`);
        }
    }
    return sections;
};

/**
 * The URL paths of the pages the sidebar badges Next, read from src/sidebar.mjs's text as sidebarOf reads it: an item
 * `{ slug: 'docs/...', badge: { text: 'Next', ... } }` or `badge: 'Next'` (or `link: '/docs/...'`), its keys in any order.
 */
export const nextPagesOf = (config: string): Set<string> => {
    const start = sidebarStart(config);
    const urls = new Set<string>();
    // `badge: { text: 'Next', ... }`, or Starlight's shorthand, `badge: 'Next'`.
    for (const m of config.slice(start).matchAll(/\{([^{}]*)badge:\s*(?:\{([^{}]*)\}|'([^']*)')([^{}]*)\}/g)) {
        if (!(m[3] === 'Next' || (m[2] !== undefined && /\btext:\s*'Next'/.test(m[2])))) {
            continue;
        }
        const item = m[1] + m[4];
        const target = /slug:\s*'(docs\/[^']*)'/.exec(item)?.[1] ?? /link:\s*'(\/docs\/[^']*)'/.exec(item)?.[1];
        if (!target) {
            throw new FlattenError(`a Next badge on a sidebar item with no docs slug or link: {${item.trim()}}`);
        }
        const url = target.startsWith('/') ? target : `/${target}`;
        urls.add(url.endsWith('/') ? url : `${url}/`);
    }
    return urls;
};

/** The pages grouped by the sidebar's sections, in its order; a page it doesn't list goes under "More". */
export const grouped = (pages: Page[], sidebar: Section[]): { label: string; pages: Page[] }[] => {
    const byPath = new Map(pages.map((p) => [new URL(p.url).pathname, p]));
    const placed = new Set<Page>();
    const groups = sidebar.map((s) => ({
        label: s.label,
        pages: s.urls.flatMap((u) => {
            const p = byPath.get(u);
            if (p && !placed.has(p)) {
                placed.add(p);
                return [p];
            }
            return [];
        }),
    }));
    const rest = pages.filter((p) => !placed.has(p)).sort((a, b) => a.path.localeCompare(b.path));
    return [...groups, { label: 'More', pages: rest }].filter((g) => g.pages.length);
};

/** A link label's text with the characters that would end or break the link escaped. */
const labelOf = (title: string): string => title.replace(/[\\[\]]/g, '\\$&');

export interface About {
    /** The site's one-line description, astro.config.mjs's. */
    summary: string;
    version?: string;
    commit?: string;
    /**
     * Built from the working tree, not taken from a release: `npm run dev` when GitHub can't be reached. The first line
     * says so, and version is UNRELEASED.
     */
    unreleased?: boolean;
}

/** The version an unreleased build's zip names in its index.json, in place of a release's. */
export const UNRELEASED = 'unreleased';

/** The first line of the index and of the one file; an unreleased build says it is one. */
const titleOf = (about: About): string =>
    `# Fornax4j documentation${about.unreleased ? ' (unreleased build: not a release\'s docs)' : ''}`;

/**
 * The pages the sidebar badges Next: what the next release brings, which the latest release (`latest`, when known)
 * doesn't have. llms.txt and llms-full.txt, which are the site's current pages, mark them (nextPagesOf).
 */
export interface NextPages {
    /** Their URL paths: /docs/guides/cli/. */
    urls: Set<string>;
    latest?: string;
}

/** The line under a Next page's title in llms-full.txt. */
export const nextLineOf = (latest?: string): string =>
    `Next: this page describes what's coming in the next release; it isn't in the latest release${latest ? `, ${latest}` : ''}.`;

const isNext = (p: Page, next?: NextPages): boolean => !!next?.urls.has(new URL(p.url).pathname);

/**
 * The index of every page, in the llms.txt convention: a title, a summary as a quote, then a section per sidebar group
 * with a line per page. For the zip (index.md), each line links the page's file and names its URL; for the site
 * (llms.txt), it links the URL.
 */
export const indexOf = (pages: Page[], sidebar: Section[], about: About, linkTo: 'files' | 'urls', next?: NextPages): string => {
    const out = [titleOf(about), '', `> ${about.summary}`, ''];
    if (about.version) {
        out.push(`Fornax4j ${about.version}${about.commit ? `, commit ${about.commit}` : ''}. Each page is in Markdown, at`
            + ' the path given, and on the web at the URL beside it.', '');
    } else {
        out.push(`Every page as Markdown, one after another: ${SITE}/llms-full.txt. For a release's docs, pinned to its`
            + ' version, take fornax4j-docs-<version>.zip from its GitHub release:'
            + ' https://github.com/liberation-data/fornax4j/releases', '');
    }
    for (const g of grouped(pages, sidebar)) {
        out.push(`## ${g.label}`, '');
        for (const p of g.pages) {
            const link = linkTo === 'files' ? `- [${labelOf(p.title)}](${p.path}) (${p.url})` : `- [${labelOf(p.title)}](${p.url})`;
            const line = isNext(p, next) ? `${link} (next release)` : link;
            out.push(p.description ? `${line}: ${p.description}` : line);
        }
        out.push('');
    }
    return out.join('\n');
};

/**
 * Every page in one file, in sidebar order, each under its URL: llms-full.txt (the site's current pages, the Next ones
 * marked under their title), and with a version (and its commit) fornax4j-docs-<version>.md on a release, which names
 * it in its head.
 */
export const fullTextOf = (pages: Page[], sidebar: Section[], about: About, next?: NextPages): string => {
    const of = about.version ? `, Fornax4j ${about.version}${about.commit ? ` (commit ${about.commit})` : ''}` : '';
    const out = [titleOf(about), '', `> ${about.summary}`, '', `Every page of ${SITE}/docs/${of}, as Markdown.`, ''];
    for (const p of grouped(pages, sidebar).flatMap((g) => g.pages)) {
        let md = p.markdown.trimEnd();
        if (isNext(p, next)) {
            const [title, ...body] = md.split('\n');
            md = [title, '', nextLineOf(next!.latest), ...body].join('\n');
        }
        out.push('---', '', `Source: ${p.url}`, '', md, '');
    }
    return out.join('\n');
};

/** index.json: what a reader of the zip relies on (RELEASING.md). */
export const manifestOf = (pages: Page[], sidebar: Section[], version: string, commit: string): string =>
    `${JSON.stringify({
        format: FORMAT,
        version,
        commit,
        pages: grouped(pages, sidebar).flatMap((g) => g.pages).map((p) => ({ path: p.path, title: p.title, url: p.url })),
    }, null, 2)}\n`;

// ---------------------------------------------------------------------------------------------------------------------
// The zip

/** A relative path of plain segments, or an error: nothing a reader's unzip could write outside its folder. */
const entryPath = (name: string): string => {
    if (!name || name.split('/').some((s) => s === '' || s === '.' || s === '..') || /[\\:\u0000]/.test(name)) {
        throw new FlattenError(`not a path for a zip entry: ${JSON.stringify(name)}`);
    }
    return name;
};

/** The most unzip() inflates from one zip, all entries together: a docs zip holds a few MB. */
export const MAX_UNZIPPED = 100_000_000;

/**
 * A zip of the given files, deflated, in the order given. Every entry is dated 1980-01-01, so the same files make
 * the same bytes, and the same sha256.
 */
export const zip = (files: { name: string; data: Buffer }[]): Buffer => {
    const DATE = (0 << 9) | (1 << 5) | 1; // 1980-01-01, DOS format
    const locals: Buffer[] = [];
    const centrals: Buffer[] = [];
    let offset = 0;
    for (const f of files) {
        entryPath(f.name);
        const name = Buffer.from(f.name, 'utf8');
        const deflated = deflateRawSync(f.data, { level: 9 });
        const crc = crc32(f.data);
        const local = Buffer.alloc(30);
        local.writeUInt32LE(0x04034b50, 0);
        local.writeUInt16LE(20, 4);
        local.writeUInt16LE(0x0800, 6); // names are UTF-8
        local.writeUInt16LE(8, 8); // deflate
        local.writeUInt16LE(0, 10);
        local.writeUInt16LE(DATE, 12);
        local.writeUInt32LE(crc, 14);
        local.writeUInt32LE(deflated.length, 18);
        local.writeUInt32LE(f.data.length, 22);
        local.writeUInt16LE(name.length, 26);
        local.writeUInt16LE(0, 28);
        const central = Buffer.alloc(46);
        central.writeUInt32LE(0x02014b50, 0);
        central.writeUInt16LE(0x0314, 4); // made on Unix, zip 2.0
        central.writeUInt16LE(20, 6);
        central.writeUInt16LE(0x0800, 8);
        central.writeUInt16LE(8, 10);
        central.writeUInt16LE(0, 12);
        central.writeUInt16LE(DATE, 14);
        central.writeUInt32LE(crc, 16);
        central.writeUInt32LE(deflated.length, 20);
        central.writeUInt32LE(f.data.length, 24);
        central.writeUInt16LE(name.length, 28);
        central.writeUInt32LE((0o100644 << 16) >>> 0, 38); // a regular file, rw-r--r--
        central.writeUInt32LE(offset, 42);
        locals.push(local, name, deflated);
        centrals.push(central, name);
        offset += local.length + name.length + deflated.length;
    }
    const size = centrals.reduce((n, b) => n + b.length, 0);
    const end = Buffer.alloc(22);
    end.writeUInt32LE(0x06054b50, 0);
    end.writeUInt16LE(files.length, 8);
    end.writeUInt16LE(files.length, 10);
    end.writeUInt32LE(size, 12);
    end.writeUInt32LE(offset, 16);
    return Buffer.concat([...locals, ...centrals, end]);
};

/**
 * A zip's entries, in order, read back through its central directory: what zip() writes (stored or deflated entries,
 * no zip64, each named a relative path inside the zip). Anything else is an error, never a partial read, and so is an
 * entry that inflates past its recorded length or entries past `limit` bytes in all.
 */
export const unzip = (z: Buffer, limit = MAX_UNZIPPED): { name: string; data: Buffer }[] => {
    const end = z.lastIndexOf(Buffer.from([0x50, 0x4b, 0x05, 0x06]));
    if (end < 0 || end + 22 > z.length) {
        throw new FlattenError('not a zip: no end of central directory');
    }
    const count = z.readUInt16LE(end + 10);
    let at = z.readUInt32LE(end + 16);
    const out: { name: string; data: Buffer }[] = [];
    let total = 0;
    for (let i = 0; i < count; i++) {
        if (at + 46 > end || z.readUInt32LE(at) !== 0x02014b50) {
            throw new FlattenError(`not a zip: entry ${i} has no central directory record`);
        }
        const method = z.readUInt16LE(at + 10);
        const size = z.readUInt32LE(at + 20);
        const length = z.readUInt32LE(at + 24);
        const nameLength = z.readUInt16LE(at + 28);
        const local = z.readUInt32LE(at + 42);
        const name = entryPath(z.subarray(at + 46, at + 46 + nameLength).toString('utf8'));
        total += length;
        if (total > limit) {
            throw new FlattenError(`not a docs zip: more than ${limit} bytes unzipped`);
        }
        if (local + 30 > z.length || z.readUInt32LE(local) !== 0x04034b50) {
            throw new FlattenError(`not a zip: ${name} has no local header`);
        }
        const start = local + 30 + z.readUInt16LE(local + 26) + z.readUInt16LE(local + 28);
        const raw = z.subarray(start, start + size);
        if (method !== 0 && method !== 8) {
            throw new FlattenError(`${name}: compression method ${method}, not stored or deflated`);
        }
        let data: Buffer;
        try {
            // Never more than the record says: a zip bomb stops there.
            data = method === 8 ? inflateRawSync(raw, { maxOutputLength: Math.max(length, 1) }) : Buffer.from(raw);
        } catch (e) {
            throw new FlattenError(`${name}: it doesn't inflate to the zip's recorded ${length} bytes (${(e as Error).message})`);
        }
        if (data.length !== length || crc32(data) !== z.readUInt32LE(at + 16)) {
            throw new FlattenError(`${name}: its length or CRC doesn't match the zip's record`);
        }
        out.push({ name, data });
        at += 46 + nameLength + z.readUInt16LE(at + 30) + z.readUInt16LE(at + 32);
    }
    return out;
};

/** The docs zip's files: index.md, index.json, then each page at its path. */
export const docsZip = (pages: Page[], sidebar: Section[], about: About & { version: string; commit: string }): Buffer =>
    zip([
        { name: 'index.md', data: Buffer.from(indexOf(pages, sidebar, about, 'files')) },
        { name: 'index.json', data: Buffer.from(manifestOf(pages, sidebar, about.version, about.commit)) },
        ...grouped(pages, sidebar).flatMap((g) => g.pages).map((p) => ({ name: p.path, data: Buffer.from(p.markdown) })),
    ]);

/**
 * A release's one file, made from its docs zip, for a release that attached no fornax4j-docs-<version>.md (0.4.2 and
 * earlier): its pages in index.json's order, under the summary its index.md quotes, flattened as fullTextOf flattens
 * them, so it holds exactly that release's docs.
 */
export const fullTextOfZip = (z: Buffer): string => {
    const entries = new Map(unzip(z).map((e) => [e.name, e.data.toString('utf8')]));
    const manifest = entries.get('index.json');
    const index = entries.get('index.md');
    if (!manifest || !index) {
        throw new FlattenError('a docs zip without its index.json and index.md');
    }
    const { version, commit, pages } = JSON.parse(manifest) as { version: string; commit: string; pages: { path: string; title: string; url: string }[] };
    const summary = /^> (.*)$/m.exec(index)?.[1];
    if (!summary || typeof version !== 'string' || !Array.isArray(pages)) {
        throw new FlattenError('a docs zip whose index.json or index.md is not as RELEASING.md describes');
    }
    const held: Page[] = pages.map((p) => {
        const markdown = entries.get(p.path);
        if (markdown === undefined) {
            throw new FlattenError(`the docs zip's index.json lists ${p.path}, which it doesn't hold`);
        }
        return { path: p.path, title: p.title, description: '', url: p.url, markdown };
    });
    const order = [{ label: '', urls: held.map((p) => new URL(p.url).pathname) }];
    return fullTextOf(held, order, { summary, version, commit });
};

// ---------------------------------------------------------------------------------------------------------------------
// The version the docs name

const VERSION = /^[0-9]+\.[0-9]+\.[0-9]+([.-][0-9A-Za-z.-]+)?$/;

/** Whether a string is a release's version (0.4.2, 0.5.0-rc.1): what a release tag carries, without its v. */
export const isVersion = (v: string): boolean => VERSION.test(v);

/**
 * The Fornax4j release the docs pages document: the version in every `org.fornax4j:fornax-<module>:<version>` they
 * name, which a release's freeze (RELEASING.md step 1) sets to the release's, so its tag's docs, the ones the site
 * serves (scripts/docs-from-release.sh), name it. The platform natives jars (fornax-natives-<platform>,
 * fornax-onnxruntime-<os>-<arch>, fornax-ffmpeg-<os>-<arch>) are left out: they have a version of their own
 * (RELEASING.md). The selector POM fornax-natives is at the release's. Docs naming no version, two versions, or a
 * -SNAPSHOT are an error naming the pages: `npm test` runs it over the real docs, so a half-done freeze fails, and
 * `docs-markdown.ts coordinates` prints it: the release workflow fails unless it is the release's version, and
 * docs-from-release.sh warns unless a tag's docs name the tag's. The site's /docs.zip and /fornax4j-docs.md don't use
 * it: they are the latest release's own, labelled by that release (docs-release.ts).
 */
export const releasedVersionOf = (sources: { file: string; text: string }[]): string => {
    const found = new Map<string, Set<string>>();
    for (const { file, text } of sources) {
        for (const m of text.matchAll(/\borg\.fornax4j:fornax-(?!(?:natives|onnxruntime|ffmpeg)-)[a-z0-9_-]+:([0-9][0-9A-Za-z.-]*[0-9A-Za-z])/g)) {
            found.set(m[1], (found.get(m[1]) ?? new Set()).add(file));
        }
    }
    const where = [...found].map(([v, files]) => `${v} (${[...files].join(', ')})`).join('; ');
    if (found.size !== 1) {
        throw new FlattenError(found.size ? `the docs name more than one Fornax4j version: ${where}` : 'the docs name no Fornax4j version (org.fornax4j:fornax-<module>:<version>)');
    }
    const [version] = found.keys();
    if (!isVersion(version) || /SNAPSHOT/i.test(version)) {
        throw new FlattenError(`the docs name ${version}, not a release's version: ${where}`);
    }
    return version;
};

// ---------------------------------------------------------------------------------------------------------------------
// The freeze: the docs are the release's

/** A file the freeze checks: a docs page (.md, .mdx) or a data file (src/data/*.json), by its path and text. */
export interface Source { file: string; text: string }

/**
 * Fornax4j's released versions, newest first: CHANGELOG.md's `## X.Y.Z` headings. The first is the current release,
 * which the freeze (RELEASING.md step 1, `scripts/changelog.sh release`) writes; the second the one before it.
 */
export const knownVersionsOf = (changelog: string): string[] => {
    const versions = [...changelog.matchAll(/^## ([0-9]+\.[0-9]+\.[0-9]+)(?=\s|$)/gm)].map((m) => m[1]);
    if (!versions.length) {
        throw new FlattenError('CHANGELOG.md has no release heading (## X.Y.Z)');
    }
    return versions;
};

/** A line's trailing marker that says it is history, by file kind; a .json file can't carry one. */
const MARKERS: Record<string, RegExp> = {
    md: /<!--\s*version-history\s*-->\s*$/,
    // An HTML comment is a syntax error in MDX.
    mdx: /\{\/\*\s*version-history\s*\*\/\}\s*$/,
};
const ANY_MARKER = /<!--\s*version-history\s*-->|\{\/\*\s*version-history\s*\*\/\}/;
// What makes a mention history: "since 0.4.3" (or from, up to, until, before, after, on), "0.4.3 or later" (or newer,
// earlier, older).
const HISTORY_BEFORE = /\b(?:since|from|up to|until|before|after|on)\s+$/i;
const HISTORY_AFTER = /^\s+or\s+(?:later|newer|earlier|older)\b/i;

interface Mention { file: string; line: number; at: number; text: string; version: string; marked: boolean; allowed: boolean; next: boolean }

/**
 * Every mention of a released version in the sources, line by line: 0.4.3, v0.4.3 or 0.4.3-SNAPSHOT, in a file name
 * too (fornax-studio_0.4.3_amd64.deb) and a range (v0.4.2...v0.4.3), never part of a longer number (127.0.4.3, 0.4.30) or a pre-release (0.4.3-rc.1). `allowed` when an allow-phrase covers it; `marked` when a marker covers its line:
 * the line's own trailing marker, or a marker on a line of its own just before a fenced code block, which covers that
 * block. `next` is whether its line says next, any case. A marker inside a fenced code block is an error: the code is
 * published as written, so the marker would show.
 */
const mentionsOf = (sources: Source[], versions: string[]): { mentions: Mention[]; problems: string[] } => {
    const alternatives = [...versions].sort((a, b) => b.length - a.length).map((v) => v.replace(/\./g, '\\.')).join('|');
    // A file name's _ or - around it doesn't make it part of something longer (fornax-studio_0.4.4_amd64.deb,
    // 0.4.3-0.4.4), nor a range's .. (v0.4.3...v0.4.4); a number's digit and dot before it (127.0.4.4) and a
    // pre-release's suffix (0.5.0-rc.1) do: that is another version.
    const re = new RegExp(String.raw`(?<![A-Za-z0-9]|[0-9]\.)v?(${alternatives})(?:-SNAPSHOT)?(?![A-Za-z0-9]|\.[0-9]|-(?:rc|alpha|beta|m)\.?[0-9])`, 'gi');
    const mentions: Mention[] = [];
    const problems: string[] = [];
    for (const { file, text } of sources) {
        const marker = MARKERS[file.replace(/^.*\./, '')];
        let fence: { char: string; length: number } | undefined;
        let covered = false; // the fenced block a marker covers
        let pending = false; // the line before was a marker of its own
        text.split(/\r?\n/).forEach((line, i) => {
            const f = /^\s*(`{3,}|~{3,})/.exec(line);
            const opens = !fence && f !== null;
            if (opens) {
                fence = { char: f[1][0], length: f[1].length };
                covered = pending;
            } else if (fence && ANY_MARKER.test(line)) {
                problems.push(`${file}:${i + 1} has a version-history marker inside a code block, where it would show: `
                    + 'put it on a line of its own just before the block');
            }
            const marked = marker !== undefined && marker.test(line);
            const coveredLine = (fence !== undefined && covered) || marked;
            const next = /\bnext\b/i.test(line);
            for (const m of line.matchAll(re)) {
                const at = m.index!;
                mentions.push({
                    file, line: i + 1, at, text: m[0], version: m[1], next, marked: coveredLine,
                    allowed: HISTORY_BEFORE.test(line.slice(0, at)) || HISTORY_AFTER.test(line.slice(at + m[0].length)),
                });
            }
            pending = marked && line.trim().replace(marker!, '') === '';
            if (fence && !opens) {
                const close = /^\s*(`{3,}|~{3,})\s*$/.exec(line);
                if (close && close[1][0] === fence.char && close[1].length >= fence.length) {
                    fence = undefined;
                    covered = false;
                }
            }
        });
    }
    return { mentions, problems };
};

const quoted = (line: string): string => {
    const t = line.trim();
    return JSON.stringify(t.length > 100 ? `${t.slice(0, 97)}...` : t);
};

/**
 * What keeps the docs from being the current release's (CHANGELOG.md's top heading), each naming its file and line:
 *  - a docs page or data file names another released version (CHANGELOG.md's headings), unless the mention is history:
 *    "since 0.4.3" (from, up to, until, before, after, on), "0.4.3 or later" (newer, earlier, older), or its line ends in
 *    a version-history marker (`<!-- version-history -->` in .md, `{/* version-history *\/}` in .mdx), or a marker on a
 *    line of its own covers the fenced code block just after it;
 *  - a line says next, any case, with a released version, unless a marker covers it: a "Next: 0.4.6" note its release
 *    has made stale;
 *  - with the sidebar's text, a page it still badges Next.
 * `npm test` runs it over the real docs, without the sidebar (between releases main's sidebar badges the next one's
 * pages); `docs-markdown.ts version` runs it with the sidebar, at the freeze and in the release workflow.
 */
export const freezeProblemsOf = (sources: Source[], changelog: string, sidebar?: string): string[] => {
    const [current] = knownVersionsOf(changelog);
    const { mentions, problems } = mentionsOf(sources, knownVersionsOf(changelog));
    const lines = new Map(sources.map((s) => [s.file, s.text.split(/\r?\n/)]));
    const said = new Set<string>();
    for (const m of mentions) {
        const where = `${m.file}:${m.line}`;
        const line = lines.get(m.file)![m.line - 1];
        if (m.next && !m.marked && !said.has(where)) {
            said.add(where);
            problems.push(`${where} is a Next note for a released version (${m.text}): ${quoted(line)}`);
        }
        if (m.version !== current && !m.marked && !m.allowed) {
            problems.push(`${where} names ${m.text}, not ${current}: ${quoted(line)}`);
        }
    }
    if (sidebar !== undefined) {
        const next = [...nextPagesOf(sidebar)];
        if (next.length) {
            problems.push(`${SIDEBAR} still badges ${next.length} page${next.length > 1 ? 's' : ''} Next: ${next.join(', ')}`);
        }
    }
    return problems;
};

/**
 * The freeze's fix: each mention freezeProblemsOf flags that names the previous release (CHANGELOG.md's second
 * heading) made the current one, keeping its v and -SNAPSHOT, and nothing else: a history line ("since 0.4.5") and any
 * other version are left as they are. Returns the sources changed, and each change by file and line, old and new.
 */
export const fixVersions = (sources: Source[], changelog: string): { fixed: Source[]; changes: string[] } => {
    const [current, previous] = knownVersionsOf(changelog);
    if (previous === undefined) {
        return { fixed: [], changes: [] };
    }
    const { mentions } = mentionsOf(sources, [current, previous]);
    const fixed: Source[] = [];
    const changes: string[] = [];
    for (const source of sources) {
        const lines = source.text.split('\n');
        const stale = mentions.filter((m) => m.file === source.file && m.version === previous && !m.marked && !m.allowed);
        // From the end of each line, so the earlier mentions' offsets hold.
        for (const m of [...stale].sort((a, b) => b.line - a.line || b.at - a.at)) {
            const old = lines[m.line - 1];
            const text = m.text.replace(m.version, current);
            lines[m.line - 1] = old.slice(0, m.at) + text + old.slice(m.at + m.text.length);
        }
        for (const n of [...new Set(stale.map((m) => m.line))].sort((a, b) => a - b)) {
            changes.push(`${source.file}:${n}: ${source.text.split('\n')[n - 1].trim()} -> ${lines[n - 1].trim()}`);
        }
        if (stale.length) {
            fixed.push({ file: source.file, text: lines.join('\n') });
        }
    }
    return { fixed, changes };
};
