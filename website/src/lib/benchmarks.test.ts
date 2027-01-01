/**
 * The landing page's Measured bars read their figures by name: against the real benchmarks.json for the figures the
 * page draws, and a small fixture for what is missing or malformed. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { benchCell, benchFigure, benchGroup, benchRow, benchSongSeconds, type BenchGroup } from './benchmarks.ts';

const data = JSON.parse(readFileSync(new URL('../data/benchmarks.json', import.meta.url), 'utf8'));

test('the figures the landing page draws are in benchmarks.json, as numbers in their units', () => {
    const chat = benchGroup(data, 'chat');
    for (const runner of ['Fornax4j', 'llama-bench']) {
        const f = benchFigure(chat, benchRow(chat, runner), 'Generation', 'tok/s');
        assert.ok(f.value > 0 && f.text.endsWith(' tok/s'), f.text);
    }
    const songs = benchGroup(data, 'songs');
    for (const runner of ['Fornax4j', 'ComfyUI']) {
        const r = benchRow(songs, runner, 'ACE-Step 1.5 turbo');
        assert.ok(r.engine.startsWith('ACE-Step'), 'the ACE-Step row, not YuE2\'s');
        for (const column of ['Cold', 'Warm']) assert.ok(benchFigure(songs, r, column, 's').value > 0);
        assert.ok(benchCell(songs, r, 'Weights').length > 0);
        assert.ok(benchSongSeconds(songs, r) > 0, 'the song card says how long the song is');
    }
});

const fixture: BenchGroup = {
    id: 'g', title: 'G', columns: ['Speed', 'Weights'],
    rows: [
        { runner: 'A', engine: 'one 1.0', values: ['70.2 tok/s', 'GGUF'] },
        { runner: 'A', engine: 'two 2.0', values: ['12 s', 'GGUF'] },
        { runner: 'B', engine: 'one 1.0', values: ['fast', 'GGUF'] },
        { runner: 'C', engine: 'one 1.0', values: ['9 s'] },
    ],
};

test('a figure is its number and its text, in the unit asked for', () => {
    assert.deepEqual(benchFigure(fixture, benchRow(fixture, 'A'), 'Speed', 'tok/s'), { value: 70.2, text: '70.2 tok/s' });
    assert.deepEqual(benchFigure(fixture, benchRow(fixture, 'A', 'two'), 'Speed', 's'), { value: 12, text: '12 s' });
});

test('anything missing or not a figure in that unit throws, so the build fails rather than drawing a wrong bar', () => {
    assert.throws(() => benchGroup({ groups: [fixture] }, 'nope'), /no benchmark group "nope"/);
    assert.throws(() => benchRow(fixture, 'Z'), /no row "Z"/);
    assert.throws(() => benchRow(fixture, 'A', 'three'), /no row "A" for three/);
    assert.throws(() => benchCell(fixture, benchRow(fixture, 'A'), 'Colour'), /no column "Colour"/);
    assert.throws(() => benchCell(fixture, benchRow(fixture, 'C'), 'Weights'), /no column "Weights"/);
    assert.throws(() => benchFigure(fixture, benchRow(fixture, 'B'), 'Speed', 'tok/s'), /"fast" .* isn't a figure in tok\/s/);
    assert.throws(() => benchFigure(fixture, benchRow(fixture, 'A'), 'Speed', 's'), /isn't a figure in s/);
});

test("a songs row's length comes from its engine, and a row that doesn't say throws", () => {
    const songs: BenchGroup = { id: 's', title: 'S', columns: ['Warm'], rows: [
        { runner: 'A', engine: 'ACE-Step 1.5 turbo + 4B LM, 60 s song', values: ['14.1 s'] },
        { runner: 'B', engine: 'ACE-Step 1.5 turbo', values: ['14.1 s'] },
    ] };
    assert.equal(benchSongSeconds(songs, benchRow(songs, 'A')), 60);
    assert.throws(() => benchSongSeconds(songs, benchRow(songs, 'B')), /doesn't say how long its song is/);
});
