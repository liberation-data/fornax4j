# Writes the reference Fornax4j's Florence-2 (fornax-onnx's Florence2, #752) is checked against, from transformers' own
# Florence-2 (Florence2ForConditionalGeneration, no model code from the Hub) on florence-community/Florence-2-base, in
# fp32 on the CPU, with its processor's Pillow backend (CLIPImageProcessorPil):
#
#   fornax-onnx/src/test/resources/florence2/reference.json   Florence2IT: per image, a sample of the pixels and of the
#       vision features, and per task and beam count the prompt's ids, the generated ids, the decoded text and the
#       post-processed answer, with transformers' time
#   fornax-onnx/src/test/resources/florence2/tokenizer.json   ByteLevelBpeTest: texts and their ids, ids and their text
#   fornax-onnx/src/test/resources/florence2/answers.json     Florence2Test: generated texts and the processor's answer
#
# and, with --full DIR, each image's whole pixel tensor and vision features as little-endian float32 files
# (<image>.florence2.pixels.f32, <image>.florence2.features.f32) for Florence2IT's -Pfornax.vision.ref.
#
#   python3 -m venv /tmp/fl && /tmp/fl/bin/pip install transformers torch pillow
#   ./gradlew :fornax-onnx:test --tests '*Florence2IT'   # draws the test scene to fornax-onnx/build/florence2/scene.png
#   HF_HUB_OFFLINE=1 /tmp/fl/bin/python scripts/florence2-reference.py fornax-onnx/build/florence2/scene.png [--full DIR]
#
# The ONNX export (onnx-community/Florence-2-base) has the original 51289-token vocabulary; the transformers conversion
# pads its embeddings to 51328 rows. Beam search's log-softmax runs over every row, so the padding shifts the beams'
# scores a little: the reference's language-model head is cut back to the original 51289 rows (pass --padded to keep
# them, and see what changes).
import argparse
import hashlib
import json
import pathlib
import re
import sys
import time

import numpy as np
import PIL
import torch
import transformers
from PIL import Image
from transformers import AutoProcessor, Florence2ForConditionalGeneration

REPO, COMMIT = "florence-community/Florence-2-base", "00921df66db728a9ceb750f5eca43e5c203a2051"
ROOT = pathlib.Path(__file__).resolve().parent.parent
OUT = ROOT / "fornax-onnx/src/test/resources/florence2"
TASKS = ["<OD>", "<CAPTION>", "<DETAILED_CAPTION>", "<MORE_DETAILED_CAPTION>", "<DENSE_REGION_CAPTION>", "<OCR>",
         "<OCR_WITH_REGION>"]
# greedy and 3 beams for these; the generation config's 3 beams for the rest
BOTH = ["<OD>", "<CAPTION>"]
MAX_NEW_TOKENS = 1024
# every n-th value of the pixels and the features, kept in reference.json
PIXEL_STRIDE, FEATURE_STRIDE = 3989, 1009

args = argparse.ArgumentParser()
args.add_argument("scene", help="the PNG of the scene Florence2IT draws")
args.add_argument("--full", help="a directory for the whole pixel and feature tensors")
args.add_argument("--padded", action="store_true", help="keep the conversion's padded vocabulary in the head")
args.add_argument("--threads", type=int, default=8)
a = args.parse_args()
torch.set_num_threads(a.threads)

processor = AutoProcessor.from_pretrained(REPO, revision=COMMIT, backend="pil")
model = Florence2ForConditionalGeneration.from_pretrained(REPO, revision=COMMIT, dtype=torch.float32).eval()
VOCAB = 51289
if not a.padded:
    head = torch.nn.Linear(model.lm_head.in_features, VOCAB, bias=False)
    head.weight = torch.nn.Parameter(model.lm_head.weight[:VOCAB].detach().clone())
    model.lm_head = head
tokenizer = processor.tokenizer

IMAGES = [("scene", pathlib.Path(a.scene)), ("splash", ROOT / "website/src/assets/splash.jpg"),
          ("share-card", ROOT / "website/src/assets/share-card.jpg")]


def dumps(o):
    """JSON with one value per line, but a list of numbers on one line."""
    text = json.dumps(o, indent=1, ensure_ascii=False)
    return re.sub(r"\[\s*(-?[\d.eE+-]+(?:,\s*-?[\d.eE+-]+)*)\s*\]",
                  lambda m: "[" + ", ".join(x.strip() for x in m.group(1).split(",")) + "]", text) + "\n"


