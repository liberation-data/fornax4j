# Writes fornax-llama/src/test/resources/rerank/qwen3-reranker-0.6b.txt (#745): the reference RerankerByNameIT checks
# the catalogue's Qwen3-Reranker 0.6B GGUF against, from transformers on the original weights (not the GGUF), by the
# recipe on Qwen's model card: the probability of the "yes" logit against "no" at the last token.
#
#   python3 -m venv /tmp/st && /tmp/st/bin/pip install torch transformers
#   /tmp/st/bin/python scripts/qwen3-reranker-reference.py
#
# Written with transformers 5.27 and torch 2.15 (CPU, float32), Qwen/Qwen3-Reranker-0.6B at the commit below.
import pathlib

import torch
from transformers import AutoModelForCausalLM, AutoTokenizer

REPO, COMMIT = "Qwen/Qwen3-Reranker-0.6B", "e61197ed45024b0ed8a2d74b80b4d909f1255473"
INSTRUCT = "Given a web search query, retrieve relevant passages that answer the query"
QUERY = "What do quantum computers use?"
# Keep these in step with RerankerByNameIT.
DOCUMENTS = ["The cat sits on the mat.",
             "A dog is playing in the park.",
             "Quantum computers use qubits to perform calculations.",
             "Fornax runs language models inside the Java process."]
PREFIX = ("<|im_start|>system\nJudge whether the Document meets the requirements based on the Query and the Instruct "
          "provided. Note that the answer can only be \"yes\" or \"no\".<|im_end|>\n<|im_start|>user\n")
SUFFIX = "<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n"
HEADER = """\
# Qwen3-Reranker 0.6B's own scores, the reference RerankerByNameIT checks the catalogue's GGUF against (#745).
# From transformers on the original weights (Qwen/Qwen3-Reranker-0.6B, not the GGUF), by the recipe on Qwen's model
# card: each pair in the reranker's prompt (the system line "Judge whether the Document meets the requirements ...",
# then "<Instruct>: {instruct}\\n<Query>: {query}\\n<Document>: {document}", then an empty think block), and the score
# P(yes), the softmax over the "no" and "yes" logits at the last token. The same scale as Fornax4j's: llama.cpp's rank
# pooling gives sigmoid(yes - no), which is that softmax.
# A line is: query, instruct, or a document's score, then a tab, then the text.
"""

tok = AutoTokenizer.from_pretrained(REPO, revision=COMMIT, padding_side="left")
lm = AutoModelForCausalLM.from_pretrained(REPO, revision=COMMIT, dtype=torch.float32).eval()
yes, no = tok.convert_tokens_to_ids("yes"), tok.convert_tokens_to_ids("no")
texts = [PREFIX + f"<Instruct>: {INSTRUCT}\n<Query>: {QUERY}\n<Document>: {d}" + SUFFIX for d in DOCUMENTS]
with torch.no_grad():
    batch = tok(texts, padding=True, return_tensors="pt")
    last = lm(**batch).logits[:, -1, :]
    scores = torch.log_softmax(torch.stack([last[:, no], last[:, yes]], dim=1), dim=1)[:, 1].exp()
lines = [f"query\t{QUERY}", f"instruct\t{INSTRUCT}"] + [f"{float(s):.6f}\t{d}" for s, d in zip(scores, DOCUMENTS)]
out = pathlib.Path(__file__).resolve().parent.parent / "fornax-llama/src/test/resources/rerank/qwen3-reranker-0.6b.txt"
out.write_text(HEADER + "\n".join(lines) + "\n")
print(out)
