/**
 * Figures read out of src/data/benchmarks.json (the Benchmarks page's data) by name, for the landing page's Measured
 * bars. A group, row, column or figure that isn't there throws, so the build fails rather than drawing a wrong bar.
 * Pure functions of the data, so `npm test` covers them.
 */

export interface BenchRow { runner: string; engine: string; values: string[] }
export interface BenchGroup { id: string; title: string; columns: string[]; rows: BenchRow[] }
export interface BenchFigure { value: number; text: string }

/** The group with this id. */
export const benchGroup = (data: { groups: BenchGroup[] }, id: string): BenchGroup => {
    const g = data.groups.find((x) => x.id === id);
    if (!g) throw new Error(`no benchmark group "${id}" in benchmarks.json`);
    return g;
};

/** The first row of a group run by `runner` whose engine starts with `engine`. */
export const benchRow = (g: BenchGroup, runner: string, engine = ''): BenchRow => {
    const r = g.rows.find((x) => x.runner === runner && x.engine.startsWith(engine));
    if (!r) throw new Error(`no row "${runner}"${engine ? ` for ${engine}` : ''} in benchmark group "${g.id}"`);
    return r;
};

/** A row's cell in the named column, as written. */
export const benchCell = (g: BenchGroup, r: BenchRow, column: string): string => {
    const i = g.columns.indexOf(column);
    if (i < 0 || r.values[i] === undefined) throw new Error(`no column "${column}" in benchmark group "${g.id}"`);
    return r.values[i];
};

/** A row's cell as a number in `unit` ("70.2 tok/s" in tok/s is 70.2), with the cell's own text. */
export const benchFigure = (g: BenchGroup, r: BenchRow, column: string, unit: string): BenchFigure => {
    const text = benchCell(g, r, column);
    const m = /^(\d+(?:\.\d+)?) (.+)$/.exec(text);
    if (!m || m[2] !== unit) throw new Error(`"${text}" in benchmark group "${g.id}" isn't a figure in ${unit}`);
    return { value: Number(m[1]), text };
};

/** How long a songs row's song is, in seconds, from its engine ("ACE-Step 1.5 turbo + 4B LM, 60 s song" is 60). */
export const benchSongSeconds = (g: BenchGroup, r: BenchRow): number => {
    const m = /, (\d+(?:\.\d+)?) s song$/.exec(r.engine);
    if (!m) throw new Error(`"${r.engine}" in benchmark group "${g.id}" doesn't say how long its song is`);
    return Number(m[1]);
};
