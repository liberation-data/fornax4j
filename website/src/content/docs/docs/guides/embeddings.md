---
title: "Embeddings and reranking"
description: Embed text and rerank documents from Java with Qwen3-Embedding, EmbeddingGemma 2, bge-m3, all-MiniLM-L6-v2, bge-small-en-v1.5, nomic-embed-text and Qwen3-Reranker through llama.cpp, and search your own documents in memory, with no vector database.
---

An embedding model turns a text into a vector, so that texts about the same thing get vectors that point the same way.
A reranker reads a query and a document together and scores how well the document answers it: slower than comparing
vectors, and more accurate. Together they are the retrieval half of RAG: embed your documents once, embed each
question, take the nearest few dozen passages, and rerank those.

Both are a `LlamaModel` loaded in another `Mode`. They run through llama.cpp's pooled embeddings output, the way
`llama-embedding` and `llama-server --embedding` / `--reranking` run them, and Fornax4j's embeddings match
`llama-embedding`'s for the same model and text.

## Embed

all-MiniLM-L6-v2, bge-small-en-v1.5, nomic-embed-text-v1.5, Qwen3-Embedding 0.6B and bge-m3 are in Fornax4j's
[catalogue](/docs/guides/models/#the-catalogue), as `EMBEDDING` sets ([MiniLM and BGE small](#minilm-and-bge-small),
[nomic-embed-text](#nomic-embed-text)), so `fornax pull` fetches each by its name, at the commit the catalogue pins, and so is Qwen3-Reranker 0.6B, as a `RERANK` set ([below](#rerank)). The other embedding and reranking
models on this page aren't, so they have no `fornax pull` name: fetch each by repo and file name, with `fornax pull`
and the same two arguments, or with the Hugging Face CLI. Both use the same Hugging Face cache.

```sh
fornax pull qwen3-embedding-0.6b
```

<!-- snippet: Embeddings#embed -->
```java
import org.liberationdata.fornax.Vectors;
import org.liberationdata.fornax.llama.LlamaModel;
import org.liberationdata.fornax.llama.LlamaModel.EmbedOptions;
import org.liberationdata.fornax.llama.LlamaModel.Mode;
import org.liberationdata.fornax.llama.LlamaModel.Weights;

import java.util.List;

try (var emb = new LlamaModel(Weights.QWEN3_EMBEDDING_0_6B, Mode.EMBED)) {
    List<String> docs = List.of(
            "A pottery fornax fires stoneware at around 1200 to 1300 degrees Celsius.",
            "Nashville is the capital of Tennessee and the home of country music.");
    float[][] d = emb.embed(docs);                                    // one 1024-float vector each, length 1

    String task = "Given a web search query, retrieve relevant passages that answer the query";
    float[] q = emb.embed(List.of("How hot does a fornax get?"), EmbedOptions.query(task))[0];

    var best = Vectors.topK(q, d, 1).get(0);                         // Scored[index=0, score=0.69]
    System.out.println(docs.get(best.index()));
}
```

- **Normalised by default.** Each vector has length 1, so the dot product is the cosine similarity.
  `EmbedOptions.DEFAULT.withNormalize(false)` returns the pooled vector as the model made it.
- **Queries take an instruction; documents don't.** Qwen3-Embedding was trained with
  `Instruct: <task>\nQuery:<query>` for queries, and nothing before documents. `EmbedOptions.query(task)` writes
  that prefix; `EmbedOptions.DEFAULT.withPrefix(...)` puts any other text before each input, for a model with its own format.
- **Batched.** `embed` takes a list, and runs as many texts through the model at once as fit in the context (up to
  256), each as its own sequence. A text embedded with others comes out very slightly different from one embedded
  alone (cosine 0.9999), in `llama-embedding` too: the batch changes the shapes of the GPU kernels.
- **One text fits in the context.** The default context is 2048 tokens, and a longer text fails with an error that
  says so; see [Chunk size](#chunk-size). A BERT model has learnt positions only up to its
  own context length, often 512 tokens, so its context is never more than that, whatever size you ask for.
- **The context grows to fit.** It starts at 512 tokens, and grows when a call needs more (its longest text, or many
  texts at once) up to the context size, so a model that embeds short queries doesn't hold the GPU memory of long
  passages. Growing takes well under a tenth of a second and doesn't change the results.
- **The pooling is the model's.** The GGUF says how to pool the model's outputs into one vector (Qwen3-Embedding
  takes the last token, the end-of-text the tokenizer appends; others take the mean or the first token).
- Text isn't parsed for special tokens: a document that contains `<|im_end|>` embeds those characters as text.

`embeddingSize()` is the vector length. `embeddings(texts, options)` returns the vectors with the tokens the texts
took (the prefix and the tokenizer's end-of-text included), for usage accounting. `embedAsync(texts, options)` runs
`embed` on the model's own thread, and `cancel()` stops a long `embed` with a `CancellationException`: on CPU within
the batch being computed, on a GPU after it.

### EmbeddingGemma 2

Google's EmbeddingGemma 2 is a second embedder: 768-dimension vectors (Qwen3-Embedding's are 1024), 100+ languages
and code, from a smaller model.

```sh
hf download unsloth/embeddinggemma-2-GGUF embeddinggemma-2-Q8_0.gguf
```

<!-- snippet: Embeddings#gemma -->
```java
try (var emb = new LlamaModel(Weights.EMBEDDINGGEMMA_2, Mode.EMBED)) {
    List<String> docs = List.of(
            "A pottery fornax fires stoneware at around 1200 to 1300 degrees Celsius.",
            "Nashville is the capital of Tennessee and the home of country music.");
    float[][] d = emb.embed(docs, EmbedOptions.gemmaDocument());      // 768 floats each, length 1
    float[] q = emb.embed(List.of("How hot does a fornax get?"), EmbedOptions.gemmaQuery("search result"))[0];
    var best = Vectors.topK(q, d, 1).get(0);
}
```

- **Queries and documents both take a prefix.** EmbeddingGemma was trained with `task: <task> | query: <query>` for
  queries and `title: <title> | text: <document>` for documents. `EmbedOptions.gemmaQuery("search result")` and
  `EmbedOptions.gemmaDocument()` (`title: none`) write them; a document with a real title is better embedded as
  `"title: " + title + " | text: " + content` with no prefix. Other tasks are `question answering`, `fact checking`
  and `code retrieval`, and for texts compared with each other, `classification`, `clustering` or
  `sentence similarity` on every text.
- **Shorter vectors.** Its vectors can be cut to their first 512, 256 or 128 numbers to save space (they were trained
  for it), with a little loss of quality down to 256. Normalise them again after cutting
  (`Vectors.normalize(Arrays.copyOf(v, 256))`), and cut queries and documents to the same length.
- **Not in float16.** Google warns that the model's numbers overflow float16, so use the Q8_0 (or BF16) GGUF, not the
  F16 one. The Q8_0 gives finite vectors that match `llama-embedding`'s on Vulkan.
- **Text only.** The repo's `mmproj` files are for embedding images, video and audio in the same space, which Fornax4j
  doesn't do yet.

On Fornax4j's own docs (375 passages of about 800 characters, 16 questions whose answering page is known), the two
embedders find the right page about equally well. EmbeddingGemma 2 put it in the top five for all 16 questions and
first for 11 (mean reciprocal rank 0.83); Qwen3-Embedding 0.6B put it in the top five for 15 and first for 11
(0.82). EmbeddingGemma 2 was faster: 4.3 against 6.9 seconds for the 375 passages on a Radeon 8060S (Vulkan). To run
it yourself, see `scripts/RetrievalEval.java`.

### bge-m3

BAAI's bge-m3 is for retrieval across languages: a text and its translation embed close together, so a question in
one language finds passages in another. 1024-dimension vectors, 100+ languages, from a 0.6 GB GGUF. MIT.

```sh
fornax pull bge-m3
```

Load it as the others, `new LlamaModel(Weights.BGE_M3, Mode.EMBED)`, or by name: `fornax.embedder("bge-m3")`, or
`"model": "bge-m3"` on Fornax4j Server's `/v1/embeddings`.

- **No prefix.** Queries and documents are embedded as they are, with `EmbedOptions.DEFAULT`.
- **Dense vectors only.** The GGUF pools the first token (CLS), as bge-m3's dense retrieval does; its sparse and
  multi-vector outputs aren't there.
- **All 1024 numbers.** Unlike Qwen3-Embedding it isn't trained to be cut short (Matryoshka), so keep the whole
  vector: on Fornax4j Server, leave `dimensions` out.

On a Radeon 8060S (Vulkan), an English sentence scored a cosine of 0.73 with its French translation and 0.80 with its
German one, against 0.36 or less with unrelated sentences. `BgeM3IT` prints these cosines
(`./gradlew :fornax-llama:test --tests '*BgeM3IT' -Pfornax.backend=vulkan`, with the model downloaded).

### MiniLM and BGE small

Two small English BERT models, both smaller than nomic-embed-text, giving 384 dimensions and taking no prefix:

| Name | Size | Reads | License |
|------|------|-------|---------|
| `all-minilm-l6-v2` | 25 MB, 22M parameters | short passages: trained on up to 128 tokens | Apache-2.0 |
| `bge-small-en-v1.5` | 37 MB, 33M parameters | 512 tokens | MIT |

- **all-MiniLM-L6-v2** is the sentence-transformers model, mean pooled. It was trained on texts of up to 128 tokens,
  and sentence-transformers cuts a text at 256, so embed short passages with it. Fornax4j takes a text whole, up to
  512 tokens, so a text longer than 256 tokens gets a different vector from sentence-transformers'.
- **bge-small-en-v1.5** is BAAI's small English model, which pools the first token (CLS).

Each has 512 positions, so its context is never more than 512 tokens, whatever context is asked for, and a longer
text is refused as longer than its context: split long texts first. Both are English only; for other languages, take
Qwen3-Embedding or bge-m3. Each matches sentence-transformers on the model's original weights (a cosine above 0.99 on
every text; `SmallEmbeddingsIT` checks it).

```sh
fornax pull bge-small-en-v1.5
```

Load one by name, `fornax.embedder("all-minilm-l6-v2")`, `"model": "bge-small-en-v1.5"` on Fornax4j Server's
`/v1/embeddings`, or as `new LlamaModel(Weights.ALL_MINILM_L6_V2, Mode.EMBED)` or
`new LlamaModel(Weights.BGE_SMALL_EN_V1_5, Mode.EMBED)`.

### nomic-embed-text

`nomic-embed-text-v1.5` is an English model of 146 MB (137M parameters) that gives 768 dimensions and reads 2048 tokens. It matches sentence-transformers on the model's
original weights (a cosine of 0.998 or more on every text; `SmallEmbeddingsIT` checks it).

```sh
fornax pull nomic-embed-text-v1.5
```

Load it by name, `fornax.embedder("nomic-embed-text-v1.5")`, `"model": "nomic-embed-text-v1.5"` on Fornax4j Server's
`/v1/embeddings`, or as `new LlamaModel(Weights.NOMIC_EMBED_TEXT_V1_5, Mode.EMBED)`.

nomic-embed-text (Apache-2.0) reads long texts, and was trained with a prefix on every text: embed queries with
`EmbedOptions.nomicQuery()` and documents with `EmbedOptions.nomicDocument()`. Its vectors can be cut to their first
512, 256, 128 or 64 numbers, normalised again after. It is English only. For other languages, take Qwen3-Embedding or
bge-m3.

## Rerank

Qwen3-Reranker 0.6B is in the catalogue as `qwen3-reranker-0.6b`, pinned to a commit and its sha256, so it is known by
that name as the embedding models are: `fornax pull qwen3-reranker-0.6b` fetches it, `Fornax.open().reranker("qwen3-reranker-0.6b")`
reranks with it, and so does a server's `/v1/rerank` with `"model": "qwen3-reranker-0.6b"`, or with no `model` at all,
as it is the route's default, as `qwen3-embedding-0.6b` is the embeddings route's (a default downloads nothing: pull it
first). Fornax4j Studio offers it
under a Fornax4j Server's models, not on your own computer, as it runs rerankers and embedding models only on a server.

```sh
fornax pull qwen3-reranker-0.6b
```

<!-- snippet: Embeddings#rerank -->
```java
import org.liberationdata.fornax.Scored;

try (var rr = new LlamaModel(Weights.QWEN3_RERANKER_0_6B, Mode.RERANK)) {
    List<Scored> ranked = rr.rerank("How hot does a fornax get?", List.of(
            "A pottery fornax fires stoneware at around 1200 to 1300 degrees Celsius.",
            "Nashville is the capital of Tennessee and the home of country music.",
            "A fornax is a thermally insulated chamber."));
    // best first: [Scored[index=0, score=0.997], Scored[index=2, score=0.564], Scored[index=1, score=0.00002]]
}
```

`rerank` returns every document's score, best first; `index` is the document's position in the list you passed. Fornax4j
builds each pair's prompt as `llama-server`'s `/rerank` does, from the reranker GGUF's own `rerank` template, and for
Qwen3-Reranker a score is the probability, 0 to 1, that the document answers the query (a near-even one moves by a few
hundredths depending on what else is in the batch). Its template asks with Qwen's web-search instruction ("Given a web
search query, retrieve relevant passages that answer the query"), and its scores match Qwen's own recipe on the original
weights: for "What do quantum computers use?" and four short documents, the one about qubits scores 0.9993 (0.9994 in
transformers) and the others 0.0002 or less, as they do there (`RerankerByNameIT`, on the CPU). As in `llama-server`, the filled-in prompt is parsed for special
tokens, so keep chat-template markers such as `<|im_end|>` out of queries and documents. `rerankAsync(query,
documents)` runs it on the model's thread, and `cancel()` stops it: on CPU within the batch being computed, on a GPU
after it.

### Qwen3-Reranker 4B

A bigger reranker, for a machine with the memory: `Weights.QWEN3_RERANKER_4B`, loaded the same way. On Qwen's own
benchmarks it is clearly more accurate than the 0.6B (MTEB-R 69.8 against 65.8, multilingual 72.7 against 66.4, code
81.2 against 73.4), and it costs about five times the time and four times the memory: reranking 20 passages of about 800
characters on a Radeon 8060S (Vulkan) at the default context took 5.3 GB of GPU memory, against the 0.6B's 1.3 GB (the
peak `scripts/gpu-memory.sh` reports around the `RetrievalEval rerank` run below, given one reranker at a time). Either
fits a 32 GB machine alongside a chat model.

```sh
hf download Voodisss/Qwen3-Reranker-4B-GGUF-llama_cpp Qwen3-Reranker-4B.Q8_0.gguf
```

Qwen publishes no GGUF of it, so this is a community conversion with llama.cpp's own script; it has the classifier
head and the `rerank` template the 0.6B has, and its scores match `llama-embedding`'s on the same file. On Fornax4j's
own docs it didn't beat the 0.6B: reranking Qwen3-Embedding's nearest 20 for 16 questions, the 0.6B put the answering
page first for 12 (mean reciprocal rank 0.87) and the 4B for 11 (0.83), in 9.7 and 49.8 seconds on a Radeon 8060S.
Questions that easy leave little to gain; try both on your own documents (`scripts/RetrievalEval.java rerank`, with
`-Ddocs=` and your own questions in its `Q`).

## Chunk size

In EMBED and RERANK mode the context caps the longest text a call takes (for `rerank`, the query and one document
together). It doesn't change the results: a 300-token passage gives the same vector at a context of 2048 as at 8192.
What it does change is GPU memory, because llama.cpp works through the whole context at once in these modes and
reserves memory for all of it: a 0.6B reranker takes about 2.7 GB at 2048 tokens and 10.8 GB at 8192. The context
grows only as far as the calls need, so the context size is the most it can take.

So split documents into passages before you embed them, and size the context to your longest passage:

- **2048 tokens, the default, is about 1,500 English words or 8,000 characters.** That's far longer than a
  typical retrieval passage, so most applications never change it.
- **Passages of a few hundred tokens usually retrieve better than whole documents.** One vector stands for the whole
  text, so a long text that covers several topics matches each of them weakly. The `search` example below splits
  files into passages of about 800 characters (around 200 tokens), on paragraph boundaries. Overlapping passages a
  little keeps a sentence that falls across a boundary findable from either side.
- **For longer passages, set the context yourself:**
  `new LlamaModel(Weights.QWEN3_EMBEDDING_0_6B, -1, 8192, Mode.EMBED)` (`-1` puts every layer on the GPU).
  Qwen3-Embedding and Qwen3-Reranker take up to 32k tokens. Budget the memory: several pooled models
  with large contexts, alongside a chat model, can fill a 32 GB machine.
- **Count tokens, not characters, when it's close.** English runs about four characters to a token; code, non-Latin
  scripts and numbers run fewer.

## Search a folder

`Vectors` (in `fornax-core`) is all the search there is: `topK(query, vectors, k)` scans the vectors for the k most
similar by cosine. A scan over 200,000 1024-float vectors takes about 0.2 s on one core, so many applications
don't need a vector database: keep the vectors in memory, or save them next to the documents.
`Vectors` also has `cosine`, `dot`, `normalize`, and `rank(scores)` (indexes sorted by score).

The `search` example does the whole thing over a folder of `.txt` and `.md` files: splits them into passages of
about 800 characters, embeds them, takes the 20 nearest to the question, reranks them, and prints the best five
with their file and line.

```sh
./gradlew search --args='docs "Why does a long video lose the GPU on Vulkan?"'
./gradlew search --args='my-notes "what did we decide about pricing?"' -Pk=10 -Prerank=false
```

## Speed

On a Radeon 8060S (Strix Halo) with the Vulkan build, Qwen3-Embedding 0.6B (Q8_0) embeds about 420 short passages
a second (about 20 tokens each, 256 to a batch), about what `llama-embedding` does on the same machine and texts;
800-character passages go at about 50 a second.

## Errors

A model loaded for one mode can't do the others: `embed` on a chat model, or `chat` on an embedding model, throws an
`IllegalStateException` that names the mode to load it with. Loading a model in a mode it wasn't made for fails too:
an embedding GGUF as `Mode.RERANK` ("not a reranker"), a reranker as `Mode.EMBED`, or a chat model with no pooling
type as `Mode.EMBED`.
