Chat templates for the native tests (`thinking_budget.sh`, `gemma4_no_thought.sh`), each a model's own,
`tokenizer.chat_template` read unchanged from its GGUF. Only those that llama.cpp's copy in `models/templates` doesn't
match are kept here; the tests read the rest from llama.cpp.

| File | From | Licence |
|---|---|---|
| `ggml-org-gemma-4-E4B-it.jinja` | [ggml-org/gemma-4-E4B-it-GGUF](https://huggingface.co/ggml-org/gemma-4-E4B-it-GGUF), Google's Gemma 4 E4B | Apache 2.0 |
| `Qwen-Qwen3-0.6B.jinja` | [Qwen/Qwen3-0.6B-GGUF](https://huggingface.co/Qwen/Qwen3-0.6B-GGUF), Alibaba's Qwen3 | Apache 2.0 |
| `unsloth-Qwen3.5-4B.jinja` | [unsloth/Qwen3.5-4B-GGUF](https://huggingface.co/unsloth/Qwen3.5-4B-GGUF), Alibaba's Qwen3.5 | Apache 2.0 |
| `unsloth-DeepSeek-R1-Distill-Qwen-32B.jinja` | [unsloth/DeepSeek-R1-Distill-Qwen-32B-GGUF](https://huggingface.co/unsloth/DeepSeek-R1-Distill-Qwen-32B-GGUF), DeepSeek's R1 distill | MIT |
