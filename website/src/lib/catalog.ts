/**
 * The model catalogue as the site uses it: src/data/catalog.json (written from ModelCatalog by ./gradlew syncCatalog)
 * and what the landing page's "What runs on Fornax4j" and the Models page do with it. Pure functions of the data, so
 * `npm test` covers them; the pages' scripts and templates call them.
 */

export interface Segment { id: string; label: string; count: number }
/** The native engine that runs a model (`id` as the catalogue spells it, `name` for people) and the module that binds it. */
export interface Engine { id: string; name: string; module: string }
export interface Model {
    id: string;
    aliases: string[];
    title: string;
    kind: string;
    engine: Engine;
    line: string;
    capabilities: string[];
    segments: string[];
    featured: boolean;
    gated: boolean;
    license: { name: string | null; note: string | null };
    /** The model's own sampling where a chat sets none, for free text only (MedGemma's frequency penalty); absent for none. */
    chatDefaults?: { frequencyPenalty?: number };
    hf: { repo: string; revision: string };
    files: { role: string; repo: string; file: string; revision: string; bytes: number }[];
    downloadBytes: number;
    memory: { bytes: number; basis: 'measured' | 'estimate'; note: string };
}
export interface Catalog { segments: Segment[]; featured: string[]; models: Model[] }

/** The segments with models in them, in the catalogue's order: an empty one (no model declares tools yet) isn't offered. */
export const shownSegments = (c: Catalog): Segment[] => c.segments.filter((s) => s.count > 0);

/** The segment that is every model, first in the trait control on the landing page and the Models page. */
export const ALL = 'all';

/** The trait control's segments: All (every model), then the shown ones. */
export const traitSegments = (c: Catalog): Segment[] => [{ id: ALL, label: 'All', count: c.models.length }, ...shownSegments(c)];

/** The featured models a segment has, in the featured order, at most `n`: what the landing page shows without a search. */
export const featuredIn = (c: Catalog, segment: string, n = 6): Model[] =>
    c.featured.map((id) => c.models.find((m) => m.id === id))
        .filter((m): m is Model => !!m && (segment === ALL || m.segments.includes(segment))).slice(0, n);

/**
 * A segment's models in the order the landing page offers them: its featured ones in the featured order, then the
 * rest in the catalogue's. The page renders them all and shows `showcase`'s pick. For All, the featured ones are taken
 * a segment at a time, each segment's next in turn (a chat model, a tools one, a vision one, an image one…), so its six
 * cards show every kind rather than the first six chat models.
 */
export const rankedIn = (c: Catalog, segment: string): Model[] => {
    if (segment === ALL) return rankedAll(c);
    const inIt = c.models.filter((m) => m.segments.includes(segment));
    const featured = featuredIn(c, segment, Infinity);
    return [...featured, ...inIt.filter((m) => !featured.includes(m))];
};

const rankedAll = (c: Catalog): Model[] => {
    const queues = shownSegments(c).map((s) => featuredIn(c, s.id, Infinity));
    const taken = new Set<Model>();
    while (queues.some((q) => q.length)) {
        for (const q of queues) {
            while (q.length && taken.has(q[0])) q.shift();
            const next = q.shift();
            if (next) taken.add(next);
        }
    }
    // a featured model in no shown segment still comes before the rest
    const featured = [...taken, ...featuredIn(c, ALL, Infinity).filter((m) => !taken.has(m))];
    return [...featured, ...c.models.filter((m) => !featured.includes(m))];
};

/**
 * Which of a panel's cards (in `rankedIn`'s order) the landing page shows for a search: with no words, the featured
 * ones, at most `n`; with words, the first `n` that have them all, featured or not. `matched` counts every match.
 */
