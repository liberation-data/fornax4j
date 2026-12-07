/**
 * The landing page's Engines strip: one tile per Fornax module, in the page's order. A model card's engine badge links
 * to its module's tile (`engineAnchor`), so every module catalog.json names needs a tile here; catalog.test.ts checks
 * that. fornax-demucs has a tile but no catalogue model: its stems models load by name from the module.
 */
export interface EngineTile {
    /** What the module makes, for people: "Text". */
    kind: string;
    /** The Gradle artifact: "fornax-llama". */
    module: string;
    /** The engine it binds, and where that engine lives. */
    engine: string;
    url: string;
}

export const ENGINES: EngineTile[] = [
    { kind: 'Text, vision and speech to text', module: 'fornax-llama', engine: 'llama.cpp', url: 'https://github.com/ggml-org/llama.cpp' },
    { kind: 'Speech', module: 'fornax-tts', engine: 'llama.cpp', url: 'https://github.com/ggml-org/llama.cpp' },
    { kind: 'Images and video', module: 'fornax-sd', engine: 'stable-diffusion.cpp', url: 'https://github.com/leejet/stable-diffusion.cpp' },
    { kind: 'Songs', module: 'fornax-acestep', engine: 'acestep.cpp', url: 'https://github.com/ServeurpersoCom/acestep.cpp' },
    { kind: 'Songs', module: 'fornax-yue2', engine: 'yue2.cpp', url: 'https://github.com/ServeurpersoCom/yue2.cpp' },
    { kind: 'Transcripts', module: 'fornax-whisper', engine: 'whisper.cpp', url: 'https://github.com/ggml-org/whisper.cpp' },
    { kind: 'Stems', module: 'fornax-demucs', engine: 'stems.cpp', url: 'https://github.com/betweentwomidnights/stems.cpp' },
    { kind: 'Detection', module: 'fornax-onnx', engine: 'ONNX Runtime', url: 'https://onnxruntime.ai/' },
];

/** A module's tile's id, the same on every page: "engine-llama" for fornax-llama. */
export const engineAnchor = (module: string): string => `engine-${module.replace(/^fornax-/, '')}`;
