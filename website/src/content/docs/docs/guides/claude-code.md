---
title: Skills for Claude Code
description: A plugin that lets Claude Code run open models on your own machine with Fornax4j. Try local models against your own prompts and tools, make images, speech and songs, transcribe audio and read images.
---

A plugin for [Claude Code](https://claude.com/claude-code) that gives Claude seven skills, to find open models and run
them on your own machine with Fornax4j. The models need no API key.

## Installing it

```sh
claude plugin marketplace add liberation-data/fornax4j --sparse .claude-plugin plugins
claude plugin install fornax4j@fornax4j
```

Keep `--sparse`: it fetches under 1 MB. Without it you get the whole repository, about 190 MB with the website and
videos. Skills load when a Claude Code session starts, so start a new one.

You also need:

- **Either of these:**
  - [the `fornax` command](/docs/guides/cli/#installing-it), 0.3.14 or newer, on your `PATH` (an older one is passed over for JBang)
  - [JBang](https://www.jbang.dev), which runs Fornax4j from Maven Central, so you don't install `fornax` itself
- **A supported machine:** see [platforms](/docs/platforms/) and [GPU drivers](/docs/gpu-drivers/). The skills have been
  tested on Linux. Their scripts need a POSIX shell, and they haven't been tried on macOS or Windows.
- **For `try-model`**, also either Java 22 or newer, or JBang.

To update, then start a new session:

```sh
claude plugin marketplace update fornax4j
claude plugin update fornax4j@fornax4j
```

To remove it: `claude plugin uninstall fornax4j@fornax4j`.

## What to ask for

Ask in your own words and Claude picks the skill, or name it, as in `/fornax4j:image a brick kiln at dusk`.

| Skill | Ask for something like | Starts with |
|---|---|---|
| **models** | "Which local models do I have, and what could I use for transcription?" | the catalogue |
| **try-model** | "Would a local model handle these tools? Try two of the ones I have." | the models you've downloaded |
| **image** | "Draw a hero image for this page, locally." | `flux2-klein`; `qwen-image-edit` for edits |
| **speech** | "Read this README aloud into a WAV." | `kokoro` |
| **transcribe** | "What's said in this recording?" | `whisper-base.en` |
| **see** | "Read the totals off these receipts without uploading them." | `qwen3-vl-4b`; `paddleocr-vl`, `glm-ocr`, `lightonocr-2-1b` or `ocria-1` for text |
| **song** | "Write a 30-second jingle for the demo." | `ace-step-turbo` |

Claude can look at an image it made, but it can't hear speech or songs, so listen to those yourself. Check numbers and
names in transcripts and in text read from images: models misread them.

## Trying a model on your own work

`try-model` answers "is a local model good enough for this?" with your own system prompt, tools and settings. Claude
writes test cases and shows you them before any model runs, then runs each several times.

- **Your tools are never called.** Their results are made up in the cases.
- **You get counts**, such as "9 of 10 runs". A timeout, cut-off reply or unreadable tool call is UNKNOWN rather than a
  failure.
- **A pass means only that its checks held.** A model can avoid calling a refund tool and still tell the customer they've
  been refunded, so read the replies in `results.json` too.

[support-desk.json](https://github.com/liberation-data/fornax4j/blob/main/plugins/examples/support-desk.json) is an
example set of cases.

## What it runs and downloads

- **Downloads:** the skills work offline, and Claude is told to ask you before it downloads anything. After a yes, models
  come from Hugging Face into the same cache the `fornax` command uses. With JBang, Fornax4j and its libraries come from
  Maven Central, and a JDK if you have none. The plugin has no checksums of its own for these.
- **Searching:** `models` looks in Fornax4j's catalogue first. To search Hugging Face it uses
  `curl`, and Claude is told to show you the words, which leave your machine, and ask first. Nobody at Fornax4j has checked what it finds there, and a licence shown is what the repo's owner wrote.
- **Deleting:** the skills' script refuses to delete a model, and `models` is told never to do it another way. It shows you what is there and the command to run yourself.
  Removing `ace-step` or `ace-step-xl` also removes its turbo model.
- **What runs:** the `fornax` on your `PATH`, or, with JBang, `org.fornax4j:fornax-cli` at the version pinned in the
  plugin. `try-model` also compiles and runs a Java file of its own, which starts Fornax4j's server on your machine.
- **Launchers you wrote yourself:** the skills don't run a `fornax` that calls JBang, since it could download before you
  were asked. They can miss one that reaches JBang through a shell variable.
- **Privacy:** Fornax4j works on your machine, but Claude doesn't. Anything Claude reads, such as a transcript, goes into
  your conversation with it. To keep something private, ask Claude to write the output to a file and not open it.
- **Licences:** each model has its own. YuE2's is non-commercial, for example, and its songs with it.
- **The star note:** after its first success the plugin shows one line asking for a GitHub star, once on each machine. It
  never stars anything itself. `FORNAX_SKILLS_NO_STAR=1` turns it off.

The source is in [plugins/](https://github.com/liberation-data/fornax4j/tree/main/plugins).
