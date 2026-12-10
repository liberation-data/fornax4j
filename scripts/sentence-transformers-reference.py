# Writes fornax-llama/src/test/resources/embeddings/<model>.txt for nomic-embed-text (#745): the reference
# NomicEmbeddingsIT compares Fornax4j's embeddings with, from sentence-transformers on the model's original weights (not
# the GGUF), so it checks the conversion as well as Fornax4j. One line per text, as scripts/embedding-reference.sh
# writes them: the text with its prefix written out (with \n for a newline), a tab, then the normalised embedding.
#
#   python3 -m venv /tmp/st && /tmp/st/bin/pip install sentence-transformers
#   /tmp/st/bin/python scripts/sentence-transformers-reference.py [nomic-embed-text-v1.5]
#
# No model code is taken from the Hub (trust_remote_code=False): nomic-embed-text-v1.5 runs on transformers' own
# NomicBERT, which needs transformers 5 or later.
import pathlib
import sys

from sentence_transformers import SentenceTransformer

# Each model's original weights, at the commit checked, and the prefixes its card asks for.
MODELS = {
    "nomic-embed-text-v1.5": ("nomic-ai/nomic-embed-text-v1.5", "search_document: ", "search_query: "),
}
# Two documents, then a query the first answers; keep them in step with NomicEmbeddingsIT.
DOCUMENTS = ["The kiln fires clay into stoneware at about 1200 degrees Celsius.",
             "Nashville is the capital of Tennessee and the home of country music."]
QUERY = "How hot does a kiln get?"

name = sys.argv[1] if len(sys.argv) > 1 else "nomic-embed-text-v1.5"
repo, document, query = MODELS[name]
texts = [document + d for d in DOCUMENTS] + [query + QUERY]
model = SentenceTransformer(repo, device="cpu", trust_remote_code=False)
vectors = model.encode(texts, normalize_embeddings=True)
out = pathlib.Path(__file__).resolve().parent.parent / "fornax-llama/src/test/resources/embeddings" / (name + ".txt")
with open(out, "w", encoding="utf-8") as f:
    for text, v in zip(texts, vectors):
        f.write(text.replace("\n", "\\n") + "\t" + " ".join(f"{x:.7f}" for x in v) + "\n")
print(f"{out}: {len(texts)} texts, {vectors.shape[1]} dimensions")
