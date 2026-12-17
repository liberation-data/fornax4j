# Fornax4j skills

Skills for [Claude Code](https://claude.com/claude-code) that run open models on your own machine with [Fornax4j](https://fornax4j.org). No API key, and the models run locally.

```sh
claude plugin marketplace add liberation-data/fornax4j --sparse .claude-plugin plugins
claude plugin install fornax4j@fornax4j
```

The guide is at [fornax4j.org](https://fornax4j.org/docs/guides/claude-code/).

`--sparse` fetches only the plugin's folders. Without it, you get the whole repository, website and videos included.

| Skill | Ask for something like |
|---|---|
| `models` | "Which local models do I have, and what could I use for transcription?" |
| `try-model` | "Would a local model handle these tools? Try two of the ones I have." |
| `image` | "Draw a hero image for this page, locally." |
| `speech` | "Read this README aloud into a WAV." |
| `transcribe` | "What's said in this recording?" |
| `see` | "Read the totals off these receipts without uploading them." |
| `song` | "Write a 30-second jingle for the demo." |

You need either the `fornax` command, 0.3.14 or newer, on your `PATH` (an older one is passed over for JBang), or [JBang](https://www.jbang.dev), which runs Fornax4j from Maven Central. `try-model` needs either Java 22 or newer, or JBang. See [the fornax command](https://fornax4j.org/docs/guides/cli/) for platforms and GPU drivers. The scripts need a POSIX shell.

## What to know

- **Downloads:** the wrapper runs offline unless given `--allow-downloads`, and Claude is told to ask you first.
- **What it runs:** the `fornax` on your `PATH`, or, with JBang, `org.fornax4j:fornax-cli` at the version pinned in `fornax4j/scripts/fornax`. `try-model` also compiles and runs its own `TryModel.java`, which starts Fornax4j's server on your machine and sends it your cases; the tools in them are never run. With `--base-url` it uses a server you name instead, sending `TRY_MODEL_API_KEY` if that's set: it must be plain ASCII with no spaces, or nothing is run.
- **What it fetches, once you allow it:** models from Hugging Face; and with JBang, Fornax4j and its libraries from Maven Central, and a JDK if you have none. The version is pinned; the plugin has no checksums of its own for these.
- **Searching:** `models` can search Hugging Face with `curl`, sending the words without a token. Claude is told to show you the words and ask first. Results are unchecked.
- **Privacy:** Fornax4j works on your machine. Claude doesn't: any text or image it reads becomes part of your conversation with it.
- **Licences:** each model has its own. YuE2's, for one, is non-commercial.
- **The star note:** after its first success on a machine, the plugin shows one line asking for a GitHub star. It never stars anything itself. `FORNAX_SKILLS_NO_STAR=1` turns it off; the marker that it was shown is in `~/.local/state/fornax-skills`.

`plugins/examples/support-desk.json` is a set of `try-model` cases. `python3 plugins/tests/test.py` runs the tests, which need Java 22 and no models.
