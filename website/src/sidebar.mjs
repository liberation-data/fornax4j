// @ts-check
// The docs sidebar, which astro.config.mjs gives Starlight: its sections, and each page in order. It must list exactly
// the docs pages (src/content/docs/docs/), as Starlight fails on an entry with no page, so it is part of the docs, not
// of the site's config. A page main has that the latest release hasn't gets a Next badge (`badge: 'Next'`), which
// llms.txt and llms-full.txt read too (src/lib/docs-markdown.ts sidebarOf and nextPagesOf read this file's text).
export const sidebar = [
    {
        label: 'Start here',
        items: [
            { label: 'Introduction', link: '/docs/' },
            { slug: 'docs/getting-started' },
            { slug: 'docs/models' },
            { slug: 'docs/compare', badge: 'Next' },
            'docs/platforms',
            'docs/gpu-drivers',
            'docs/maven-and-gradle'
        ]
    },
    {
        label: 'Guides',
        items: [
            { slug: 'docs/guides/language-models' },
            'docs/guides/vision',
            'docs/guides/embeddings',
            'docs/guides/detection',
            'docs/guides/onnx',
            { slug: 'docs/guides/jitllm' },
            { slug: 'docs/guides/speech' },
            { slug: 'docs/guides/speech-to-text' },
            { slug: 'docs/guides/stem-separation' },
            'docs/guides/audio-decoding',
            { slug: 'docs/guides/images' },
            { slug: 'docs/guides/video' },
            { slug: 'docs/guides/songs' },
            { slug: 'docs/guides/models' },
            { slug: 'docs/guides/bring-any-model' },
            { slug: 'docs/guides/cli' },
            { slug: 'docs/guides/claude-code' },
            { slug: 'docs/guides/local-model-server' },
            { slug: 'docs/guides/openai-server' },
            { slug: 'docs/guides/server-plugins' },
            { slug: 'docs/guides/fornax-api' },
            { slug: 'docs/guides/shared-server-config' },
            { slug: 'docs/guides/model-pool' },
            { slug: 'docs/guides/threading' },
            { slug: 'docs/guides/isolation' },
            { slug: 'docs/guides/dispatch' },
            { slug: 'docs/guides/gpu-backends' }
        ]
    },
    { label: 'Benchmarks', items: [{ slug: 'docs/benchmarks' }, 'docs/catalogue-benchmarks'] },
    { label: 'Troubleshooting', items: [{ slug: 'docs/troubleshooting' }] },
    { label: 'Reference', items: [{ slug: 'docs/reference' }, { slug: 'docs/sharing', badge: 'Next' }] }
];
