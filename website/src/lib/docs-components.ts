/**
 * The site's own docs components (src/components/docs/*.astro) as Markdown, for the docs zip and llms-full.txt
 * (src/lib/docs-markdown.ts). Each renders the same data as its .astro twin, from src/data/ and the same src/lib
 * functions, so the Markdown says what the page says. A component a page imports with no renderer here fails the
 * flattening, so a new one can't be left out quietly: add its renderer beside it.
 */
import { readFileSync } from 'node:fs';
import { formatBytes, formatMemory, guideFor, licenseLabel, traitLabel, type Catalog } from './catalog.ts';
import { BACKENDS, GROUPS, TIERS, fits, overLabel, tierLabel, usable, type Benchmarks } from './fits.ts';
import { studioUrl } from './github.ts';
import { PACKAGES_README, STUDIO_PACKAGE } from './packages.ts';
import { FlattenError, SITE, type Renderer } from './docs-markdown.ts';

const read = (file: string): any => JSON.parse(readFileSync(new URL(`../data/${file}`, import.meta.url), 'utf8'));

/** A Markdown table; pipes and line breaks in cells escaped. */
export const table = (head: string[], rows: string[][]): string => {
    const cell = (s: string) => s.replace(/\|/g, '\\|').replace(/\s*\n\s*/g, ' ');
    return [head, head.map(() => '---'), ...rows].map((r) => `| ${r.map(cell).join(' | ')} |`).join('\n');
};

const one = <T extends { id: string }>(items: T[], id: unknown, what: string): T => {
    const it = items.find((x) => x.id === id);
    if (!it) {
        throw new FlattenError(`no ${what} ${String(id)}`);
    }
    return it;
};

/** BenchTable: a benchmark group's note, its figures, and the command behind each row. */
const benchTable: Renderer = ({ id }) => {
    const g = one(read('benchmarks.json').groups as any[], id, 'benchmark group');
    return [
        g.note,
        table(['Runner', 'Engine', ...g.columns], g.rows.map((r: any) => [`**${r.runner}**`, r.engine, ...r.values])),
        'Commands behind these rows:',
        g.rows.map((r: any) => `- **${r.runner}**: \`${r.command}\``).join('\n'),
    ].join('\n\n');
};

/** BackendTable: one workload across backends; a backend that didn't run it says why in its column. */
const backendTable: Renderer = ({ id }) => {
    const t = one(read('backends.json').tables as any[], id, 'backend table');
    const notRun = t.notRun as Record<string, string>;
    const rows = t.rows.map((r: any, i: number) => [`**${r.label}**`, ...t.columns.map((c: any) =>
        notRun[c.id] !== undefined ? (i === 0 ? `*${notRun[c.id]}*` : '') : r.cells[c.id])]);
    return [t.note, table(['', ...t.columns.map((c: any) => c.name)], rows)].join('\n\n');
};

const BACKEND_NAMES: Record<string, string> = { vulkan: 'Vulkan', hip: 'HIP (ROCm)', metal: 'Metal', cuda: 'CUDA' };

/** BackendMachines: the machine and driver each backend's figures come from. */
const backendMachines: Renderer = () => {
    const data = read('backends.json');
    return Object.entries(data.backends as Record<string, any>).map(([id, b]) => {
        const m = b.machine;
        const drivers = `${m.vulkanDriver ? `; ${m.vulkanDriver}` : ''}${m.rocm ? `; ${m.rocm}` : ''}`;
        return `- **${BACKEND_NAMES[id] ?? id}** (${b.date.slice(0, 10)}): ${m.cpu}, ${Math.round(m.memoryBytes / 2 ** 30)} GB;`
            + ` ${m.os}${drivers}. Peak memory: ${b.memoryMethod}.`;
    }).join('\n');
};