def floats(t, stride):
    return [float(f"{x:.7g}") for x in t.flatten()[::stride].tolist()]


images = []
for name, path in IMAGES:
    image = Image.open(path).convert("RGB")
    entry = {"name": name, "width": image.width, "height": image.height,
             "rgbSha256": hashlib.sha256(image.tobytes()).hexdigest(), "runs": []}
    with torch.no_grad():
        pixels = processor(images=image, text="<OD>", return_tensors="pt")["pixel_values"]
        start = time.perf_counter()
        features = model.get_image_features(pixels).pooler_output
        entry["visionSeconds"] = round(time.perf_counter() - start, 3)
    entry["pixels"] = {"shape": list(pixels.shape), "stride": PIXEL_STRIDE, "values": floats(pixels, PIXEL_STRIDE)}
    entry["features"] = {"shape": list(features.shape), "stride": FEATURE_STRIDE,
                         "values": floats(features, FEATURE_STRIDE)}
    if a.full:
        full = pathlib.Path(a.full)
        full.mkdir(parents=True, exist_ok=True)
        pixels.numpy().astype("<f4").tofile(full / f"{name}.florence2.pixels.f32")
        features.numpy().astype("<f4").tofile(full / f"{name}.florence2.features.f32")
    for task in TASKS:
        inputs = processor(images=image, text=task, return_tensors="pt")
        prompt = [i for i in inputs["input_ids"][0].tolist() if i != processor.image_token_id]
        for beams in ([1, 3] if task in BOTH else [3]):
            with torch.no_grad():
                start = time.perf_counter()
                ids = model.generate(input_ids=inputs["input_ids"], pixel_values=inputs["pixel_values"],
                                     attention_mask=inputs["attention_mask"], max_new_tokens=MAX_NEW_TOKENS,
                                     num_beams=beams, do_sample=False)
                seconds = time.perf_counter() - start
            text = processor.batch_decode(ids, skip_special_tokens=False)[0]
            answer = processor.post_process_generation(text, task=task, image_size=(image.width, image.height))[task]
            entry["runs"].append({"task": task, "beams": beams, "maxNewTokens": MAX_NEW_TOKENS, "prompt": prompt,
                                  "ids": ids[0].tolist(), "text": text, "answer": answer,
                                  "seconds": round(seconds, 3)})
            print(f"{name} {task} beams={beams}: {len(ids[0])} tokens in {seconds:.1f} s: {text[:100]}", flush=True)
    images.append(entry)

meta = {"transformers": transformers.__version__, "torch": torch.__version__, "pillow": PIL.__version__,
        "model": f"{REPO}@{COMMIT}", "dtype": "float32", "device": "cpu", "threads": a.threads,
        "vocabulary": "padded" if a.padded else VOCAB}
OUT.mkdir(parents=True, exist_ok=True)
(OUT / ("reference-padded.json" if a.padded else "reference.json")).write_text(
    dumps({"reference": meta, "images": images}), encoding="utf-8")
if a.padded:
    sys.exit()

# The tokenizer: what the prompts and the Florence2 class's own inputs need, and the byte-level edge cases.
TEXTS = ["<s>What does the image describe?</s>", "<s>Locate the objects with category name in the image.</s>",
         "Hello world", " Hello  world ", "a\tb\nc\r\nd", "don't you'll we've I'm she'd they're it's",
         "naïve café, Ελληνικά, Кириллица, 日本語のテキスト", "emoji 🙂👍🏽 and ZWJ 👨‍👩‍👧", "numbers 1234567 3.14 -42",
         "<loc_0><loc_999>car<loc_12><loc_34><loc_56><loc_78>", "a<pad>b</s>c<s>", "x <mask> y", "  \u00a0\u2003 spaces",
         "line one\n\nline two\n", "trailing space ", "<OCR> <od></od> <unk>", "C:\\path\\to\\file.txt",
         "https://example.com/a?b=c&d=e", "UPPER lower MiXeD", "\u0000\u0007 control", "e\u0301 combining",
         "OPEN GENERATIVE MODELS FOR THE JVM", "fornax4j"]
