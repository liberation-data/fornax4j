/**
 * "What fits your machine": the headroom rule and the choice of figure on small fixtures, and the join of the real
 * catalog.json and catalogue-benchmarks.json. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import type { Catalog } from './catalog.ts';
import {
    GROUPS, TIERS, chatContext, figureOf, fits, groupOf, imageSteps, needOf, overLabel, settingsOf, tierFor, tierLabel, usable, type Benchmarks,
} from './fits.ts';

const read = <T>(file: string): T => JSON.parse(readFileSync(new URL(`../data/${file}`, import.meta.url), 'utf8'));
const catalog = read<Catalog>('catalog.json');
const bench = read<Benchmarks>('catalogue-benchmarks.json');

test('a quarter of the machine is kept back: a model fits at three quarters of it or less', () => {
    assert.deepEqual(TIERS.map(usable), [6, 12, 24, 36]);
    assert.deepEqual(tierFor(6), { tier: 8, over: false });
    assert.deepEqual(tierFor(6.01), { tier: 16, over: false });
    assert.deepEqual(tierFor(12), { tier: 16, over: false });
    assert.deepEqual(tierFor(24.5), { tier: 48, over: false });
    assert.deepEqual(tierFor(36), { tier: 48, over: false });
    assert.deepEqual(tierFor(36.1), { tier: 48, over: true });
    assert.equal(tierLabel(8), '8 GB');
    assert.equal(tierLabel(48), '48 GB and up');
    assert.equal(overLabel(), 'too big for 48 GB', 'over 36 GiB does not fit a 48 GB machine, though it is not over 48 GB');
});

const fixture: Benchmarks = {
    units: { chat: 'short prompt (ctx 4096) and long prompt (ctx 10240)' },
    profiles: { linux: { name: 'Linux box', backends: ['vulkan', 'hip'] }, mac: { name: 'Mac', backends: ['metal'] } },
    caveats: {},
    notMeasured: { skipped: 'Too big for this run.' },
    models: {
        both: { kind: 'CHAT', results: {
            linux: { vulkan: { peakRssGiB: 0.3, peakGpuGiB: 5.0, caveats: [] }, hip: { peakRssGiB: 1, peakGpuGiB: 5.5, caveats: ['high-cpu-load'] } },
            mac: { metal: { peakRssGiB: 9, peakGpuGiB: null, caveats: ['macos-peak-rss'] } },
        } },
        macOnly: { kind: 'SONG', results: { mac: { metal: { peakRssGiB: 7, peakGpuGiB: null, caveats: ['lazy-load', 'macos-peak-rss'], audio: { audioSeconds: 30 } } } } },
    },
};

test('a run needs its GPU rise plus its RSS, or its RSS alone with no GPU figure, to two places', () => {
    assert.equal(needOf({ peakRssGiB: 0.3, peakGpuGiB: 5.0, caveats: [] }), 5.3);
    assert.equal(needOf({ peakRssGiB: 0.1, peakGpuGiB: 0.2, caveats: [] }), 0.3, 'no float residue');
    assert.equal(needOf({ peakRssGiB: 9, peakGpuGiB: null, caveats: [] }), 9);
    assert.equal(needOf({ peakRssGiB: 2, peakGpuGiB: 0, caveats: [] }), 2, 'a zero GPU rise is a figure, not missing');
    // the sum, not the GPU rise alone, decides the tier at each boundary
    assert.deepEqual(tierFor(needOf({ peakRssGiB: 1.5, peakGpuGiB: 4.5, caveats: [] })), { tier: 8, over: false });
    assert.deepEqual(tierFor(needOf({ peakRssGiB: 1.51, peakGpuGiB: 4.5, caveats: [] })), { tier: 16, over: false });
    assert.deepEqual(tierFor(needOf({ peakRssGiB: 0.75, peakGpuGiB: 11.5, caveats: [] })), { tier: 32, over: false });
    assert.deepEqual(tierFor(needOf({ peakRssGiB: 1, peakGpuGiB: 35, caveats: [] })), { tier: 48, over: false });
    assert.deepEqual(tierFor(needOf({ peakRssGiB: 1.01, peakGpuGiB: 35, caveats: [] })), { tier: 48, over: true });
});

test('the figure is the highest need of any run, on any machine and backend, with that run caveats', () => {
    // the Mac's RSS of 9 beats the Linux runs' 5.3 and 6.5
    assert.deepEqual(figureOf(fixture, 'both', 'chat'), {
        gib: 9, source: 'rss', profile: 'Mac', backend: 'Metal', settings: 'up to 10,240 tokens of context', caveats: ['macos-peak-rss'],
    });
    const lower: Benchmarks = { ...fixture, models: { both: { kind: 'CHAT', results: { ...fixture.models.both.results, mac: { metal: { peakRssGiB: 6, peakGpuGiB: null, caveats: [] } } } } } };
    // HIP's 1 + 5.5 beats Vulkan's 0.3 + 5.0 and the Mac's 6
    assert.deepEqual(figureOf(lower, 'both', 'chat'), {
        gib: 6.5, source: 'gpu+rss', profile: 'Linux box', backend: 'HIP', settings: 'up to 10,240 tokens of context', caveats: ['high-cpu-load'],
    });
    const rss = figureOf(fixture, 'macOnly', 'songs')!;
    assert.equal(rss.source, 'rss');
    assert.equal(rss.gib, 7);
    assert.equal(rss.settings, '30 s of song');
    assert.deepEqual(rss.caveats, ['lazy-load', 'macos-peak-rss']);
    assert.equal(figureOf(fixture, 'nothing', 'chat'), undefined);
});

test('a profile or backend the data does not name keeps its own id in the figure', () => {
    const odd: Benchmarks = { ...fixture, models: { m: { kind: 'CHAT', results: { rig: { cuda: { peakRssGiB: 1, peakGpuGiB: 2, caveats: [] } } } } } };
    const f = figureOf(odd, 'm', 'chat')!;
    assert.equal(f.profile, 'rig');
    assert.equal(f.backend, 'cuda');
});

test('settings read as words for each kind of run, and are empty where the data gives none', () => {
    const r = { peakRssGiB: 1, peakGpuGiB: null, caveats: [] };
    assert.equal(settingsOf('pictures', { ...r, image: { width: 1024, height: 768, steps: 8 } }, 4096), '1024×768, 8 steps');
    assert.equal(settingsOf('speech', { ...r, audio: { audioSeconds: 31.6 } }, undefined), '32 s of speech');
    assert.equal(settingsOf('transcription', { ...r, audio: { audioSeconds: 33 } }, undefined), '33 s of audio');
    assert.equal(settingsOf('chat', r, 10240), 'up to 10,240 tokens of context');
    assert.equal(settingsOf('vision', r, 10240), 'up to 10,240 tokens of context, text only');
    assert.equal(settingsOf('chat', r, undefined), '');
    assert.equal(settingsOf('objects', r, 10240), '');
});

test('a model with no figures is not measured, whatever its download, with the data reason where it gives one', () => {
    const model = catalog.models[0];
    const c: Catalog = { ...catalog, models: [{ ...model, id: 'skipped', downloadBytes: 1e6 }, { ...model, id: 'unknown' }, { ...model, id: 'both' }] };
    const { placed, notMeasured } = fits(c, fixture);
    assert.deepEqual(placed.map((p) => [p.model.id, p.tier]), [['both', 16]]);
    assert.deepEqual(notMeasured.map((n) => [n.model.id, n.why]), [['skipped', 'Too big for this run.'], ['unknown', 'No figures yet.']]);
});

test('a measured model of a kind with no group is not placed (the data test below catches such a kind)', () => {
    const model = catalog.models[0];
    const c: Catalog = { ...catalog, models: [{ ...model, id: 'both', kind: 'newkind' }] };
    const { placed, notMeasured } = fits(c, fixture);
    assert.deepEqual(placed, []);
    assert.deepEqual(notMeasured.map((n) => [n.model.id, n.group]), [['both', undefined]]);
});

test('every profile measured is unified memory, which adding the GPU rise to the RSS assumes', () => {
    for (const [id, p] of Object.entries(bench.profiles)) assert.equal(p.unifiedMemory, true, `${id}: a discrete GPU needs its own rule`);
});

test('every catalogue kind has a group, and every measured model is in the catalogue', () => {
    for (const m of catalog.models) assert.ok(groupOf(m.kind), `${m.id}: kind ${m.kind} has no group`);
    assert.equal(groupOf('rerank'), 'embeddings', 'a reranker is shown with the embedding models');
    const ids = new Set(catalog.models.map((m) => m.id));
    for (const id of Object.keys(bench.models)) assert.ok(ids.has(id), `${id} is measured but not in the catalogue`);
    for (const id of Object.keys(bench.notMeasured)) assert.ok(ids.has(id), `${id} is listed as not measured but not in the catalogue`);
    for (const id of Object.keys(bench.notMeasured)) assert.ok(!bench.models[id], `${id} is listed as not measured but has figures`);
    for (const [id, m] of Object.entries(bench.models)) {
        for (const r of Object.values(m.results).flatMap((byBackend) => Object.values(byBackend))) {
            for (const c of r.caveats) assert.ok(bench.caveats[c], `${id}: caveat ${c} is explained`);
        }
    }
    assert.equal(chatContext(bench), 10240, 'the chat runs say their context');
});

test('the real data: every model is placed or not measured, never both, and the placings follow from the figures', () => {
    const { placed, notMeasured } = fits(catalog, bench);
    assert.equal(placed.length + notMeasured.length, catalog.models.length);
    for (const p of placed) {
        const runs = Object.values(bench.models[p.model.id].results).flatMap((r) => Object.values(r));
        assert.ok(runs.some((r) => needOf(r) === p.figure.gib), p.model.id);
        assert.ok(runs.every((r) => needOf(r) <= p.figure.gib), `${p.model.id}: placed by its worst run`);
        assert.deepEqual({ tier: p.tier, over: p.over }, tierFor(p.figure.gib));
        for (const c of p.figure.caveats) assert.ok(bench.caveats[c], `${p.model.id}: caveat ${c} is explained`);
    }
    for (const n of notMeasured) assert.ok(!bench.models[n.model.id], `${n.model.id} has figures`);
    // spot checks against the measurements, so a change in the rule shows here
    const at = (id: string) => placed.find((p) => p.model.id === id)!;
    assert.equal(at('qwen3-4b').tier, 8);
    assert.equal(at('deepseek-r1-14b').tier, 16);
    assert.equal(at('gpt-oss-20b').tier, 32, '12.22 + 0.30 = 12.52 GiB (Vulkan), 11.84 + 1.12 = 12.96 (HIP): over 12 of 16');
    assert.equal(at('z-image-turbo').tier, 48, '22.83 + 2.30 = 25.13 GiB is over 24 of 32, though its GPU rise alone is not');
    assert.equal(at('qwen-image-edit').over, true);
    assert.ok(notMeasured.some((n) => n.model.id === 'ltx-2.5-distilled'));
    assert.deepEqual(GROUPS.map((g) => g.id).filter((g) => !placed.some((p) => p.group === g) && !notMeasured.some((n) => n.group === g)), []);
});

test("an image model's steps are its runs' one step count; none, or runs that disagree, throw", () => {
    assert.ok(imageSteps(bench, 'z-image-turbo') > 0, "the Images card says Z-Image Turbo's steps");
    const run = (steps?: number) => ({ peakRssGiB: 1, peakGpuGiB: 1, caveats: [], ...(steps ? { image: { width: 8, height: 8, steps } } : {}) });
    const b = (...runs: ReturnType<typeof run>[]): Benchmarks => ({ ...bench, models: { m: { kind: 'IMAGE', results: { p: Object.fromEntries(runs.map((r, i) => [`b${i}`, r])) } } } });
    assert.equal(imageSteps(b(run(4), run(4)), 'm'), 4);
    assert.throws(() => imageSteps(b(run(4), run(8)), 'm'), /no one image step count/);
    assert.throws(() => imageSteps(b(run()), 'm'), /no one image step count/);
    assert.throws(() => imageSteps(bench, 'no-such-model'), /no one image step count/);
});