/** CatalogueTable: the catalogue measurements, a table per kind, their caveats, and what wasn't measured. */
const catalogueTable: Renderer = ({ show }) => {
    const data = read('catalogue-benchmarks.json');
    if (show === 'caveats') {
        return Object.entries(data.caveats as Record<string, string>).map(([code, text]) => `- \`${code}\`: ${text}`).join('\n');
    }
    if (show === 'notMeasured') {
        return Object.entries(data.notMeasured as Record<string, string>).map(([id, why]) => `- \`${id}\`: ${why}`).join('\n');
    }
    if (show !== 'chat' && show !== 'image' && show !== 'audio') {
        throw new FlattenError(`no catalogue table ${String(show)}`);
    }
    const profiles = data.profiles as Record<string, { name: string; backends: string[] }>;
    const gib = (v: number | null) => (v == null ? '–' : v.toFixed(2));
    const kindName = (k: string) => (k === 'VAD' ? k : k.charAt(0) + k.slice(1).toLowerCase());
    const rows = Object.entries(data.models as Record<string, any>).flatMap(([id, m]) =>
        Object.keys(profiles).flatMap((p) => {
            const byBackend = m.results[p] ?? {};
            return profiles[p].backends.filter((b) => byBackend[b] && byBackend[b][show]).map((b) => {
                const r = byBackend[b];
                const load = [...new Set(Object.values(r.cpuLoad as Record<string, number>).map((v) => v.toFixed(1)))].join(', ');
                const figures = show === 'chat'
                    ? [r.loadSeconds.toFixed(1), r.chat.shortTokPerSec.toFixed(1), r.chat.longTokPerSec.toFixed(1), String(r.chat.prefill8kTokPerSec)]
                    : show === 'image'
                        ? [r.image.secondsPerStep.toFixed(2), r.image.secondsPerImage.toFixed(0), `${r.image.width}×${r.image.height}, ${r.image.steps}`]
                        : [r.loadSeconds.toFixed(1), r.audio.rtf.toFixed(3), r.audio.audioSeconds.toFixed(1)];
                return [`\`${id}\``, ...(show === 'audio' ? [kindName(m.kind)] : []), profiles[p].name, BACKENDS[b] ?? b,
                    gib(r.peakRssGiB), gib(r.peakGpuGiB), ...figures, load, r.caveats.join(', ')];
            });
        }));
    const figureHeads = show === 'chat' ? ['Load s', 'tok/s, short', 'tok/s, ~8k', '8k prefill tok/s']
        : show === 'image' ? ['s/step', 's/image', 'Size, steps'] : ['Load s', 'RTF', 'Audio s'];
    return table(['Model', ...(show === 'audio' ? ['Kind'] : []), 'Machine', 'Backend', 'Peak RSS GiB', 'Peak GPU GiB',
        ...figureHeads, 'CPU load', 'Caveats'], rows);
};

/** FitsTable: what each machine size adds, each model's figure, and the models not measured. */
const fitsTable: Renderer = () => {
    const { placed, notMeasured } = fits(read('catalog.json') as Catalog, read('catalogue-benchmarks.json') as Benchmarks);
    const label = (g: string | undefined) => GROUPS.find((x) => x.id === g)?.label ?? 'Other';
    const gib = (v: number) => v.toFixed(2);
    const rule = TIERS.map((t) => `${usable(t)} of ${t}`).join(', ');
    const tiers = TIERS.map((tier) => {
        const groups = GROUPS.map((g) => ({
            label: g.label,
            models: placed.filter((p) => p.tier === tier && p.group === g.id).sort((a, b) => a.figure.gib - b.figure.gib),
        })).filter((g) => g.models.length);
        const adds = groups.length === 0 ? 'Nothing more measured.' : groups.map((g) =>
            `**${g.label}:** ${g.models.map((p) => `${p.model.id} ${gib(p.figure.gib)}${p.over ? ` (${overLabel()})` : ''}`).join(', ')}`).join('; ');
        return [tierLabel(tier), adds];
    });
    const byGroup = GROUPS.flatMap((g) => placed.filter((p) => p.group === g.id).sort((a, b) => a.figure.gib - b.figure.gib));
    const out = [
        'A model is listed at the smallest machine whose memory holds its measured need with a quarter kept back for the'
            + ` system and your other apps: ${rule} GB. Each size runs everything listed for the sizes above it in the table too.`,
        table(['Memory', 'What it adds (measured need, about, GiB)'], tiers),
        'Each model\'s figure, where it was measured, and its caveats:',
        table(['Model', 'For', 'Need, about, GiB', 'Memory', 'Machine, backend', 'Settings', 'Caveats', 'Listed at'],
            byGroup.map(({ model, group, figure, tier, over }) => [`\`${model.id}\``, label(group), gib(figure.gib),
                figure.source === 'rss' ? 'Peak RSS' : 'GPU rise + peak RSS', `${figure.profile}, ${figure.backend}`,
                figure.settings, figure.caveats.join(', '), over ? overLabel() : tierLabel(tier)])),
    ];
    if (notMeasured.length) {
        out.push('**Not measured**, so not placed:',
            notMeasured.map(({ model, group, why }) => `- \`${model.id}\` (${label(group).toLowerCase()}): ${why}`).join('\n'));
    }
    return out.join('\n\n');
};

