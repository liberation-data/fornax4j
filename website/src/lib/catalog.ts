/**
 * The model catalogue as the site uses it: src/data/catalog.json (written from ModelCatalog by ./gradlew syncCatalog)
 * and what the landing page's "What runs on Fornax4j" and the Models page do with it. Pure functions of the data, so
 * `npm test` covers them; the pages' scripts and templates call them.
 */

export interface Segment { id: string; label: string; count: number }
export interface Model {
    id: string;
    aliases: string[];
    title: string;
    kind: string;
    engine: string;
    line: string;
    capabilities: string[];
    segments: string[];
    featured: boolean;
    gated: boolean;
    license: { name: string | null; note: string | null };
    hf: { repo: string; revision: string };
    files: { role: string; repo: string; file: string; revision: string; bytes: number }[];
    downloadBytes: number;
    memory: { bytes: number; basis: 'measured' | 'estimate'; note: string };
}
export interface Catalog { segments: Segment[]; featured: string[]; models: Model[] }

/** The segments with models in them, in the catalogue's order: an empty one (no model declares tools yet) isn't offered. */
export const shownSegments = (c: Catalog): Segment[] => c.segments.filter((s) => s.count > 0);

/** The landing page's cards for a segment: the featured models it has, in the featured order, at most `n`. */
export const featuredIn = (c: Catalog, segment: string, n = 6): Model[] =>
    c.featured.map((id) => c.models.find((m) => m.id === id)).filter((m): m is Model => !!m && m.segments.includes(segment)).slice(0, n);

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
    embedding: 'Embeddings', rerank: 'Rerank', transcription: 'Transcription', speech: 'Speech', image: 'Image', image_edit: 'Image edit',
    video: 'Video', song: 'Song', stems: 'Stems', detection: 'Detection', segmentation: 'Segmentation', ocr: 'OCR', translation: 'Translation',
};
export const traitLabel = (wire: string): string => TRAITS[wire] ?? wire;

/** The capabilities any model declares, in the catalogue's order: the Models page's trait chips (none until declared). */
export const declaredTraits = (c: Catalog): string[] => [...new Set(c.models.flatMap((m) => m.capabilities))];

/** The guide that shows how to use a model of each kind. */
const GUIDES: Record<string, string> = {
    chat: 'language-models', vision: 'vision', speech: 'speech', transcription: 'speech-to-text', image: 'images', song: 'songs',
    video: 'video', detection: 'detection', segmentation: 'detection', vad: 'speech-to-text',
};
export const guideFor = (kind: string): string => `/docs/guides/${GUIDES[kind] ?? 'models'}/`;

/** What the Models page filters by: a segment (or all), words, traits (all of them), size bands and licenses (any). */
export interface Filter { segment?: string; query?: string; traits?: string[]; sizes?: string[]; licenses?: string[] }

/** What a filter looks at in a model: the page keeps these on each entry's data attributes. */
export interface Facets { segments: string[]; capabilities: string[]; size: string; license: string; text: string }

/** The text a search looks in: id, other names, title, line, kind, engine and repo. */
export const searchText = (m: Model): string =>
    [m.id, ...m.aliases, m.title, m.line, m.kind, m.engine, m.hf.repo].join(' ').toLowerCase();

export const facets = (m: Model): Facets => ({
    segments: m.segments, capabilities: m.capabilities, size: sizeBand(m.downloadBytes), license: m.license.name ?? 'none', text: searchText(m),
});

export const matches = (m: Facets, f: Filter): boolean => {
    if (f.segment && f.segment !== 'all' && !m.segments.includes(f.segment)) return false;
    const words = (f.query ?? '').toLowerCase().split(/\s+/).filter(Boolean);
    if (!words.every((w) => m.text.includes(w))) return false;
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
