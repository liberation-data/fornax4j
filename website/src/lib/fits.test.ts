/**
 * "What fits your machine": the headroom rule and the choice of figure on small fixtures, and the join of the real
 * catalog.json and catalogue-benchmarks.json. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import type { Catalog } from './catalog.ts';
import { GROUPS, TIERS, chatContext, figureOf, fits, groupOf, tierFor, tierLabel, usable, type Benchmarks } from './fits.ts';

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

test('the figure is the highest GPU peak where any run has one, with that run caveats, else the highest RSS', () => {
    const gpu = figureOf(fixture, 'both', 'chat')!;
    assert.deepEqual(gpu, {
        gib: 5.5, source: 'gpu', profile: 'Linux box', backend: 'HIP', settings: 'up to 10,240 tokens of context', caveats: ['high-cpu-load'],
    });
    const rss = figureOf(fixture, 'macOnly', 'songs')!;
    assert.equal(rss.source, 'rss');
    assert.equal(rss.gib, 7);
    assert.equal(rss.settings, '30 s of song');
    assert.deepEqual(rss.caveats, ['lazy-load', 'macos-peak-rss']);
    assert.equal(figureOf(fixture, 'nothing', 'chat'), undefined);
});

test('a model with no figures is not measured, whatever its download, with the data reason where it gives one', () => {
    const model = catalog.models[0];
    const c: Catalog = { ...catalog, models: [{ ...model, id: 'skipped', downloadBytes: 1e6 }, { ...model, id: 'unknown' }, { ...model, id: 'both' }] };
    const { placed, notMeasured } = fits(c, fixture);
    assert.deepEqual(placed.map((p) => [p.model.id, p.tier]), [['both', 8]]);
    assert.deepEqual(notMeasured.map((n) => [n.model.id, n.why]), [['skipped', 'Too big for this run.'], ['unknown', 'No figures yet.']]);
});

test('every catalogue kind has a group, and every measured model is in the catalogue', () => {
    for (const m of catalog.models) assert.ok(groupOf(m.kind), `${m.id}: kind ${m.kind} has no group`);
    const ids = new Set(catalog.models.map((m) => m.id));
    for (const id of Object.keys(bench.models)) assert.ok(ids.has(id), `${id} is measured but not in the catalogue`);
    for (const id of Object.keys(bench.notMeasured)) assert.ok(ids.has(id), `${id} is listed as not measured but not in the catalogue`);
    assert.equal(chatContext(bench), 10240, 'the chat runs say their context');
});

test('the real data: every model is placed or not measured, never both, and the placings follow from the figures', () => {
    const { placed, notMeasured } = fits(catalog, bench);
    assert.equal(placed.length + notMeasured.length, catalog.models.length);
    for (const p of placed) {
        const runs = Object.values(bench.models[p.model.id].results).flatMap((r) => Object.values(r));
        assert.ok(runs.some((r) => (p.figure.source === 'gpu' ? r.peakGpuGiB : r.peakRssGiB) === p.figure.gib), p.model.id);
        assert.deepEqual({ tier: p.tier, over: p.over }, tierFor(p.figure.gib));
        for (const c of p.figure.caveats) assert.ok(bench.caveats[c], `${p.model.id}: caveat ${c} is explained`);
    }
    for (const n of notMeasured) assert.ok(!bench.models[n.model.id], `${n.model.id} has figures`);
    // spot checks against the measurements, so a change in the rule shows here
    const at = (id: string) => placed.find((p) => p.model.id === id)!;
    assert.equal(at('qwen3-4b').tier, 8);
    assert.equal(at('deepseek-r1-14b').tier, 16);
    assert.equal(at('gpt-oss-20b').tier, 32, '12.22 GiB is over 12 of 16');
    assert.equal(at('qwen-image-edit').over, true);
    assert.ok(notMeasured.some((n) => n.model.id === 'ltx-2.5-distilled'));
    assert.deepEqual(GROUPS.map((g) => g.id).filter((g) => !placed.some((p) => p.group === g) && !notMeasured.some((n) => n.group === g)), []);
});
