/**
 * The Models page's "What fits your machine": each catalogue model placed at the smallest machine (8, 16, 32 or 48 GB)
 * its measured memory need fits, from src/data/catalogue-benchmarks.json joined with src/data/catalog.json. Pure
 * functions of the data, so `npm test` covers them and the page can't drift from the measurements. Only measured
 * figures place a model: one with none is "not measured", never placed from its download size.
 */
import type { Catalog, Model } from './catalog';

/** One run's figures, as catalogue-benchmarks.json keeps them (only what placing a model needs). */
export interface Result {
    peakRssGiB: number;
    peakGpuGiB: number | null;
    caveats: string[];
    image?: { width: number; height: number; steps: number };
    audio?: { audioSeconds: number };
}
export interface Benchmarks {
    units: Record<string, string>;
    profiles: Record<string, { name: string; backends: string[]; unifiedMemory?: boolean }>;
    caveats: Record<string, string>;
    notMeasured: Record<string, string>;
    models: Record<string, { kind: string; results: Record<string, Record<string, Result>> }>;
}

/** The machine sizes, in GB of memory, smallest first. A model that fits none of them goes in the last, marked over. */
export const TIERS = [8, 16, 32, 48] as const;
export type Tier = (typeof TIERS)[number];

/**
 * The headroom rule: a quarter of a machine's memory is kept for the system and other apps, so a model fits when its
 * measured need is at most three quarters of it (6 of 8 GB, 12 of 16, 24 of 32, 36 of 48). A machine's "GB" of memory
 * is binary, as the figures' GiB are, so the two compare directly.
 */
export const usable = (tier: number): number => tier * 0.75;

/** What a model is for, by catalogue kind: the section's groups, in the order it shows them. */
export const GROUPS = [
    { id: 'chat', label: 'Chat', kinds: ['chat'] },
    { id: 'vision', label: 'Chat about images', kinds: ['vision'] },
    { id: 'embeddings', label: 'Embeddings', kinds: ['embedding', 'rerank'] },
    { id: 'pictures', label: 'Pictures', kinds: ['image'] },
    { id: 'video', label: 'Video', kinds: ['video'] },
    { id: 'songs', label: 'Songs', kinds: ['song'] },
    { id: 'speech', label: 'Speech', kinds: ['speech'] },
    { id: 'transcription', label: 'Transcription', kinds: ['transcription', 'vad'] },
    { id: 'objects', label: 'Finding objects', kinds: ['detection', 'segmentation'] },
] as const;
export type GroupId = (typeof GROUPS)[number]['id'];

/** The group a catalogue kind belongs to; undefined for a kind the section doesn't know yet (the tests catch that). */
export const groupOf = (kind: string): GroupId | undefined => GROUPS.find((g) => (g.kinds as readonly string[]).includes(kind))?.id;

/** The figure a model is placed by: one run's need, what it counts, and where and how it was measured. */
export interface Figure {
    gib: number;
    /**
     * 'gpu+rss': the rise in GPU memory in use during the run plus the process's peak resident set size, both out of
     * the same unified memory; 'rss': the peak resident set size alone, where the run has no GPU figure (macOS).
     */
    source: 'gpu+rss' | 'rss';
    profile: string;
    backend: string;
    settings: string;
    caveats: string[];
}

export interface Placed { model: Model; group: GroupId; figure: Figure; tier: Tier; over: boolean }
export interface NotMeasured { model: Model; group: GroupId | undefined; why: string }

/** What a model over even the largest tier's usable memory needs, in words: more than that tier leaves, not more than it has. */
export const overLabel = (): string => `too big for ${TIERS[TIERS.length - 1]} GB`;

/** The smallest tier whose usable memory holds `gib`, and whether it is over even the largest (then it's in the largest). */
export const tierFor = (gib: number): { tier: Tier; over: boolean } => {
    const fit = TIERS.find((t) => gib <= usable(t));
    return fit ? { tier: fit, over: false } : { tier: TIERS[TIERS.length - 1], over: true };
};