/** ModelList: every catalogue model, under its title, with what the page's card shows. */
const modelList: Renderer = () => {
    const catalog = read('catalog.json') as Catalog;
    const short = (rev: string) => (/^[0-9a-f]{40}$/.test(rev) ? rev.slice(0, 8) : rev);
    const entries = catalog.models.map((m) => {
        const lines = [
            `### ${m.title}`,
            '',
            `\`${m.id}\`, run by ${m.engine.name}. ${m.line}`,
            '',
        ];
        if (m.capabilities.length) {
            lines.push(`- Traits: ${m.capabilities.map(traitLabel).join(', ')}`);
        }
        lines.push(
            `- Kind: [${m.kind}](${SITE}${guideFor(m.kind)}), with \`${m.engine.module}\``,
            `- Download: ${formatBytes(m.downloadBytes)}${m.files.length > 1 ? `, ${m.files.length} files` : ''}`,
            `- Memory: ${formatMemory(m.memory)} (${m.memory.note})`,
            `- License: ${licenseLabel(m.license.name)}${m.gated ? ', gated: accept its terms on Hugging Face and set HF_TOKEN' : ''}`
                + `${m.license.note ? ` — ${m.license.note}` : ''}`,
            `- Repo: [${m.hf.repo}](https://huggingface.co/${m.hf.repo}/tree/${m.hf.revision}) at \`${short(m.hf.revision)}\``,
        );
        if (m.aliases.length) {
            lines.push(`- Also: ${m.aliases.map((a) => `\`${a}\``).join(', ')}`);
        }
        lines.push(`- Files: ${m.files.map((f) => `\`${f.file}\` (${f.role}, ${formatBytes(f.bytes)})${f.repo !== m.hf.repo ? ` from ${f.repo}` : ''}`).join('; ')}`,
            `- Pull it: \`fornax pull ${m.id}\``);
        return lines.join('\n');
    });
    return [`${catalog.models.length} models. Each pulls the files listed, at the commit shown.`, ...entries].join('\n\n');
};

/**
 * StudioDownloads: the page reads Studio's latest release from GitHub when the site is built. The Markdown is made from
 * a tagged tree with no network, so it points at the release page instead, and at the package repository's lines for Linux.
 */
const studioDownloads: Renderer = () =>
    `Fornax4j Studio's builds for macOS (Apple silicon) and Linux are on its latest release: ${studioUrl}/releases/latest`
    + `. On Linux, install the \`${STUDIO_PACKAGE}\` package from the Liberation Data package repository instead, so the system's upgrades bring each new version: ${PACKAGES_README}`;

export const COMPONENTS: Record<string, Renderer> = {
    BenchTable: benchTable,
    BackendTable: backendTable,
    BackendMachines: backendMachines,
    CatalogueTable: catalogueTable,
    FitsTable: fitsTable,
    ModelList: modelList,
    StudioDownloads: studioDownloads,
};
