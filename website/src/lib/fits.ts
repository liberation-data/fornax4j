/**
 * The Models page's "What fits your machine": each catalogue model placed at the smallest machine (8, 16, 32 or 48 GB)
 * its measured peak memory fits, from src/data/catalogue-benchmarks.json joined with src/data/catalog.json. Pure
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
 * measured peak is at most three quarters of it (6 of 8 GB, 12 of 16, 24 of 32, 36 of 48). A machine's "GB" of memory
 * is binary, as the figures' GiB are, so the two compare directly.
 */
export const usable = (tier: number): number => tier * 0.75;

/** What a model is for, by catalogue kind: the section's groups, in the order it shows them. */
export const GROUPS = [
    { id: 'chat', label: 'Chat', kinds: ['chat'] },
    { id: 'vision', label: 'Chat about images', kinds: ['vision'] },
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

/** The figure a model is placed by: one run's peak, which memory it is, and where and how it was measured. */
export interface Figure {
    gib: number;
    /** 'gpu': the rise in GPU memory in use during the run; 'rss': the process's peak resident set size. */
    source: 'gpu' | 'rss';
    profile: string;
    backend: string;
    settings: string;
    caveats: string[];
}

export interface Placed { model: Model; group: GroupId; figure: Figure; tier: Tier; over: boolean }
export interface NotMeasured { model: Model; group: GroupId | undefined; why: string }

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

const BACKENDS: Record<string, string> = { vulkan: 'Vulkan', hip: 'HIP', metal: 'Metal' };

/** A run's settings in words: the context for chat, the size and steps for a picture, the length of audio. */
export const settingsOf = (group: GroupId, r: Result, context: number | undefined): string => {
    if (r.image) return `${r.image.width}×${r.image.height}, ${r.image.steps} steps`;
    if (r.audio) return `${r.audio.audioSeconds.toFixed(0)} s of ${group === 'songs' ? 'song' : group === 'speech' ? 'speech' : 'audio'}`;
    if ((group === 'chat' || group === 'vision') && context) return `up to ${context.toLocaleString('en-AU')} tokens of context${group === 'vision' ? ', text only' : ''}`;
    return '';
};

/**
 * A model's figure: the highest peak GPU memory of any of its runs, on any machine and backend, where a run has one;
 * else the highest peak RSS. The highest, so a model is placed by its worst measured case. The run's caveats come with
 * it, all of them. Undefined when the model has no runs.
 */
export const figureOf = (b: Benchmarks, id: string, group: GroupId): Figure | undefined => {
    const runs = Object.entries(b.models[id]?.results ?? {}).flatMap(([profile, byBackend]) =>
        Object.entries(byBackend).map(([backend, r]) => ({ profile, backend, r })));
    if (!runs.length) return undefined;
    const withGpu = runs.filter((x) => x.r.peakGpuGiB != null);
    const source = withGpu.length ? 'gpu' : 'rss';
    const value = (x: (typeof runs)[number]) => (source === 'gpu' ? x.r.peakGpuGiB! : x.r.peakRssGiB);
    const top = (withGpu.length ? withGpu : runs).reduce((a, x) => (value(x) > value(a) ? x : a));
    return {
        gib: value(top),
        source,
        profile: b.profiles[top.profile]?.name ?? top.profile,
        backend: BACKENDS[top.backend] ?? top.backend,
        settings: settingsOf(group, top.r, chatContext(b)),
        caveats: top.r.caveats,
    };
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