/** The largest context any chat run used, from the data's own description of the chat runs ("ctx 4096 … ctx 10240"). */
export const chatContext = (b: Benchmarks): number | undefined => {
    const sizes = [...(b.units.chat ?? '').matchAll(/ctx (\d+)/g)].map((m) => Number(m[1]));
    return sizes.length ? Math.max(...sizes) : undefined;
};

export const BACKENDS: Record<string, string> = { vulkan: 'Vulkan', hip: 'HIP', metal: 'Metal' };

/** A run's settings in words: the context for chat, the size and steps for a picture, the length of audio. */
export const settingsOf = (group: GroupId, r: Result, context: number | undefined): string => {
    if (r.image) return `${r.image.width}×${r.image.height}, ${r.image.steps} steps`;
    if (r.audio) return `${r.audio.audioSeconds.toFixed(0)} s of ${group === 'songs' ? 'song' : group === 'speech' ? 'speech' : 'audio'}`;
    if ((group === 'chat' || group === 'vision') && context) return `up to ${context.toLocaleString('en-AU')} tokens of context${group === 'vision' ? ', text only' : ''}`;
    return '';
};

/**
 * A run's memory need, in GiB to two places. Every profile measured is unified memory (the tests check), where the GPU
 * memory and the process's resident set come out of the same RAM, so the need is their sum: about, since the two can
 * both count memory-mapped weights. Where a run has no GPU figure (macOS), its RSS alone.
 */
export const needOf = (r: Result): number => Math.round((r.peakRssGiB + (r.peakGpuGiB ?? 0)) * 100) / 100;

/**
 * A model's figure: the highest need of any of its runs, on any machine and backend, so a model is placed by its worst
 * measured case. The run's caveats come with it, all of them. Undefined when the model has no runs.
 */
export const figureOf = (b: Benchmarks, id: string, group: GroupId): Figure | undefined => {
    const runs = Object.entries(b.models[id]?.results ?? {}).flatMap(([profile, byBackend]) =>
        Object.entries(byBackend).map(([backend, r]) => ({ profile, backend, r })));
    if (!runs.length) return undefined;
    const top = runs.reduce((a, x) => (needOf(x.r) > needOf(a.r) ? x : a));
    return {
        gib: needOf(top.r),
        source: top.r.peakGpuGiB == null ? 'rss' : 'gpu+rss',
        profile: b.profiles[top.profile]?.name ?? top.profile,
        backend: BACKENDS[top.backend] ?? top.backend,
        settings: settingsOf(group, top.r, chatContext(b)),
        caveats: top.r.caveats,
    };
};

/**
 * The steps an image model was measured at, which are the catalogue's default for it: every run must have them and
 * agree, else it throws, so a page that says them fails to build rather than saying a wrong number.
 */
export const imageSteps = (b: Benchmarks, id: string): number => {
    const steps = new Set(Object.values(b.models[id]?.results ?? {}).flatMap((byBackend) => Object.values(byBackend).map((r) => r.image?.steps)));
    const [only] = steps;
    if (steps.size !== 1 || typeof only !== 'number') throw new Error(`no one image step count for "${id}" in catalogue-benchmarks.json`);
    return only;
};

/** Every catalogue model, placed by its figure or listed as not measured, in the catalogue's order. */
export const fits = (c: Catalog, b: Benchmarks): { placed: Placed[]; notMeasured: NotMeasured[] } => {
    const placed: Placed[] = [];
    const notMeasured: NotMeasured[] = [];
    for (const model of c.models) {
        const group = groupOf(model.kind);
        const figure = group && figureOf(b, model.id, group);
        if (group && figure) placed.push({ model, group, figure, ...tierFor(figure.gib) });
        else notMeasured.push({ model, group, why: b.notMeasured[model.id] ?? 'No figures yet.' });
    }
    return { placed, notMeasured };
};

/** A tier's label: "8 GB", and "48 GB and up" for the largest. */
export const tierLabel = (t: Tier): string => (t === TIERS[TIERS.length - 1] ? `${t} GB and up` : `${t} GB`);
