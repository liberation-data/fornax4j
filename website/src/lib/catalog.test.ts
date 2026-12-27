/**
 * The catalogue helpers behind the Models page and the landing page's "What runs on Fornax4j": against the real
 * catalog.json where it's about the data, and small fixtures where it's about the rules. Run with `npm test`.
 */
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import {
    ALL, activePage, declaredTraits, dotStates, facets, featuredIn, filterFromUrl, formatBytes, formatMemory, guideFor, hasWords, licenseLabel, matches, modelById,
    pageCount, rankedIn, searchText, seeAll, showcase, shownSegments, sizeBand, traitLabel, traitSegments, type Catalog,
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
    assert.equal(guideFor('rerank'), '/docs/guides/embeddings/', 'reranking is in the embeddings guide');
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

test('every trait a model declares has a name for people', () => {
    for (const t of declaredTraits(catalog)) assert.notEqual(traitLabel(t), t, t);
    assert.equal(traitLabel('word_times'), 'Word times');
    assert.equal(traitLabel('language'), 'Language');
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

test('All comes first among the segments, and counts every model', () => {
    const segments = traitSegments(catalog);
    assert.deepEqual(segments[0], { id: ALL, label: 'All', count: catalog.models.length });
    assert.deepEqual(segments.slice(1), shownSegments(catalog));
});

test("All's cards take each segment's next featured model in turn, then the rest", () => {
    const all = rankedIn(catalog, ALL);
    assert.equal(all.length, catalog.models.length, 'every model, once');
    assert.equal(new Set(all).size, all.length);
    // without a search, its six cards span the kinds instead of being the first six chat models
    const six = showcase(all.map((m) => ({ featured: m.featured, text: searchText(m) })), '').shown.map((i) => all[i]);
    for (const kind of ['chat', 'vision', 'image', 'video', 'audio']) assert.ok(six.some((m) => m.segments.includes(kind)), kind);
    const featured = all.filter((m) => m.featured);
    assert.deepEqual(all.slice(0, featured.length), featured, 'featured first');
    // a fixture: two segments take turns, a model in both is taken once
    const base = model('qwen3-4b');
    const c: Catalog = {
        segments: [{ id: 'chat', label: 'Chat', count: 3 }, { id: 'image', label: 'Image', count: 2 }],
        featured: ['c1', 'c2', 'both', 'i1'],
        models: [
            { ...base, id: 'c1', segments: ['chat'], featured: true }, { ...base, id: 'c2', segments: ['chat'], featured: true },
            { ...base, id: 'both', segments: ['chat', 'image'], featured: true }, { ...base, id: 'i1', segments: ['image'], featured: true },
            { ...base, id: 'rest', segments: ['chat'], featured: false },
        ],
    };
    assert.deepEqual(rankedIn(c, ALL).map((m) => m.id), ['c1', 'both', 'c2', 'i1', 'rest']);
});

test('a search spans every kind under All, and each segment counts its own matches', () => {
    const count = (segment: string, q: string) =>
        showcase(rankedIn(catalog, segment).map((m) => ({ featured: m.featured, text: searchText(m) })), q).matched;
    const all = count(ALL, 'qwe');
    assert.equal(all, catalog.models.filter((m) => hasWords(searchText(m), 'qwe')).length);
    assert.ok(count('chat', 'qwe') > 0 && count('audio', 'qwe') > 0, 'qwe finds Qwen chat and Qwen3-ASR models');
    assert.ok(count('chat', 'qwe') < all && count('audio', 'qwe') < all, 'a segment narrows');
    assert.equal(count(ALL, ''), catalog.models.length);
});

test('"See all" links to the Models page with the segment (none for All) and the search', () => {
    assert.deepEqual(seeAll(ALL, '', 45, ''), { href: '/docs/models/', text: 'See all 45 models' });
    assert.deepEqual(seeAll(ALL, '', 14, ' qwe '), { href: '/docs/models/?q=qwe', text: 'See all 14 models matching “qwe”' });
    assert.deepEqual(seeAll('audio', 'audio', 13, ''), { href: '/docs/models/?trait=audio', text: 'See all 13 audio models' });
    assert.deepEqual(seeAll('audio', 'audio', 1, 'qwen asr'), { href: '/docs/models/?trait=audio&q=qwen+asr', text: 'See all 1 audio model matching “qwen asr”' });
    // what it sends finds what the panel counted
    const { segment, query } = filterFromUrl(new URL(`http://x${seeAll(ALL, '', 0, 'qwe').href}`).search, ['all', 'chat']);
    assert.deepEqual({ segment, query }, { segment: ALL, query: 'qwe' });
});

test('a model is found by id, and one not in the catalogue throws', () => {
    assert.equal(modelById(catalog, 'qwen3-4b').id, 'qwen3-4b');
    assert.ok(modelById(catalog, 'qwen3-4b').downloadBytes > 0, "the quick start says this model's download size");
    assert.ok(modelById(catalog, 'yue2').license.name, "the engines note says this model's license");
    assert.throws(() => modelById(catalog, 'no-such-model'), /no model "no-such-model"/);
});