cases = [{"text": t, "ids": tokenizer(t, add_special_tokens=False)["input_ids"]} for t in TEXTS]
# ids that split a character's UTF-8 bytes, which the decoder replaces, and added tokens between the bytes
ids_cases = [[0, 2], [2, 0, 574, 22486, 2], [4958, 30584, 2], [50265, 51288, 50269, 51268, 4], [36714, 50269, 36714]]
ids_cases += [tokenizer(t, add_special_tokens=False)["input_ids"] for t in ["🙂 ok", "日本"]]
ids_cases += [tokenizer("🙂", add_special_tokens=False)["input_ids"][:1], tokenizer("日本", add_special_tokens=False)["input_ids"][:-1]]
decodes = [{"ids": ids, "text": tokenizer.decode(ids, skip_special_tokens=False)} for ids in ids_cases]
(OUT / "tokenizer.json").write_text(dumps(
    {"reference": {"transformers": transformers.__version__, "tokenizer": f"{REPO}@{COMMIT}"},
     "encode": cases, "decode": decodes}), encoding="utf-8")

# The processor's post-processing on texts made for it: each task's form, and the odd ones a model can produce.
SIZES = [(640, 640), (1536, 1024), (1200, 630), (333, 777)]
TEXTS = {
    "<OD>": ["</s><s>car<loc_52><loc_333><loc_448><loc_701>car<loc_500><loc_300><loc_998><loc_640>person<loc_0><loc_0>"
             "<loc_999><loc_999></s>",
             "</s><s>wheel<loc_10><loc_20><loc_30><loc_40><loc_50><loc_60><loc_70><loc_80>  café sign <loc_1><loc_2>"
             "<loc_3><loc_4></s><pad><pad>",
             "</s><s>no boxes at all</s>", "</s><s>box<loc_900><loc_800><loc_100><loc_200></s>",
             "</s><s><loc_1><loc_2><loc_3><loc_4>orphan<loc_5></s>", "</s><s>a<obj>b<loc_1><loc_2><loc_3><loc_4></s>"],
    "<DENSE_REGION_CAPTION>": ["</s><s>a red car parked<loc_100><loc_200><loc_300><loc_400>the sky<loc_0><loc_0>"
                               "<loc_999><loc_300></s>"],
    "<CAPTION>": ["</s><s>A fire burns in a brick kiln.</s>", "</s><s>  spaced  <pad></s>"],
    "<OCR>": ["</s><s>fornax4jOPEN GENERATIVE MODELS FOR THE JVM</s>"],
    "<OCR_WITH_REGION>": ["</s><s>fornax4j<loc_250><loc_500><loc_750><loc_500><loc_750><loc_700><loc_250><loc_700>"
                          " OPEN MODELS <loc_1><loc_2><loc_3><loc_4><loc_5><loc_6><loc_7><loc_8>tail<loc_1></s>",
                          "</s><s><loc_1><loc_2><loc_3><loc_4><loc_5><loc_6><loc_7><loc_8>x<loc_9><loc_9><loc_9>"
                          "<loc_9><loc_9><loc_9><loc_9><loc_9></s>"],
}
answers = []
for task, texts in TEXTS.items():
    for text in texts:
        for size in SIZES:
            answers.append({"task": task, "text": text, "width": size[0], "height": size[1],
                            "answer": processor.post_process_generation(text, task=task, image_size=size)[task]})
# the processor dequantizes in float32: every bin at these sizes is compared with the same sum in Python's float64,
# and kept where the two truncate differently (at transformers 5.26 none do), with every 97th bin besides
bins = []
for size in [640, 1536, 1024, 1200, 630, 333, 777, 1000, 3, 4096]:
    q = torch.arange(1000).reshape(-1, 4)   # every bin, as boxes of 4 on a square image
    dq = processor.post_processor.dequantize(q, size=(size, size)).flatten().tolist()
    for b in range(1000):
        if int((b + 0.5) * (size / 1000)) != dq[b] or b % 97 == 0:
            bins.append([size, b, dq[b]])
(OUT / "answers.json").write_text(dumps(
    {"reference": {"transformers": transformers.__version__, "processor": f"{REPO}@{COMMIT}"},
     "answers": answers, "dequantized": bins}), encoding="utf-8")
print(f"wrote {OUT}")
