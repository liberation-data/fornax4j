/**
 * The catalogue helpers behind the Models page and the landing page's "What runs on Fornax4j": against the real
 * catalog.json where it's about the data, and small fixtures where it's about the rules. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
    activePage, declaredTraits, dotStates, facets, featuredIn, filterFromUrl, formatBytes, formatMemory, guideFor, hasWords, licenseLabel, matches,
    pageCount, rankedIn, searchText, showcase, shownSegments, sizeBand, type Catalog,
} from './catalog.ts';
import { ENGINES, engineAnchor } from './engines.ts';

const catalog: Catalog = JSON.parse(readFileSync(new URL('../data/catalog.json', import.meta.url), 'utf8'));
const model = (id: string) => catalog.models.find((m) => m.id === id)!;

test('every shown segment has models, and its cards are featured models in it, six at most', () => {
    const shown = shownSegments(catalog);
    assert.ok(shown.length >= 5, 'chat, vision, image, video and audio at least');
    for (const s of shown) {
        const cards = featuredIn(catalog, s.id);
        assert.ok(cards.length >= 1 && cards.length <= 6, `${s.id}: ${cards.length} cards`);
        for (const m of cards) assert.ok(m.featured && m.segments.includes(s.id));
    }
    assert.ok(!shown.some((s) => s.count === 0), 'an empty segment is not offered');
});

test('featured order decides the cards', () => {
    const c: Catalog = {
        segments: [{ id: 'chat', label: 'Chat', count: 3 }],
        featured: ['b', 'a'],
        models: (['a', 'b', 'c'] as const).map((id) => ({ ...model('qwen3-4b'), id, featured: id !== 'c' })),
    };
    assert.deepEqual(featuredIn(c, 'chat').map((m) => m.id), ['b', 'a']);
    assert.deepEqual(featuredIn(c, 'chat', 1).map((m) => m.id), ['b']);
});

test('sizes read as the Hub shows them', () => {
    assert.equal(formatBytes(639_446_688), '639 MB');
    assert.equal(formatBytes(2_497_281_120), '2.5 GB');
    assert.equal(formatBytes(63_390_000_000), '63 GB');
    assert.equal(formatBytes(885_000), '885 kB');
    assert.equal(formatMemory({ bytes: 3e9, basis: 'estimate', note: '' }), '≈ 3.0 GB');
    assert.equal(formatMemory({ bytes: 3.6e9, basis: 'measured', note: '' }), '3.6 GB');
    assert.equal(sizeBand(1e9), 'small');
    assert.equal(sizeBand(30e9), 'huge');
});

test('licenses and guides have names for people', () => {
    assert.equal(licenseLabel('apache-2.0'), 'Apache-2.0');
    assert.equal(licenseLabel(null), 'License not stated');
    assert.equal(licenseLabel('something-new'), 'something-new');
    assert.equal(guideFor('transcription'), '/docs/guides/speech-to-text/');
    assert.equal(guideFor('unknown'), '/docs/guides/models/');
});

test('a filter matches by segment, words, traits, size and license', () => {
    const m = facets({ ...model('qwen3-4b'), capabilities: ['chat', 'tools'] });
    assert.ok(matches(m, {}));
    assert.ok(matches(m, { segment: 'all' }));
    assert.ok(matches(m, { segment: 'chat' }));
    assert.ok(!matches(m, { segment: 'image' }));
    assert.ok(matches(m, { query: 'QWEN unsloth' }), 'words match id, title and repo, ignoring case');
    assert.ok(!matches(m, { query: 'qwen flux' }), 'every word must match');
    assert.ok(matches(m, { traits: ['chat', 'tools'] }));
    assert.ok(!matches(m, { traits: ['tools', 'vision'] }), 'traits are all required');
    assert.ok(matches(m, { sizes: ['small', 'medium'] }), 'sizes are any of');
    assert.ok(!matches(m, { sizes: ['huge'] }));
    assert.ok(matches(m, { licenses: ['mit', 'apache-2.0'] }));
    assert.ok(!matches(m, { licenses: ['mit'] }));
});

test('a model that declares no capabilities shows no trait chips', () => {
    assert.ok(catalog.models.every((m) => Array.isArray(m.capabilities)));
    const declared = declaredTraits(catalog);
    assert.deepEqual(declared, [...new Set(catalog.models.flatMap((m) => m.capabilities))]);
});

test('one dot per screenful, in three states', () => {
    assert.equal(pageCount(6, 2), 3);
    assert.equal(pageCount(5, 2), 3);
    assert.equal(pageCount(6, 1), 6);
    assert.equal(pageCount(0, 3), 1);
    // two to a screen, the second page in focus, the third's first card peeking in
    assert.deepEqual(dotStates(3, 2, 1, [2, 3, 4]), ['off', 'active', 'near']);
    assert.deepEqual(dotStates(3, 2, 0, [0, 1]), ['active', 'off', 'off']);
});

test('the page in focus follows the scroll, and the end is the last page', () => {
    assert.equal(activePage(0, 900, 300, 4), 0);
    assert.equal(activePage(320, 900, 300, 4), 1);
    assert.equal(activePage(899, 900, 300, 4), 3);
    assert.equal(activePage(500, 500, 300, 3), 2, 'a short last page is reached at the end');
    assert.equal(activePage(100, 0, 300, 1), 0);
});

test('every model names its engine and module, and its module has a tile in the Engines strip', () => {
    const tiles = new Set(ENGINES.map((e) => e.module));
    for (const m of catalog.models) {
        assert.ok(m.engine.id && m.engine.name, `${m.id} names its engine`);
        assert.ok(tiles.has(m.engine.module), `${m.id}: ${m.engine.module} has no tile in engines.ts`);
    }
    assert.equal(model('kokoro').engine.module, 'fornax-tts', 'speech has its own llama.cpp');
    assert.equal(model('grounding-dino-tiny').engine.name, 'ONNX Runtime');
    const anchors = ENGINES.map((e) => engineAnchor(e.module));
    assert.equal(new Set(anchors).size, anchors.length, 'one anchor per tile');
    assert.equal(engineAnchor('fornax-llama'), 'engine-llama');
});

test('a search looks in names, lines, traits and the engine', () => {
    const text = searchText(model('flux2-klein'));
    for (const q of ['flux', 'FLUX.2 klein', 'image', 'stable-diffusion.cpp', 'fornax-sd', 'reference']) assert.ok(hasWords(text, q), q);
    assert.ok(!hasWords(text, 'flux whisper'), 'every word must match');
    assert.ok(hasWords(searchText(model('sam2.1-tiny')), 'onnxruntime'), 'the engine as the catalogue spells it');
    assert.ok(hasWords(text, '   '), 'no words match everything');
    assert.ok(searchText({ ...model('qwen3-4b'), capabilities: ['tools'] }).includes('tools'), 'a declared trait is searched by its name');
});

test("a segment's models come featured first, in the featured order, then the rest", () => {
    const chat = rankedIn(catalog, 'chat');
    assert.equal(chat.length, catalog.segments.find((s) => s.id === 'chat')!.count);
    const featured = featuredIn(catalog, 'chat', Infinity);
    assert.deepEqual(chat.slice(0, featured.length), featured);
    assert.ok(chat.slice(featured.length).every((m) => !m.featured));
});

test('the landing page shows featured cards without a search, and the first six matches with one', () => {
    const cards = [
        { featured: true, text: 'qwen3 chat' }, { featured: true, text: 'gpt-oss chat' }, { featured: false, text: 'qwen3 tiny chat' },
    ];
    assert.deepEqual(showcase(cards, ''), { shown: [0, 1], matched: 3 }, 'no search: the featured ones; See all counts every card');
    assert.deepEqual(showcase(cards, '  '), { shown: [0, 1], matched: 3 });
    assert.deepEqual(showcase(cards, 'QWEN'), { shown: [0, 2], matched: 2 }, 'a match need not be featured');
    assert.deepEqual(showcase(cards, 'flux'), { shown: [], matched: 0 });
    const many = Array.from({ length: 9 }, () => ({ featured: false, text: 'whisper' }));
    assert.deepEqual(showcase(many, 'whisper'), { shown: [0, 1, 2, 3, 4, 5], matched: 9 }, 'six shown, all counted');
    // on the real catalogue: the vision panel finds an OCR model that isn't featured
    const vision = rankedIn(catalog, 'vision').map((m) => ({ featured: m.featured, text: searchText(m) }));
    const ocr = showcase(vision, 'paddleocr');
    assert.equal(ocr.matched, 1);
    assert.equal(rankedIn(catalog, 'vision')[ocr.shown[0]].id, 'paddleocr-vl');
});

test("the Models page takes its trait and search from the URL, together or alone", () => {
    const traits = ['all', 'chat', 'vision'];
    assert.deepEqual(filterFromUrl('?trait=vision&q=qwen%20ocr', traits), { segment: 'vision', query: 'qwen ocr' });
    assert.deepEqual(filterFromUrl('?q=whisper', traits), { segment: 'all', query: 'whisper' }, 'q alone: every trait');
    assert.deepEqual(filterFromUrl('?trait=chat', traits), { segment: 'chat', query: '' });
    assert.deepEqual(filterFromUrl('?trait=nonsense&q=x', traits), { segment: 'all', query: 'x' });
    assert.deepEqual(filterFromUrl('', traits), { segment: 'all', query: '' });
    // what the landing page's search sends finds what it showed
    const { segment, query } = filterFromUrl(`?${new URLSearchParams({ trait: 'vision', q: 'paddleocr' })}`, traits);
    assert.deepEqual(catalog.models.filter((m) => matches(facets(m), { segment, query })).map((m) => m.id), ['paddleocr-vl']);
});