export const showcase = (cards: { featured: boolean; text: string }[], query: string, n = 6): { shown: number[]; matched: number } => {
    const searching = query.trim() !== '';
    const hits = cards.map((c, i) => ((searching ? hasWords(c.text, query) : c.featured) ? i : -1)).filter((i) => i >= 0);
    return { shown: hits.slice(0, n), matched: searching ? hits.length : cards.length };
};

/**
 * The landing page's "See all" link for a segment (`label` lower case; All's is empty) and a search: to the Models page
 * with the segment (none for All) and the words, counting `matched`, the segment's matches (every kind's, for All).
 */
export const seeAll = (segment: string, label: string, matched: number, query: string): { href: string; text: string } => {
    const q = query.trim();
    const to = new URLSearchParams();
    if (segment !== ALL) to.set('trait', segment);
    if (q) to.set('q', q);
    const what = `${label ? `${label} ` : ''}${matched === 1 ? 'model' : 'models'}`;
    return { href: `/docs/models/${to.size ? `?${to}` : ''}`, text: q ? `See all ${matched} ${what} matching “${q}”` : `See all ${matched} ${what}` };
};

/** The catalogue model with this id; one that isn't there throws, so a page that names it fails to build. */
export const modelById = (c: Catalog, id: string): Model => {
    const m = c.models.find((x) => x.id === id);
    if (!m) throw new Error(`no model "${id}" in catalog.json`);
    return m;
};

/** Bytes as the Hub shows them (decimal): "640 MB", "2.5 GB", "63 GB". */
export const formatBytes = (b: number): string => {
    if (b >= 1e9) return `${(b / 1e9).toFixed(b >= 1e10 ? 0 : 1)} GB`;
    if (b >= 1e6) return `${Math.round(b / 1e6)} MB`;
    return `${Math.max(1, Math.round(b / 1e3))} kB`;
};

/** Memory to run, saying whether it was measured or estimated: "≈ 3.0 GB" or "3.6 GB". */
export const formatMemory = (m: Model['memory']): string => `${m.basis === 'estimate' ? '≈ ' : ''}${formatBytes(m.bytes)}`;

const LICENSES: Record<string, string> = {
    'apache-2.0': 'Apache-2.0',
    mit: 'MIT',
    'cc-by-nc-4.0': 'CC BY-NC 4.0',
    'health-ai-developer-foundations': 'HAI-DEF terms',
    'ocria-1-license': 'OCRia-1 license',
    'ltx-2.x-community-license-agreement': 'LTX-2 Community License',
};

/** A license's name for people; "License not stated" where the repo states none. */
export const licenseLabel = (name: string | null): string => (name ? LICENSES[name] ?? name : 'License not stated');

/** The download-size bands the Models page filters by. */
export const SIZE_BANDS = [
    { id: 'small', label: 'Under 2 GB', max: 2e9 },
    { id: 'medium', label: '2–8 GB', max: 8e9 },
    { id: 'large', label: '8–24 GB', max: 24e9 },
    { id: 'huge', label: 'Over 24 GB', max: Infinity },
] as const;

export const sizeBand = (bytes: number): string => SIZE_BANDS.find((b) => bytes < b.max)!.id;

/** Trait names for people, from the wire spelling. */
const TRAITS: Record<string, string> = {
    chat: 'Chat', vision: 'Vision', audio_input: 'Hears audio', tools: 'Tools', generic_tools: 'Generic tools', thinking: 'Thinking',
    embedding: 'Embeddings', rerank: 'Rerank', transcription: 'Transcription', word_times: 'Word times', language: 'Language', speech: 'Speech', image: 'Image', image_edit: 'Image edit',
    video: 'Video', song: 'Song', stems: 'Stems', detection: 'Detection', segmentation: 'Segmentation', ocr: 'OCR', translation: 'Translation',
};
export const traitLabel = (wire: string): string => TRAITS[wire] ?? wire;

/** The capabilities any model declares, in the catalogue's order: the Models page's trait chips (none until declared). */
export const declaredTraits = (c: Catalog): string[] => [...new Set(c.models.flatMap((m) => m.capabilities))];

/** The guide that shows how to use a model of each kind. */
const GUIDES: Record<string, string> = {
    chat: 'language-models', vision: 'vision', embedding: 'embeddings', rerank: 'embeddings', speech: 'speech', transcription: 'speech-to-text', image: 'images', song: 'songs',
    video: 'video', detection: 'detection', segmentation: 'detection', vad: 'speech-to-text',
};
export const guideFor = (kind: string): string => `/docs/guides/${GUIDES[kind] ?? 'models'}/`;

/** What the Models page filters by: a segment (or all), words, traits (all of them), size bands and licenses (any). */
export interface Filter { segment?: string; query?: string; traits?: string[]; sizes?: string[]; licenses?: string[] }

/** What a filter looks at in a model: the page keeps these on each entry's data attributes. */
export interface Facets { segments: string[]; capabilities: string[]; size: string; license: string; text: string }

/** The text a search looks in: id, other names, title, line, kind, traits, engine, module and repo. */
export const searchText = (m: Model): string =>
    [m.id, ...m.aliases, m.title, m.line, m.kind, ...m.segments, ...m.capabilities.map(traitLabel), m.engine.id, m.engine.name, m.engine.module, m.hf.repo]
        .join(' ').toLowerCase();

/** Every word of `query` is in `text` (lower case): a search's rule, on the Models page and the landing page. */
export const hasWords = (text: string, query: string): boolean =>
    query.toLowerCase().split(/\s+/).filter(Boolean).every((w) => text.includes(w));

export const facets = (m: Model): Facets => ({
    segments: m.segments, capabilities: m.capabilities, size: sizeBand(m.downloadBytes), license: m.license.name ?? 'none', text: searchText(m),
});

/**
 * The Models page's trait and search from its URL (?trait=vision&q=qwen), as the landing page's "See all" links and its
 * search send them: a trait the page doesn't offer is all of them.
 */
export const filterFromUrl = (search: string, traits: Iterable<string>): { segment: string; query: string } => {
    const params = new URLSearchParams(search);
    const trait = params.get('trait') ?? '';
    return { segment: new Set(traits).has(trait) ? trait : ALL, query: params.get('q') ?? '' };
};

export const matches = (m: Facets, f: Filter): boolean => {
    if (f.segment && f.segment !== ALL && !m.segments.includes(f.segment)) return false;
    if (!hasWords(m.text, f.query ?? '')) return false;
    if (f.traits?.length && !f.traits.every((t) => m.capabilities.includes(t))) return false;
    if (f.sizes?.length && !f.sizes.includes(m.size)) return false;
    if (f.licenses?.length && !f.licenses.includes(m.license)) return false;
    return true;
};

/**
 * The strip's page dots, one per screenful: `cards` cards, `perPage` to a screen. Each page's dot is `active` (the
 * page in focus), `near` (a card of it is in view) or `off` (none is).
 */
export const pageCount = (cards: number, perPage: number): number => Math.max(1, Math.ceil(cards / Math.max(1, perPage)));

export const dotStates = (pages: number, perPage: number, active: number, visibleCards: Iterable<number>): ('active' | 'near' | 'off')[] => {
    const near = new Set([...visibleCards].map((i) => Math.floor(i / Math.max(1, perPage))));
    return Array.from({ length: pages }, (_, p) => (p === active ? 'active' : near.has(p) ? 'near' : 'off'));
};

/**
 * The page in focus at scroll offset `left` of `max`, with screens `step` wide: the nearest page, and the last at the
 * end, since the last page's cards may not fill a screen.
 */
export const activePage = (left: number, max: number, step: number, pages: number): number => {
    if (pages <= 1 || step <= 0) return 0;
    if (left >= max - 2) return pages - 1;
    return Math.min(pages - 1, Math.max(0, Math.round(left / step)));
};
