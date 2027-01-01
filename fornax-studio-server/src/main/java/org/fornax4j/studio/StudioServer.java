package org.fornax4j.studio;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.fornax4j.Budget;
import org.fornax4j.api.internal.DirectHere;
import org.fornax4j.api.internal.Requests;
import org.fornax4j.Audio;
import org.fornax4j.CoreDumps;
import org.fornax4j.LocalModels;
import org.fornax4j.ModelPool;
import org.fornax4j.NativeLibrary;
import org.fornax4j.NoRoomException;
import org.fornax4j.acestep.AceStepModel;
import org.fornax4j.api.Capability;
import org.fornax4j.api.ChatDelta;
import org.fornax4j.api.ContextFullException;
import org.fornax4j.api.Fornax;
import org.fornax4j.api.Image;
import org.fornax4j.api.ImageEditRequest;
import org.fornax4j.api.ImageEditor;
import org.fornax4j.api.ImageMaker;
import org.fornax4j.api.ImageRequest;
import org.fornax4j.api.ModelInfo;
import org.fornax4j.api.SharedServer;
import org.fornax4j.api.Reply;
import org.fornax4j.api.Song;
import org.fornax4j.api.SongMaker;
import org.fornax4j.api.SongRequest;
import org.fornax4j.api.StemSeparator;
import org.fornax4j.api.Stems;
import org.fornax4j.api.Track;
import org.fornax4j.api.Transcriber;
import org.fornax4j.api.Transcription;
import org.fornax4j.api.Video;
import org.fornax4j.api.VideoMaker;
import org.fornax4j.api.VideoRequest;
import org.fornax4j.hub.FornaxHub;
import org.fornax4j.hub.HubException;
import org.fornax4j.hub.HubToken;
import org.fornax4j.hub.ModelCatalog;
import org.fornax4j.hub.ModelSet;
import org.fornax4j.hub.Removal;
import org.fornax4j.hub.TextEncoders;
import org.fornax4j.server.FornaxServer;
import org.fornax4j.internal.ExifOrientation;
import org.fornax4j.internal.StoppedWaiting;
import org.fornax4j.llama.Devices;
import org.fornax4j.llama.LlamaModel;
import org.fornax4j.llama.SpeechRecognition;
import org.fornax4j.MemoryCheck;
import org.fornax4j.sd.DiffusionModel;
import org.fornax4j.sd.FineTuneMemory;
import org.fornax4j.sd.ImageGeneration;
import org.fornax4j.sd.PromptUpsampler;
import org.fornax4j.sd.Mp4;
import org.fornax4j.sd.VideoGeneration;
import org.fornax4j.studio.Features.Feature;
import org.fornax4j.whisper.internal.Transcripts;
import org.fornax4j.yue2.Yue2Model;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalLong;
import java.util.TreeSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The backend Fornax Studio (the desktop app) starts: Fornax's engines behind a small HTTP API on localhost, on the
 * JDK's HTTP server ({@code org.tukaani:xz}, through fornax-core, is its one other dependency).
 *
 * <pre>
 * GET  /api/health                 {"ok": true, "fornaxVersion", "gpuBackend", "fornaxCommit", "engines": [{"name", "version"}],
 *                                   "devices": [{"name", "backend", "type", "label"}], ...}; the first three null when not known (yet),
 *                                   engines empty (BuildFacts), devices empty until read, where they can't be, and with a server ({@link #devicesHere})
 * GET  /api/models                 the models (this computer's cache, or with a server, the server's: {@link ModelListing}; on this computer the fine-tunes a pull has kept too, as kind:set+org/name[:variant] named by their short name, {@link Catalog#fineTunePresets}), each with its capabilities ("tools" for a chat model that calls them), the image presets a chat model is a text encoder for where its model card says it is one (textEncoderFor, else null), what is loaded, and the memory in use;
 *                                  an image preset whose catalogue set has a prompt upsampler has the default upsampler: {onDisk, sizeBytes, pull: {id, with}, command, title, license} (with a server onDisk, sizeBytes and pull null: {@link Upsamplers#preset})
 * POST /api/models/load   {id, contextLength?}  loads a model into the pool, with a context of that many tokens where it takes one (takesContext), else the default; with a server, on the server; either way making room as a request's load does (idle unpinned models unloaded, least recently used first): {id, loaded, pinned, underway (still loading there after a wait), server} ({@link ModelListing#load})
 * POST /api/models/unload {id}     unloads it ({"id": "*"} unloads every model not in use but pinned ones, and
 *                                  {"id": "*", "includePinned": true} those too, unpinning them); with a server, there, unpinning it.
 *                                  Here, a chat model a loaded vision model of its GGUF answers for (listed loaded, residentBytes 0) unloads that vision model (#991)
 * POST /api/models/pin    {id, contextLength?}  with a server, pins it there, loading it first (with that context); 400 with none
 * POST /api/models/estimate {id, contextLengths}  what loading it with each size (at most 16) would take, and whether it would fit now: {id, estimates: [{contextLength, memoryBytes, fits, budgetBytes, availableBytes, reason}]} ({@link ModelListing#estimate})
 *                                  A size refused: 400 {@code context_too_large} (with maxContextLength) or {@code context_length_unsupported}; 409 {@code context_mismatch} (the model has another, contextLength); 409 {@code insufficient_memory}
 * POST /api/models/unpin  {id}     with a server, lets its pin go there; 400 with none
 * POST /api/chat                   streams a reply (server-sent events: status, token, done | error; for a prompt longer than the context, the error's code is {@code context_length_exceeded})
 * POST /api/chat/tools             the tool-calling demo through chatJson (status, token, assistant, tool, done | error)
 * POST /api/image                  generates an image, from reference images too (status, progress, done | error); with a server, there (status, done | error);
 *                                  textEncoder: another text encoder in place of the model's own, an org/name[@commit][:TAG] reference or a chat model's alias (textEncoderFor names the presets each fits), never downloaded:
 *                                  400 for a path, or one of another shape than the model's own; 404 (code model_not_found) for one not in the cache; with a server, the server's to check.
 *                                  upsample (true or false, else a 400): the model's prompt upsampler rewrites the prompt first, and done's revisedPrompt is the caption drawn from (null when not upsampled);
 *                                  here a status {state: upsampling} comes first, a model without one is a 400 and one not on disk a 404 (code model_not_found, field upsample) naming the pull, nothing loaded;
 *                                  an empty or too long caption is the stream's error; with a server, the server's to do and refuse. The preset's defaults say which models have one (upsampler, {@link Upsamplers#preset})
 * POST /api/song                   generates a song, with ACE-Step or YuE2 (status, done | error); with a server, there
 * POST /api/video                  generates a video clip with sound, with LTX-2.5 (status, progress, done | error); with a server, as a job there, its progress told alike, with a "queued" status while it waits its turn there ({@link #videoOnServer}, fornax4j#1206)
 *                                  Reserved on the generation streams, not sent yet: a stage event {node, elapsedMs}, naming the anatomy's node (a part's id) whose stage
 *                                  has ended, with the time it took (#899); a page ignores events it doesn't know until then
 * POST /api/inspect                asks a vision model about an image, free text or to a JSON schema (status, token, done | error)
 * POST /api/transcribe             speech to text from a WAV, with Whisper or Qwen3-ASR (status, progress, done | error); with a server, there (status, done | error)
 * POST /api/stems                  splits a WAV into its stems on the server (status, done | error); with no server, refused (needs a server)
 *                                  Image, song, video and stems take saveTo, a place's id (GET /api/settings/files): what they make is written to that folder, else to the kind's in Settings → Files,
 *                                  else to the outputs ({@link SaveFolders}); a place unknown, gone or not writable is a 409 (code save_folder_unusable, place) saying how to fix it, before any work starts; a video for a place with no ffmpeg is a 409 needs_ffmpeg, as its frames can't be kept there
 * GET  /api/outputs/{file}         an image, song, video or stem made, from the studio's home, or one this backend wrote to a place since it started (while it is the file written there: not one replaced or changed since)
 * GET  /api/catalogue              Fornax's model sets: what of each is on disk (with a server, on its disk), capabilities (as the catalogue declares them), licence, gated, downloading; and following, the references being downloaded
 * POST /api/models/plan  {id, with?, token?}   what getting one would download (with a set's optional groups, as a pull takes with), and the free disk ({@link Pulls#plan}; with a server, -1: the server checks its own); 403 (reason, termsUrl) for a gated repo, or (reason TOKEN_REFUSED) a token the Hub refused for a repo that isn't gated, 503 (reason OFFLINE) under HF_HUB_OFFLINE for one not on disk, 502 for another answer from the Hub
 * POST /api/models/lookup  {name, token?}   a Hugging Face reference's (or, for an embedding model a server knows by a short name, bge-m3, its pinned reference's: the id the answer gives) files, size, licence (as its card states it, or null), gated, architecture, kind and poolingType (from the start of its GGUF: what the listing will say it is, and its pooling type; null when not read) and cardUnreadable (why the card couldn't be read, too large included, or null) ({@link Lookups#lookup}); 403 gated (or TOKEN_REFUSED, as for a plan), 404 no such repo or revision, 503 (reason OFFLINE) under HF_HUB_OFFLINE, the Hub not asked, 422 (reason NOT_GGUF, ARCHITECTURE or ENCODER) one Studio wouldn't run, 400 not a reference or a tag that matches several models
 * POST /api/models/pull  {id, keep?, with?, token?}   downloads it (id: a set's, a Hugging Face reference, org/name[@revision][:TAG], or a fine-tune of a set, set+org/name[@revision][:variant]) (start, progress, done | cancelled | error; a fine-tune's done has the short name its pull gave it, name, as fornax pull gives one), or watches its download;
 *                                  keep: a fine-tune's roles to take from its base though the repo has them (fornax pull --keep), on this computer only: 400 with a server, or for an id that is no fine-tune; a role the base hasn't is the stream's error;
 *                                  with: a catalogue set's optional groups to get with it (fornax pull flux3-klein --with pup: its prompt upsampler), on this computer only: 400 with a server, for an id that is
 *                                  no catalogue set, or a group it hasn't (naming those it has); a pull of the set under way without them is the stream's error (reason INVALID), one with them is watched
 * POST /api/models/finetune/plan {base, repo, revision?, variant?, keep?, token?}  what a fine-tune of a set would be, as GET anatomy has a model, before anything is downloaded ({@link Anatomy#plan},
 *                                  {@link FornaxHub#offerFineTune}: the repo's file list and its files' headers, each offered variant's missing files' sizes (a HEAD each) and the base's card,
 *                                  read with this computer's access, with a server too); each part adds choices
 *                                  ([{repo, file, precision, sizeBytes, fits, why, variant}]: the repo's files that could be it, whether each fits the base's part and why not, and the variant
 *                                  that chooses it when sent back as variant, or null) and chosen (the file taken, or null), a part with several files and none chosen has file null;
 *                                  and beside the parts refusal ({reason: SEVERAL_VARIANTS, NO_VARIANT, MISFIT or NO_PARTS, message}, or null), reference (the id to send to /api/models/pull,
 *                                  pinned to the commit the plan read, set+org/name@commit[:variant]) and keep (the roles to send with it), both null while refused, license (the repo's
 *                                  licence as its card states it, or null) and gated (whether the Hub says the repo is gated; both from the file list's answer, no request more);
 *                                  as fornax pull offers the variants ({@link FornaxHub#offerFineTune}, #976), each of the diffusion model's choices that is offered
 *                                  (every variant, or with a variant named or one file only, the one chosen) adds room (fits, tight: little room left, no: its plan is
 *                                  refused or it can't be run here, or null where free memory isn't known and nothing refuses it, with a server always),
 *                                  roomWhy (why, in a few words, or null), setBytes (what its whole set takes on disk, null where refused), downloaded and recommended (the largest that fits),
 *                                  and beside the parts recommended (that variant's word to send back, or null where none fits or it has none: the choice marked recommended says which), baseLicense (the base's licence, null for none stated, or "couldn't be read here") and notes
 *                                  (the licences to check and what a community fine-tune of its kind may do, lines to show before the download is asked);
 *                                  in a 200, nothing downloaded. 400 for a missing base or repo, a repo, revision
 *                                  or variant that isn't one, a base no fine-tune can be of, or a role to keep the base hasn't; 404 (code model_not_found, field base) for a base that is no set; the Hub's
 *                                  refusals as for a lookup (403 gated or TOKEN_REFUSED, 404 no such repo or revision, 503 OFFLINE, 502 another)
 * GET  /api/models/finetune/browse?base=<set>&q=<words>   the Hub's repos whose card names the set's diffusion model as their base_model, whose name holds the words
 *                                  where given, most downloaded first, 30 at most, LoRAs and the catalogue's own repos passed over ({@link FornaxHub#fineTunesOf}): {base, repos: [{repo,
 *                                  downloads, likes, gated, license}]}; the Hub's word only, no repo read. 400 no base, or one no fine-tune can be of; 404 (field base) no such set;
 *                                  403 (reason ACCESS_DENIED) the token sent refused, or none sent where one is wanted; 503 (reason OFFLINE) under HF_HUB_OFFLINE, the Hub not asked; 502 another refusal of the Hub's
 * POST /api/models/pull/cancel {id}     stops its download; what has arrived stays, for the next pull to resume (on a server, it is deleted there)
 * GET  /api/models/files    this computer's cache ({@link CachedFiles}): {onServer, files: [{repo, file, size, state (ready or unreadable), reason}], partials: [{repo, file, etag, bytesSoFar, size, downloading, resume (the id a pull resumes it with)}]}; with a server, onServer true and nothing listed
 * POST /api/models/files/delete {repo, file} | {repo, etag}  deletes a cached file, or discards an interrupted download: {bytesFreed, removed}; 409 (code DOWNLOADING) while a download holds it, (IN_USE) for a loaded model's file, 404 when nothing was there, 400 with a server or for a bad repo or path
 * GET  /api/hub                   {"tokenSet": ...}: whether the app has given a Hugging Face token
 * POST /api/hub/token   {token}    the token for gated repos, from the app's keychain (null or "" clears it); 400 for one that isn't a token
 * GET  /api/placement             where models run: {"placement": "local" | "server", "server", "provided", "inProcess" (true for a server in this backend, FORNAX_STUDIO_ENGINE=server; else absent), "portTaken" (the port that server wanted, in use by another program, so it listens on the one in "server" instead; else absent), "shared" (true for the server this user's apps share, FORNAX_STUDIO_ENGINE=shared; else absent), with it "notJoined" (why it couldn't be joined, until it is), "stopped" (true while Studio stopped it, POST /api/server/stop, until POST /api/server/start; else absent) and "olderInstall" ({launcher, version, reason}: the installed launcher passed over for Studio's own, once one was), "valid", "problem", "local": "on" | "off", "features", "devices" (what models run on there, as the server's health says: empty with no server, or one that doesn't say), and "idleMinutes" where the server's health says it (minutes, or null for never)} ({@link Placement#status}, {@link Features})
 * GET  /api/settings/files        where each kind of output is saved: {homeSet, outputs, places [{id, folder, usable}], kinds {image|video|song|music|stem|speech|transcript: {place, folder, osDefault}}} ({@link SaveFolders#status})
 * POST /api/settings/files        {add: a folder's full path} | {kind, place: an id or null to reset} | {remove: an id}: the status, with "added" (the place's id) for add; 400 for a folder that is relative, a file or can't be written; 409 home_set with FORNAX_STUDIO_HOME set
 * GET  /api/settings/memory       the model budget: {budgetBytes (in force), source (property, environment, settings, machine or default), savedGb, automatic (the machine's budget: bytes, source, reason)} ({@link MemorySetting})
 * POST /api/settings/memory/budget {budgetGb}  saves the budget Settings chose for the next start (null clears it): the status as GET has it; 400 for one that isn't a number of GB above 0; 500, saving nothing, where settings.json is there but can't be read
 * GET  /api/models/about?id=   a model's description, notes and usage, Studio's own with a server too: {key (what follows the kind in the id, lower-cased: chat: and vision: of one model share it), description ({text, repo, url}: its Hugging Face card's summary, read from the Hub at the first ask or when its download completes, never under HF_HUB_OFFLINE, and kept in the home; null for a card with no prose, or none read), descriptionProblem (why none was read, or null), notes ("" for none), usage ({uses, lastUsed, tokensPerSecond, firstTokenSeconds}, the speeds null for a model never timed; null when unused)} ({@link ModelAbout}); 400 with no id
 * GET  /api/models/anatomy?id=   a model's parts and how data flows through them, from this computer's disk alone, never the Hub ({@link Anatomy}, #899): id as /api/models/about takes it
 *                                  (Studio's chat:org/repo/file.gguf, video:ltx-2.5-distilled), or a catalogue alias, an org/name[@revision][:file] reference in the cache, or a pulled fine-tune
 *                                  set+org/name[@revision][:variant]: {id, name, kind (video, image, chat...), form (set or single), engine, base ({set, repo} of a fine-tune's base, else null),
 *                                  loaded ({state: loaded, loading or unloaded, memoryBytes: the model's total as the listing's residentBytes has it, null unloaded; device: null, as the pool doesn't say}),
 *                                  inputs and outputs ([{id, label}]), parts ([{id (the catalogue role), role (diffusion, text-encoder, video-vae, image-vae, audio-vae, upscaler, projector or model;
 *                                  or for a supporting file, data: weights kept beside another part's, as an .onnx_data file, or config: a tokenizer, a settings file), label, about (one plain line),
 *                                  of (a supporting file's part, by id, which no edge replaces; else null), file, repo, revision, from (base or fine-tune, for a fine-tune's; else null), onDisk (yes, partly or no), precision (a GGUF's
 *                                  file type, Q4_K_M, or a safetensors file's precision word, int8), sizeBytes (null where not on disk), memoryBytes (null: no engine reports a part's),
 *                                  facts ({architecture, parameters, layers, width, contextLength, vocabSize, quantization, tokenizer}, each where the header on disk says it; a split GGUF's parameters are the whole model's, on its first file)}]),
 *                                  edges ([{from, to, label}], from the pipelines table in fornax-core, {@link org.fornax4j.hub.Pipelines}; no positions)}; 400 for no id or one that is
 *                                  no reference, 404 (code model_not_found, field id) for one that names nothing here, a fine-tune not pulled included
 * POST /api/models/notes {id, notes}  saves the person's notes on the model in the home's settings.json ("" or null removes them): the answer as GET about has it; 400 for no id, notes that aren't a string, or notes over 10,000 characters; 500, saving nothing, where settings.json is there but can't be read
 * POST /api/server/stop          stops the Fornax4j Server this user's apps share on this computer (the one FORNAX_DATA_DIR names, when set), whichever engine Studio runs on: first, on the shared server, Studio holds off it, so that nothing of Studio's starts it again (its client closed, and every join after finds one running but never starts one: GET /api/placement says "stopped": true), then fornax-api's {@code SharedServer.stop()} (fornax4j#1383) asks the server to stop itself, POST /v1/shutdown with the discovery token, and waits for it to go; should it not stop, Studio stops holding off. {outcome: "stopped" | "not_running" | "could_not_stop", pid (the server's, or null when none proved itself), reason (what was done, or why not, in words for a person)}, always a 200. It holds its handler thread until the server has gone, up to SharedServer's timeout (30 s), and a little past it. Every app using it loses its models: Studio's confirmation says so ({@link #stopServer})
 * POST /api/server/start         ends that holding off, and joins the shared server, starting it when none runs (FORNAX_STUDIO_ENGINE=shared): {outcome: "joined" (on it already, and it answers: nothing done) | "found" (one was running, and is joined) | "started" | "could_not_start", reason (in words for a person: SharedServer's, for a failure)}, always a 200; another engine isn't on the shared server, and answers could_not_start, saying so. Guarded as every route ({@link Placement#startShared})
 * POST /api/placement/check {url, key?}  asks the server being saved in Settings for {url}/v1/models only: status, reachable, ok, models, message, warning ({@link Placement#check}); 409 (code server_provided) when provided
 * </pre>
 *
 * Where models run ({@link Placement}): with a Fornax4j Server ({@code FORNAX_SERVER}, with {@code FORNAX_API_KEY};
 * {@code FORNAX_STUDIO_PLACEMENT} says whether the app provided it or Studio's settings chose it), nothing runs on this
 * computer, whatever {@code FORNAX_LOCAL} says (fornax4j#417). Chat, the tool-calling demo, inspect, images, songs,
 * video and transcription run a model the server serves there (images, songs and transcription since
 * fornax-studio#143, video since fornax4j#1206, through fornax-api's typed remote calls), their status and done events saying where ({@code ranOn}: the server's URL, or
 * "this computer" with no server); a model it doesn't serve is a 409 naming it and the server
 * ({@code "code": "model_not_served"}), and
 * inspect's reading model must be served there, its schema filler being one the server serves. A server that can't be reached or refuses the
 * key is the request's error (a 502 before the stream), and nothing runs here instead. A server set in Settings that
 * can't be used (not a URL, one with user info, a query or a fragment, or a key for plain http to another computer)
 * leaves the backend running, the status saying why, and those requests a 409 naming the problem
 * ({@code "code": "server_unusable"}). With no server, {@code FORNAX_LOCAL=off} refuses every model (a 400). With a
 * server, usable or not, what has no remote path (setting the hub token but for a server in this backend, whose hub
 * reads the token set here: fornax4j#797) is refused at its route as
 * {@linkplain Features not supported}, a 409, and never runs here instead. Loading, unloading and pinning a model of any
 * kind the server lists (#558: its image, song, video, speech, transcription, stems and rerank models too) go to the server's
 * model routes ({@link ServerModels}); a refusal there is a 409 with the server's
 * words under its name (fornax-api's, naming the server, for a size not sent to a server too old for one) and a
 * {@code code} ({@code insufficient_memory}, {@code model_not_found}, {@code model_refused},
 * {@code server_refused}; {@link Placement#refusal}), a model it lists downloading or failed a 409
 * {@code model_not_ready}, and a server older than those routes a 409 {@code off_on_server}.
 * Getting models goes to the server's disk through its download route ({@link ModelDownloads}, {@link ServerDownloads}),
 * a catalogue id or a Hugging Face reference, and nothing downloads here; a server whose health says it doesn't download
 * on request is a 409 with {@code "code": "off_on_server"} ({@link Features.Use#OFF}). With no server, what runs on a
 * server only (splitting a track into stems) is a 409 with {@code "code": "needs_server"} ({@link Features.Use#NEEDS_SERVER}).
 *
 * A {@code token} is a Hugging Face token for a gated repo, from the app's keychain; it is sent to the Hub only, and
 * never logged. Without one, the hub's own is used ({@code HF_TOKEN}, or the token file {@code hf auth login} writes).
 *
 * Settings, as system properties or the environment (the property first; blank is unset):
 * {@code fornax.studio.port} / {@code FORNAX_STUDIO_PORT} (a port from 0 to 65535, 0 for any free one; 5191),
 * {@code fornax.studio.budget} / {@code FORNAX_STUDIO_BUDGET_GB} (the pool's budget, a number of GB above 0; else the
 * one Settings saved in the home's {@code settings.json}; else this machine's, {@link Budget#of}: its memory less the
 * pool's floor, within what its GPU may hold, 24 where it can't be read: {@link #memory}),
 * {@code fornax.studio.stub} / {@code FORNAX_STUDIO_STUB} (kinds answered by stubs, as {@code image,song,video}: any
 * of chat, image, song, video, vision and transcription),
 * {@code fornax.studio.ffmpeg} / {@code FORNAX_STUDIO_FFMPEG} (the ffmpeg that makes a video's .mp4; else the PATH's; a
 * Fornax4j Server running the models, the one in this backend too, finds its own on its PATH and never reads this),
 * {@code fornax.studio.home} / {@code FORNAX_STUDIO_HOME} (the folder where outputs are kept; ~/.fornax-studio; set,
 * every output goes to its {@code outputs}, and no other folder can be chosen: {@link SaveFolders}),
 * {@code fornax.studio.state} / {@code FORNAX_STUDIO_STATE} (a full path: where settings, notes and the in-backend
 * server's state are kept, apart from the outputs; the home: {@link Locations}),
 * {@code fornax.studio.idle} / {@code FORNAX_STUDIO_IDLE_MINUTES} (whole minutes, 0 to {@link #MAX_IDLE_MINUTES}; 15),
 * {@code fornax.studio.shutdown} / {@code FORNAX_STUDIO_SHUTDOWN_SECONDS} (how long its shutdown waits for a model's load
 * or request under way before it exits anyway, naming the model: whole seconds, 0 or more; 10),
 * {@code FORNAX_STUDIO_ENGINE} ({@code studio}, the default: Studio's own pool runs the models; {@code server}: a
 * Fornax4j Server started in this backend runs them, in-process, and other apps on this computer can use the same
 * loaded models through it ({@link #embeddedServer}); {@code shared}: the Fornax4j Server this user's apps share on
 * this computer runs them, joined, or started when none runs, through fornax-api's {@code Fornax.shared}, which joins
 * it again when it restarts, its idle models unloaded as any server's, and it goes on after Studio quits
 * ({@link Placement#shared}, {@link #sharedOptions});
 * neither with {@code FORNAX_SERVER}),
 * with {@code shared}, {@code FORNAX_STUDIO_SERVER_COMMAND} (the full path of Studio's own {@code fornax} launcher,
 * which starts the shared server when Fornax4j isn't installed, or when the installed launcher is too old for this
 * Studio; blank for none: {@link #serverCommand}),
 * with {@code server}, {@code FORNAX_STUDIO_PLUGINS} (its plugins file, as {@code fornax server --plugins} takes
 * one; blank for none), {@code FORNAX_STUDIO_CORS_ORIGINS} (the web origins, comma-separated, that may call it and its plugins'
 * listeners, as {@code --cors} gives them) and {@code FORNAX_STUDIO_VOICE_PLUGIN} (the name of the plugin that listens
 * and speaks, the server's voice plugin: {@code fornax server --voice-plugin}; blank for none) ({@link Embedding}),
 * {@code FORNAX_STUDIO_PARENT_PID}: the pid of the app that started it, whose exit ends the server too (at once, if it has
 * gone already), so a model never stays on the GPU after the app has gone; blank is none ({@link #parentPid}), and
 * {@code FORNAX_STUDIO_SECRET} (environment only; see below). A malformed setting fails the start before anything
 * starts, in one line naming it as it was given and its value ({@link #setting(String, String, String, String,
 * Function)}), with exit status 1. On Linux and macOS its core dumps are off, unless {@code FORNAX_CORE_DUMPS=on} ({@link CoreDumps#offForThisServer}).
 *
 * <p>Who may call it. Listening on loopback alone doesn't keep out the web pages open in the user's browser: a page can
 * send a "simple" POST to 127.0.0.1 with no CORS preflight, and DNS rebinding gets round the same-origin check. So every
 * request is refused (403) unless its {@code Host} is this server's own loopback address and port, and it carries no
 * {@code Origin} (its callers, the studio's proxy and the desktop app's main process, send none; a browser always sends
 * one with a POST). And when {@code FORNAX_STUDIO_SECRET} is set (the desktop app makes one each launch, and passes it in
 * the environment, not on the command line, where {@code ps} would show it), every route but {@code /api/health} needs it
 * in the {@code X-Fornax-Studio-Secret} header.
 */
public final class StudioServer {
    private static final Pattern OUTPUT_NAME = Pattern.compile("[A-Za-z0-9._-]+\\.(png|wav|json|mp4)");

    private final Studio studio;
    private final HttpServer http;
    private final String ffmpeg;
    private final Pulls pulls;
    /** The model files in this computer's cache, for the files view ({@link CachedFiles}). */
    private final CachedFiles files;
    /** What the Hub says of a model named by reference, before it is got (fornax-studio#87); a test sets one offline. */
    Lookups lookups;
    /** A model's anatomy, and a fine-tune's plan in its shape ({@link Anatomy}, #899). */
    private final Anatomy anatomy;
    /** Getting models with a server: to its disk ({@link #downloads}). */
    private final ServerDownloads serverDownloads;
    /** The server's models, listed and run with a server ({@link #models}). */
    private final ServerModels serverModels;
    /**
     * What health says the engines are built for. Read in the background, and null until then: the app waits for health
     * at its start, and reading a hundred megabytes of libraries can take more than a second.
     * If that fails, health answers all the same, with null.
     */
    private final CompletableFuture<String> gpuBackend = new CompletableFuture<>();
    /**
     * What models run on here, as health says it ({@link #devices}): read in the background with {@link #gpuBackend},
     * as listing them starts the engine's GPU runtime; empty until then, and where they can't be listed.
     */
    private final CompletableFuture<List<Map<String, Object>>> devices = new CompletableFuture<>();
    /**
     * Where each kind of output is saved ({@link SaveFolders}); {@link #main} sets the one in Studio's state, before the
     * server starts. Until then, every output in the outputs folder, with nowhere to save a place.
     */
    SaveFolders folders;
    /**
     * Outputs written this run outside the outputs folder (to a place), by name, so that {@code /api/outputs/{name}}
     * serves them: only what this backend wrote, never another file in the person's folder.
     */
    private final Map<String, Made> madeElsewhere = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * A file written to a place: where, and its file key, size and time then, so a file replaced or changed there since
     * is not served.
     */
    private record Made(Path file, Object key) {
        static Made of(Path file) { return new Made(file, key(file)); }

        /**
         * The file key, size and modified time of {@code file} itself, not of what a link there names (the key TRUE
         * where the file system has none); null for no regular file there.
         */
        static Object key(Path file) {
            try {
                var a = Files.readAttributes(file, java.nio.file.attribute.BasicFileAttributes.class, java.nio.file.LinkOption.NOFOLLOW_LINKS);
                return !a.isRegularFile() ? null
                        : List.of(a.fileKey() != null ? a.fileKey() : Boolean.TRUE, a.size(), a.lastModifiedTime());
            } catch (IOException e) { return null; }
        }

        /** The file, while it is still the one written (a regular file, not a link, as it was); else null. */
        Path current() {
            Object now = key(file);
            return now != null && now.equals(key) ? file : null;
        }
    }

    /** The secret every request but health must carry, or null for none ({@code FORNAX_STUDIO_SECRET}). */
    private final byte[] secret;
    static final String SECRET_HEADER = "X-Fornax-Studio-Secret";
    /** Where each model runs: here, or on a Fornax4j Server. */
    private final Placement placement;
    /**
     * The model budget and where Settings saves one ({@link MemorySetting}); {@link #main} sets the one it started with,
     * before the server starts. Until then, the pool's budget, chosen by default, with nowhere to save.
     */
    MemorySetting memory;
    /**
     * A model's description, notes and usage ({@link ModelAbout}, fornax4j#678); {@link #main} sets the one in Studio's
     * home, before the server starts. Until then, one with no home: kept in memory, and notes not saved.
     */
    ModelAbout about;
    /**
     * What {@code /api/placement/check} asks a server with: redirects not followed, so a key goes nowhere else, and no
     * longer than {@link Placement#checkTimeout} to connect, so a server that isn't there is said quickly. A server on
     * this machine is asked directly, never through a proxy the JVM is set to use ({@link DirectHere}); one elsewhere
     * through the JVM's selector, chosen for each check, as Settings may name either.
     */
    private final HttpClient checks = HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)   // the JDK's default, set so that no change of it goes unseen
            .proxy(DirectHere.SELECTOR)
            .connectTimeout(Placement.checkTimeout).build();

    StudioServer(Studio studio, int port) throws IOException {
        this(studio, port, Mp4.find(setting("fornax.studio.ffmpeg", "FORNAX_STUDIO_FFMPEG", "")));
    }

    /** ffmpeg: the one that makes a video's .mp4, or null for none (a video then fails, saying where its frames are; one for a place is refused before any work). */
    StudioServer(Studio studio, int port, String ffmpeg) throws IOException {
        this(studio, port, ffmpeg, Pulls.standard(studio.catalog()));
    }

    /** pulls: where models are got from (a test's hub on localhost). */
    StudioServer(Studio studio, int port, String ffmpeg, Pulls pulls) throws IOException {
        this(studio, port, ffmpeg, pulls, System.getenv("FORNAX_STUDIO_SECRET"));
    }

    /** secret: what every request but health must carry in {@link #SECRET_HEADER}, or null or blank for none. */
    StudioServer(Studio studio, int port, String ffmpeg, Pulls pulls, String secret) throws IOException {
        this(studio, port, ffmpeg, pulls, secret, Placement.fromEnvironment());
    }

    /** placement: where models run (a test's server); the server owns it from now, and closes it when it stops. */
    StudioServer(Studio studio, int port, String ffmpeg, Pulls pulls, String secret, Placement placement) throws IOException {
        this.studio = studio;
        this.ffmpeg = ffmpeg;
        this.pulls = pulls;
        this.placement = placement;
        this.memory = new MemorySetting(null, studio.budget(), MemorySetting.Source.of(studio.budget()), studio.budget());
        this.folders = new SaveFolders(null, studio.outputs(), false, Map.of());
        this.serverDownloads = new ServerDownloads(placement, pulls.sets());
        this.serverModels = new ServerModels(placement, studio, serverDownloads);
        this.lookups = new Lookups(pulls.endpoint());
        this.anatomy = new Anatomy(pulls::hub, () -> models().status());
        this.files = new CachedFiles(studio.catalog(), pulls::hub, pulls.sets(), studio::filesInUse);
        // the app's token alone until main's: a test's server never sends the Hub's own (HF_TOKEN, hf's token file)
        this.about = new ModelAbout(null, pulls.endpoint(), () -> pulls.tokenOr(null), Clock.systemUTC(), System.err);
        pulls.onPulled(set -> about.pulled(set));   // the about in force when the download completes
        this.secret = secret == null || secret.isBlank() ? null : secret.strip().getBytes(StandardCharsets.UTF_8);
        this.http = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        // Platform threads: a generation is one long native call, which would pin a virtual thread's carrier throughout.
        http.setExecutor(Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "fornax-studio-http");
            t.setDaemon(true);
            return t;
        }));
        route("/api/health", "GET", this::health);
        route("/api/models", "GET", ex -> {
            boolean remote = placement.onServer();
            json(ex, 200, Upsamplers.listed((remote ? serverModels : studio).status(), remote ? null : pulls.hub()));
        });
        route("/api/models/load", "POST", Feature.LOAD, this::load);
        route("/api/models/unload", "POST", Feature.LOAD, this::unload);
        route("/api/models/pin", "POST", Feature.LOAD, ex -> {
            Map<String, Object> req = body(ex);
            json(ex, 200, models().pin(Json.str(req, "id", ""), true, contextLength(req)));
        });
        route("/api/models/estimate", "POST", Feature.LOAD, ex -> {
            Map<String, Object> req = body(ex);
            String id = Json.str(req, "id", "");
            if (!(req.get("contextLengths") instanceof List<?> asked))
                throw new IllegalArgumentException("contextLengths: a list of sizes, in tokens");
            List<Integer> sizes = new ArrayList<>();
            for (Object n : asked) sizes.add(tokens(n, "contextLengths"));
            json(ex, 200, Json.obj("id", id, "estimates", models().estimate(id, sizes)));
        });
        route("/api/models/unpin", "POST", Feature.LOAD, ex -> json(ex, 200, models().pin(Json.str(body(ex), "id", ""), false)));
        route("/api/chat", "POST", Feature.CHAT, this::chat);
        route("/api/chat/tools", "POST", Feature.TOOLS, this::chatTools);
        route("/api/image", "POST", Feature.IMAGE, this::image);
        route("/api/song", "POST", Feature.SONG, this::song);
        route("/api/video", "POST", Feature.VIDEO, this::video);
        route("/api/inspect", "POST", Feature.INSPECT, this::inspect);
        route("/api/transcribe", "POST", Feature.TRANSCRIPTION, this::transcribe);
        route("/api/stems", "POST", Feature.STEMS, this::stems);
        http.createContext("/api/outputs/", ex -> handle(ex, "GET", this::output));
        route("/api/catalogue", "GET", ex -> json(ex, 200, Json.obj("models", downloads().catalogue(), "following", downloads().following())));
        route("/api/models/plan", "POST", Feature.PULL, ex -> {
            var b = body(ex);
            String id = Json.str(b, "id", null);
            String token = token(b);
            List<String> with = groups(b, id);
            try { json(ex, 200, with.isEmpty() ? downloads().plan(id, token) : pulls.plan(id, with, token)); }
            catch (HubException e) {   // the Hub's answer (a gated repo, say) is the page's to show, not the server's failure
                Lookups.TokenRefused refused = lookups.tokenRefused(e, pulls.tokenSent(token));
                if (refused != null) json(ex, 403, tokenRefused(downloads().id(id), refused));
                else json(ex, switch (e.reason()) {
                    case ACCESS_DENIED -> 403;
                    case OFFLINE -> 503;   // HF_HUB_OFFLINE: the Hub wasn't asked, so no gateway failed
                    default -> 502;
                }, hubFailure(downloads().id(id), e));
            }
        });
        route("/api/models/lookup", "POST", Feature.PULL, ex -> {
            var b = body(ex);
            String name = Json.str(b, "name", null);
            if (name == null || name.isBlank()) throw new IllegalArgumentException("name is required");
            try { json(ex, 200, lookups.lookup(name, pulls.tokenOr(token(b)))); }
            catch (HubException e) {   // as for a plan: a gated repo's 403 carries where its terms are accepted
                int status = switch (e.reason()) {
                    case ACCESS_DENIED -> 403;
                    case NOT_FOUND -> 404;
                    case OFFLINE -> 503;
                    default -> 502;
                };
                json(ex, status, hubFailure(Lookups.reference(name).toString(), e));
            } catch (Lookups.TokenRefused e) {
                json(ex, 403, tokenRefused(Lookups.reference(name).toString(), e));
            } catch (Lookups.Refused e) {
                json(ex, 422, Json.obj("error", e.getMessage(), "reason", e.reason));
            }
        });
        route("/api/models/pull", "POST", Feature.PULL, this::pull);
        route("/api/models/finetune/plan", "POST", Feature.PULL, this::fineTunePlan);
        route("/api/models/finetune/browse", "GET", Feature.PULL, this::fineTuneBrowse);
        route("/api/hub", "GET", ex -> json(ex, 200, Json.obj("tokenSet", pulls.hasToken())));
        route("/api/hub/token", "POST", Feature.HUB_TOKEN, ex -> {
            pulls.token(token(body(ex)));
            json(ex, 200, Json.obj("tokenSet", pulls.hasToken()));
        });
        route("/api/models/pull/cancel", "POST", Feature.PULL, ex -> json(ex, 200, Json.obj("cancelled", downloads().cancel(Json.str(body(ex), "id", null)))));
        route("/api/models/files", "GET", ex -> json(ex, 200, placement.onServer()
                ? Json.obj("onServer", true, "files", List.of(), "partials", List.of()) : files.list()));
        // not Feature.PULL: that is the server's downloading, and these are this computer's files (400 with a server)
        route("/api/models/files/delete", "POST", this::deleteFile);
        route("/api/placement", "GET", ex -> json(ex, 200, placement.status()));
        route("/api/settings/files", ex -> json(ex, 200, folders.status()), ex -> json(ex, 200, folders.change(body(ex))));
        route("/api/settings/memory", "GET", ex -> json(ex, 200, memory.status(System.err)));
        route("/api/settings/memory/budget", "POST", ex -> {
            var b = body(ex);
            if (!b.containsKey("budgetGb") || b.get("budgetGb") != null && !(b.get("budgetGb") instanceof Number))
                throw new IllegalArgumentException("budgetGb is a number of GB above 0, or null for the default");
            memory.save(b.get("budgetGb") instanceof Number n ? n.doubleValue() : null);
            json(ex, 200, memory.status(System.err));
        });
        route("/api/models/about", "GET", ex -> json(ex, 200, about.about(query(ex, "id"))));
        route("/api/models/anatomy", "GET", ex -> json(ex, 200, anatomy.of(query(ex, "id"))));
        route("/api/models/notes", "POST", ex -> {
            var b = body(ex);
            if (b.get("notes") != null && !(b.get("notes") instanceof String))
                throw new IllegalArgumentException("notes is a string, or \"\" to remove them");
            json(ex, 200, about.saveNotes(Json.str(b, "id", null), (String) b.get("notes")));
        });
        route("/api/server/stop", "POST", ex -> {
            drained(ex);   // nothing in the body is read
            json(ex, 200, stopped(stopServer()));
        });
        route("/api/server/start", "POST", ex -> {
            drained(ex);   // nothing in the body is read
            json(ex, 200, placement.startShared());
        });
        route("/api/placement/check", "POST", ex -> {
            // A provided server isn't Settings' to change, so there is no server being saved to check: refused before
            // the body is read, and before anything is asked of any server.
            if (placement.provided()) throw new Placement.InvalidServer(Placement.CHECK_PROVIDED, Placement.SERVER_PROVIDED);
            var b = body(ex);
            if (b.get("url") != null && !(b.get("url") instanceof String) || b.get("key") != null && !(b.get("key") instanceof String))
                throw new IllegalArgumentException("url and key are strings");
            String key = b.get("key") instanceof String k && !k.isBlank() ? k.strip() : null;
            json(ex, 200, Placement.check(checks, (String) b.get("url"), key));
        });
    }

    int port() { return http.getAddress().getPort(); }

    /**
     * What {@code POST /api/server/stop} calls: fornax-api's {@link SharedServer#stop()}, the shared server of this
     * user's apps; a test's stand-in, so that no test stops a real one.
     */
    volatile Supplier<SharedServer.StopResult> stopShared = SharedServer::stop;

    /**
     * {@code POST /api/server/stop}'s work: Studio held off the shared server first ({@link Placement#holdOff}), so that
     * a request of Studio's can't start it again as it goes, then {@link #stopShared}; held off still once it has
     * stopped (or none was running), until {@code POST /api/server/start}, and no longer should it not have stopped, as
     * it still runs. Blocks the calling (handler) thread until the server has gone or the stop's timeout has passed.
     */
    SharedServer.StopResult stopServer() {
        placement.holdOff();
        SharedServer.StopResult r;
        try {
            r = stopShared.get();
        } catch (RuntimeException | Error e) {
            placement.release();
            throw e;
        }
        if (!r.gone()) placement.release();   // it runs on: not stopped, or too old to stop (#1452)
        return r;
    }

    /**
     * {@code POST /api/server/stop}'s reply for {@code r}. A server too old to stop ({@code PREDATES_STOP}, fornax4j#1452)
     * is {@code could_not_stop}, with its reason, which names its pid to stop it by: the outcomes this route has always
     * given are the only ones a Studio app takes, and one it doesn't know it shows as an answer it can't read rather than
     * the reason. Studio may take the finer outcome once every Studio app knows it.
     */
    static Map<String, Object> stopped(SharedServer.StopResult r) {
        var outcome = r.outcome() == SharedServer.StopResult.Outcome.PREDATES_STOP
                ? SharedServer.StopResult.Outcome.COULD_NOT_STOP : r.outcome();
        return Json.obj("outcome", outcome.name().toLowerCase(java.util.Locale.ROOT), "pid", r.pid() > 0 ? r.pid() : null, "reason", r.reason());
    }

    /**
     * Starts answering, with health's {@code gpuBackend} read in the background and no {@code devices}: listing them loads
     * the engine library, which a test's server mustn't ({@link #main} lists them, {@link #start(Supplier, Supplier)}).
     */
    void start() { start(StudioServer::gpuBackend, List::of); }

    /** backend: what reads the {@code gpuBackend} health gives (a test's own); no {@code devices}. */
    void start(Supplier<String> backend) { start(backend, List::of); }

    /** gpuBackend for this build's engine libraries. */
    private static String gpuBackend() { return gpuBackend(List.of("fornax_llama", "stable-diffusion")); }

    /** backend: what reads the {@code gpuBackend} health gives (a test's own); devices, what reads its {@code devices}. */
    void start(Supplier<String> backend, Supplier<List<Map<String, Object>>> devices) {
        gpuBackend.completeAsync(backend);
        this.devices.completeAsync(devices);
        http.start();
    }

    void stop() {
        http.stop(0);
        pulls.cancelAll();   // what has arrived stays, for the next pull to resume
        serverDownloads.cancelAll();   // a download on the server goes on there
        placement.close();   // cuts off requests under way on the server
    }

    public static void main(String[] args) throws Exception {
        // Before any engine loads: an abort() would leave a core holding the prompts, the models and the secret. The
        // hard limit is inherited by what this starts (ffmpeg), which is intended: it handles the same frames and sound.
        CoreDumps.offForThisServer("Fornax4j Studio's server");
        // Every setting is read before anything starts, and a malformed one ends the start in one line saying which
        OptionalLong parent;
        int port;
        Budget budget;
        MemorySetting memory;
        Set<Catalog.Kind> stubs;
        Locations where;
        Duration idle, shutdown;
        Engine engine;
        Path serverCommand;
        Embedding embedding;
        try {
            engine = engine(System.getenv(ENGINE), System.getenv("FORNAX_SERVER"));
            serverCommand = engine == Engine.SHARED ? serverCommand(System.getenv(SERVER_COMMAND)) : null;
            embedding = Embedding.of(System.getenv("FORNAX_STUDIO_PLUGINS"), System.getenv("FORNAX_STUDIO_CORS_ORIGINS"),
                    System.getenv("FORNAX_STUDIO_VOICE_PLUGIN"));
            parent = parentPid(System.getenv("FORNAX_STUDIO_PARENT_PID"));
            port = setting("fornax.studio.port", "FORNAX_STUDIO_PORT", "5191", "a port, from 0 to 65535",
                    v -> (int) within(v, 0, 65535));
            stubs = stubKinds(setting("fornax.studio.stub", "FORNAX_STUDIO_STUB", ""));
            // The default home only when none is set: it may move the one from before the rename.
            where = locations(setting("fornax.studio.home", "FORNAX_STUDIO_HOME", ""), setting("fornax.studio.state", STATE, ""),
                    Path.of(System.getProperty("user.home")), System.err);
            memory = memory(where.settings(), System.err);
            budget = memory.budget();
            idle = setting("fornax.studio.idle", "FORNAX_STUDIO_IDLE_MINUTES", "15", "a whole number of minutes, 0 or more",
                    v -> Duration.ofMinutes(within(v, 0, MAX_IDLE_MINUTES)));
            shutdown = setting("fornax.studio.shutdown", "FORNAX_STUDIO_SHUTDOWN_SECONDS", "10", "a whole number of seconds, 0 or more",
                    v -> Duration.ofSeconds(within(v, 0, Long.MAX_VALUE)));
        } catch (IllegalArgumentException e) {
            System.err.println("[fornax-studio] " + e.getMessage());   // the app shows its backend's last line
            System.exit(1);
            return;
        }

        var studio = new Studio(new Catalog(), budget, idle, stubs, where.outputs());
        Pulls pulls = Pulls.standard(studio.catalog());
        String secret = System.getenv("FORNAX_STUDIO_SECRET");
        FornaxServer embedded = null;
        Placement placement;
        if (engine == Engine.SERVER) {
            String key = serverKey(secret);
            try {
                embedded = embeddedServer(where.state(), budget, idle, key, pulls, studio.catalog().root(), FornaxServer.DEFAULT_PORT,
                        m -> System.err.println("[fornax-studio] server: " + m), embedding);
            } catch (IOException | RuntimeException e) {   // a keys file refused, or a saved pin that fails
                System.err.println("[fornax-studio] the Fornax4j Server in this backend didn't start: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
                System.exit(1);
                return;
            }
            placement = hostedPlacement(embedded, key, FornaxServer.DEFAULT_PORT);
        } else if (engine == Engine.SHARED) {
            sharedNotes(embedding).forEach(line -> System.err.println("[fornax-studio] " + line));
            // joined before Studio answers, so that its first status says where models run; a start can take a while
            placement = Placement.shared(sharedOptions(serverCommand, BUILD.version()), Fornax::shared,
                    m -> System.err.println("[fornax-studio] " + m));
        } else {
            placement = Placement.fromEnvironment();
        }
        var server = studioServer(studio, port, Mp4.find(setting("fornax.studio.ffmpeg", "FORNAX_STUDIO_FFMPEG", "")),
                pulls, secret, placement, embedded, shutdown);
        FornaxServer inside = embedded;
        server.memory = memory;
        server.about = new ModelAbout(where.state(), server.pulls.endpoint(), server::hubToken, Clock.systemUTC(), System.err);
        server.folders = new SaveFolders(where.settings(), studio.outputs(), where.homeSet(),
                UserFolders.of(UserFolders.Os.of(System.getProperty("os.name")), System::getenv, Path.of(System.getProperty("user.home"))));
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            shutdown(server, studio, shutdown, System.err);
            if (inside != null) inside.close(shutdown);   // after Studio's routes, which call its models, have stopped
        }, "fornax-studio-shutdown"));
        if (parent.isPresent()) {
            ProcessHandle.of(parent.getAsLong()).ifPresentOrElse(
                    p -> p.onExit().thenRun(() -> System.exit(0)),
                    () -> System.exit(0));
        }
        server.start(StudioServer::gpuBackend, () -> server.devicesHere(Devices::list));
        if (budget.source() == Budget.Source.DEFAULT) System.err.println("[fornax-studio] warning: " + budget.describe());
        // The line the desktop app waits for (it then asks /api/health, as it does of the Next.js server).
        System.out.println("[fornax-studio] listening on http://127.0.0.1:" + server.port() + " (cache " + studio.catalog().root()
                + ", " + budget.describe() + (stubs.isEmpty() ? "" : ", stubs " + stubs)
                + (server.placement.server() == null ? "" : (server.placement.inProcess() ? ", in-process server "
                        : server.placement.shared() ? ", shared server " : ", server ") + server.placement.server())
                + (server.placement.notJoined() == null ? ""
                        : ", shared server not joined: " + server.placement.notJoined())
                + (server.placement.valid() ? "" : ", Settings' server unusable: " + server.placement.problem())
                + ")");
    }

    /**
     * {@code FORNAX_STUDIO_PARENT_PID}'s process id: none when it is unset or blank. Checked before anything starts.
     *
     * @throws IllegalArgumentException for a value that isn't a process id (a whole number above 0), its message one
     *                                  line naming the variable and the value
     */
    static OptionalLong parentPid(String value) {
        if (value == null || value.isBlank()) return OptionalLong.empty();
        return OptionalLong.of(checked("FORNAX_STUDIO_PARENT_PID", value, "a process id; leave it unset to run without a parent",
                v -> within(v, 1, Long.MAX_VALUE)));
    }

    /**
     * The shutdown hook's work: stops answering, then frees every model's memory on the GPU, waiting at most
     * {@code timeout} for the loads and requests under way. A load stuck in native code would otherwise keep the process
     * from exiting; each model left is named on {@code err}, and its memory freed by the process's end.
     */
    static void shutdown(StudioServer server, Studio studio, Duration timeout, PrintStream err) {
        server.stop();
        for (ModelPool.Entry e : studio.close(timeout))
            err.println("[fornax-studio] " + StoppedWaiting.words(e.key(), e.loading(), timeout));
    }

    /**
     * Studio's server over {@code placement}. Should it fail (its port in use, say), {@code inside}, the server in this
     * backend ({@link #embeddedServer}, or null), is closed first: its listener's thread would otherwise keep the process
     * running, its models loaded, with no line for the app to wait on and no shutdown hook yet to end it.
     */
    static StudioServer studioServer(Studio studio, int port, String ffmpeg, Pulls pulls, String secret, Placement placement,
                                     FornaxServer inside, Duration shutdown) throws IOException {
        try { return new StudioServer(studio, port, ffmpeg, pulls, secret, placement); }
        catch (IOException | RuntimeException | Error e) {
            if (inside != null) inside.close(shutdown);
            throw e;
        }
    }

    /**
     * Which engine runs Studio's models: Studio's own pool ({@code studio}, the default), a Fornax4j Server in it
     * ({@code server}), or the one this user's apps share ({@code shared}).
     */
    static final String ENGINE = "FORNAX_STUDIO_ENGINE";

    /** What {@link #ENGINE} chooses. */
    enum Engine {
        /** Studio's own pool, as before: the default. */
        STUDIO,
        /** A Fornax4j Server in this backend ({@link #embeddedServer}), which other apps on this computer may use. */
        SERVER,
        /** The Fornax4j Server this user's apps share on this computer ({@link Placement#shared}). */
        SHARED
    }

    /**
     * What {@link #ENGINE} says runs the models: unset, blank or {@code studio} for Studio's own pool, as before;
     * {@code server} or {@code shared}, case aside.
     *
     * @throws IllegalArgumentException for any other value, or {@code server} or {@code shared} with
     *                                  {@code FORNAX_SERVER} set: a server elsewhere already runs them; never naming
     *                                  that URL, which may hold a password
     */
    static Engine engine(String engine, String server) {
        String e = engine == null ? "" : engine.strip().toLowerCase(java.util.Locale.ROOT);
        Engine chosen = switch (e) {
            case "", "studio" -> Engine.STUDIO;
            case "server" -> Engine.SERVER;
            case "shared" -> Engine.SHARED;
            default -> throw new IllegalArgumentException(ENGINE + " is studio, server or shared");
        };
        if (chosen != Engine.STUDIO && server != null && !server.isBlank())
            throw new IllegalArgumentException(ENGINE + "=" + e + (chosen == Engine.SERVER ? " runs a server in Studio"
                    : " runs the models on the shared server")
                    + "; FORNAX_SERVER names one elsewhere: set one or the other");
        return chosen;
    }

    /** Studio's own {@code fornax} launcher, for the shared server ({@link #serverCommand}). */
    static final String SERVER_COMMAND = "FORNAX_STUDIO_SERVER_COMMAND";

    /**
     * {@link #SERVER_COMMAND}'s launcher: the {@code fornax} Studio bundles, rendered by the app to a file of its own,
     * which starts the shared server where Fornax4j isn't installed, or where the installed launcher is too old for
     * this Studio ({@link #sharedOptions}); null when it is unset or blank, so that only an installed one can start it.
     * Whether it is a file that runs is said once it is needed, by {@code SharedServer}, as it may be put in place
     * after this backend starts.
     *
     * @throws IllegalArgumentException for a value that isn't a full path, naming the variable and the value
     */
    static Path serverCommand(String value) {
        if (value == null || value.isBlank()) return null;
        Path p;
        try { p = Path.of(value.strip()); }
        catch (java.nio.file.InvalidPathException e) { p = null; }
        if (p == null || !p.isAbsolute())
            throw new IllegalArgumentException(SERVER_COMMAND + " is the full path of Studio's own fornax launcher, "
                    + "not " + value.strip());
        return p;
    }

    /**
     * How the shared server is joined ({@link Placement#shared}), by {@code Fornax.shared} at first and again after a
     * restart: the default data directory, the one every app of this user's shares; {@code serverCommand}, Studio's
     * own launcher, for a machine where Fornax4j isn't installed, or in place of an installed one too old for this
     * Studio ({@link SharedServer.Options.Builder#olderInstall}: fornax4j#1205's decision b, which the placement sets,
     * as it does {@link SharedServer.Options.Builder#onRejoin}); and {@code version}, this Studio's Fornax4j version (its build's, {@link BuildFacts#version}), as the server's
     * check, since this jar's manifest doesn't say it: a running server of an older version, or of another line, is
     * refused as {@code IncompatibleServer}, and its words are what the status says. Null checks no version (a
     * build that skipped the facts).
     */
    static SharedServer.Options.Builder sharedOptions(Path serverCommand, String version) {
        return SharedServer.Options.builder().serverCommand(serverCommand).clientVersion(version);
    }

    /**
     * What the backend says at start of what the shared server doesn't do for Studio, one line each: the app's
     * plugins, voice plugin and web origins are given to Studio's own server alone ({@link Embedding}), as plugins
     * stay with it until they have a caller of their own (fornax4j#1183, #1205's decision d), so they aren't loaded.
     * Empty when the app gives none.
     */
    static List<String> sharedNotes(Embedding embedding) {
        if (embedding.plugins() == null && embedding.voicePlugin() == null && embedding.origins().isEmpty())
            return List.of();
        return List.of(PLUGINS_NEED_OWN_SERVER);
    }

    /** {@link #sharedNotes}' line. */
    static final String PLUGINS_NEED_OWN_SERVER = "plugins need Studio's own server (FORNAX_STUDIO_ENGINE=server), not "
            + "the shared one: FORNAX_STUDIO_PLUGINS, FORNAX_STUDIO_VOICE_PLUGIN and FORNAX_STUDIO_CORS_ORIGINS are "
            + "for it, so none is loaded or given to the shared server";

    /**
     * The Fornax4j Server that runs Studio's models in this backend ({@link #ENGINE}), started: on this computer only
     * (127.0.0.1, on {@code port}, else a free port: {@link #listen}), its pins and saved state in {@code home/server},
     * Studio's budget and idle time, and the Hub token the app gives ({@link Pulls#token}), read as each download asks,
     * else the Hub's own (HF_TOKEN, or the token file) as found at start ({@link #serverHubToken}). Never without a
     * key: {@code key}, the app's secret for this launch, else one made here, which only this backend knows. A keys
     * file at {@code home/server/keys} (the app writes it, for other apps on this computer) gives more keys, read only
     * when there at start. No plugins, and so no voice plugin: the app's come through the overload with an
     * {@link Embedding}.
     *
     * @param key  what a request to it must carry: never null ({@link #serverKey})
     *
     * @param idle Studio's idle time: zero unloads a model as soon as it is idle, as Studio's own pool does
     *
     * @param port the port it wants: {@link FornaxServer#DEFAULT_PORT} in {@link #main}, a test's own in tests, so that
     *             none depends on that one being free on the machine it runs on; 0 for any free one
     *
     * @param log  the server's log, which also says the address it listens on, and why, when not on the port it wanted
     */
    static FornaxServer embeddedServer(Path home, Budget budget, Duration idle, String key, Pulls pulls, Path cache,
                                       int port, java.util.function.Consumer<String> log) throws IOException {
        return embeddedServer(home, budget, idle, key, pulls, cache, port, log, Embedding.NONE);
    }

    /**
     * What the app gives the server in this backend besides Studio's own settings ({@link #embeddedServer}): its
     * plugins file, the web origins that may call it, and which of its plugins listens and speaks.
     *
     * @param plugins      the plugins file, or null for none
     * @param origins      the origins, as {@code --cors} takes them; empty for none
     * @param voicePlugin  the plugin that listens and speaks, the server's voice plugin
     *                     ({@link FornaxServer.Builder#voicePlugin}), or null for none
     */
    record Embedding(Path plugins, List<String> origins, String voicePlugin) {
        static final Embedding NONE = new Embedding(null, List.of(), null);

        Embedding { origins = List.copyOf(origins); }

        /** From the environment's values, each blank or null for none; origins comma-separated. */
        static Embedding of(String plugins, String origins, String voicePlugin) {
            List<String> o = origins == null ? List.of() : java.util.Arrays.stream(origins.split(",")).map(String::strip)
                    .filter(v -> !v.isEmpty()).toList();
            for (String v : o)
                if (!v.equals("*") && !v.matches("https?://[^/?#\\s]+/?"))
                    throw new IllegalArgumentException("FORNAX_STUDIO_CORS_ORIGINS is web origins, comma-separated "
                            + "(http://127.0.0.1:5173), not " + v);
            return new Embedding(plugins == null || plugins.isBlank() ? null : Path.of(plugins.strip()), o,
                    voicePlugin == null || voicePlugin.isBlank() ? null : voicePlugin.strip());
        }
    }

    /**
     * {@link #embeddedServer(Path, Budget, Duration, String, Pulls, Path, int, java.util.function.Consumer)}, with what
     * the app gives besides ({@link Embedding}): its plugins, loaded as {@code fornax server --plugins} loads them, so
     * that one runs in Studio's process on Studio's models; its origins; and its voice plugin, whose voice routes
     * ({@code /api/voice}) the server serves on its listener and under its keys ({@link FornaxServer.Builder#voicePlugin}).
     */
    static FornaxServer embeddedServer(Path home, Budget budget, Duration idle, String key, Pulls pulls, Path cache,
                                       int port, java.util.function.Consumer<String> log, Embedding embedding) throws IOException {
        Path dir = home.resolve("server");
        Files.createDirectories(dir);
        FornaxHub hub = FornaxHub.builder().cacheRoot(cache).endpoint(pulls.endpoint())
                .token(serverHubToken(pulls, HubToken.find().orElse(null)), "Fornax4j Studio's settings, or HF_TOKEN")
                .build();
        var b = FornaxServer.builder().host("127.0.0.1")
                .apiKey(java.util.Objects.requireNonNull(key, "key"))
                .dataDir(dir).budget(budget).idleTimeout(idle.isZero() ? Duration.ofMillis(1) : idle).hub(hub).log(log);
        if (Files.exists(dir.resolve("keys"))) b.keysFile(dir.resolve("keys"));
        if (embedding.plugins() != null) b.plugins(embedding.plugins());
        embedding.origins().forEach(b::corsOrigin);
        b.voicePlugin(embedding.voicePlugin());
        FornaxServer server = listen(b, port).start();
        Integer taken = portTaken(port, server.port());
        // one line, with the address: the app's log shows a backend's lines as they come, and this is what to look for
        log.accept("listening on http://127.0.0.1:" + server.port() + (taken == null ? "" : ", not on " + taken
                + ", which is in use (by another Fornax4j Server or Studio, perhaps): other apps on this computer find it "
                + "at this address instead"));
        return server;
    }

    /**
     * {@code b} built on {@code port} while that is free ({@link #portFree}), else on a free port, which
     * {@link #portTaken} says: so other apps on this computer find the server where they would find a
     * {@code fornax server}, at the same address from one launch to the next, but a second Studio, or a
     * {@code fornax server} already there, doesn't stop this one starting. A bind that fails all the same (something
     * took the port since the look) falls back too. Only the port changes, never the host, so the server stays on
     * loopback.
     */
    static FornaxServer listen(FornaxServer.Builder b, int port) throws IOException {
        if (port != 0 && portFree(port)) {
            try { return b.port(port).build(); }
            catch (java.net.BindException e) { /* taken since the look: a free port, as below */ }
        }
        return b.port(0).build();
    }

    /**
     * Whether nothing holds {@code port} on 127.0.0.1 or on every address (0.0.0.0), found by binding a socket to each,
     * never listening or connecting, and closing it at once, so the port is left as it was. Looking at both addresses
     * makes the default port's fallback the same on every OS, whatever another program on this computer listens on; a
     * connection of an earlier run still in TIME_WAIT doesn't count ({@code SO_REUSEADDR}), so a restart keeps the port.
     * A program listening on only another address of this computer, a LAN one say, counts as using the port too.
     */
    static boolean portFree(int port) throws IOException {
        for (String address : List.of("0.0.0.0", "127.0.0.1")) {
            try (var probe = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.INET)) {
                probe.setOption(java.net.StandardSocketOptions.SO_REUSEADDR, true);
                probe.bind(new java.net.InetSocketAddress(java.net.InetAddress.getByName(address), port));
            } catch (java.net.BindException e) {
                return false;
            }
        }
        return true;
    }

    /** {@code wanted}, when the server listens on {@code bound} because that one was in use; else null. */
    static Integer portTaken(int wanted, int bound) { return wanted != 0 && bound != wanted ? wanted : null; }

    /**
     * Where Studio's models run with {@code server} in this backend: at the address it listens on, the port it bound
     * (which {@code GET /api/placement}'s {@code server} gives the app), and {@code portTaken} when that isn't the port
     * it wanted, {@code port} ({@link #portTaken}).
     */
    static Placement hostedPlacement(FornaxServer server, String key, int port) {
        return Placement.hosted(java.net.URI.create("http://127.0.0.1:" + server.port()), key, server.fornax(),
                portTaken(port, server.port()));
    }

    /**
     * The embedded server's Hub token, as each request to the Hub asks it: the app's ({@link Pulls#token}) while it has
     * given one, so a token set or cleared in Settings is used from the next request on, else {@code found}, the Hub's
     * own (HF_TOKEN, or the token file) as it was at start; null for none.
     */
    static java.util.function.Supplier<String> serverHubToken(Pulls pulls, String found) {
        return () -> {
            String t = pulls.tokenOr(null);
            return t != null ? t : found;
        };
    }

    /** The embedded server's key: the app's secret for this launch, else one made here ({@link #madeKey}). */
    static String serverKey(String secret) { return secret == null || secret.isBlank() ? madeKey() : secret.strip(); }

    /** A key no one else knows: 32 random bytes, as URL-safe base64. */
    static String madeKey() {
        byte[] b = new byte[32];
        new java.security.SecureRandom().nextBytes(b);
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /**
     * The kinds of work a stub can answer: each one Studio runs itself. An embedder, a speech, stems or rerank model only
     * ever runs on a server.
     */
    static final Set<Catalog.Kind> STUBBABLE = EnumSet.complementOf(
            EnumSet.of(Catalog.Kind.embedding, Catalog.Kind.speech, Catalog.Kind.stems, Catalog.Kind.rerank));

    /**
     * The kinds {@code FORNAX_STUDIO_STUB} names, as {@code image,song,video}. A kind no stub answers is refused with
     * the ones that can be, rather than taken and ignored, so a mistyped or unsupported kind fails the start.
     */
    static Set<Catalog.Kind> stubKinds(String setting) {
        Set<Catalog.Kind> kinds = EnumSet.noneOf(Catalog.Kind.class);
        for (String k : setting.split(",")) {
            String name = k.trim();
            if (name.isEmpty()) continue;
            Catalog.Kind kind = STUBBABLE.stream().filter(s -> s.name().equals(name)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("FORNAX_STUDIO_STUB: no stub answers '" + name
                            + "'; the kinds it takes are " + String.join(", ", STUBBABLE.stream().map(Enum::name).toList())));
            kinds.add(kind);
        }
        return kinds;
    }

    /**
     * {@code ~/.fornax-studio}. When only {@code ~/.kiln-studio} from before the rename exists, it is moved there once, so
     * earlier outputs come along. A move that can't be atomic (another disk) or fails keeps the old folder in use, and
     * {@code err} says why.
     */
    static Path defaultHome(Path userHome, PrintStream err) {
        Path home = userHome.resolve(".fornax-studio"), old = userHome.resolve(".kiln-studio");
        if (Files.exists(home, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(old)) return home;
        try {
            Files.move(old, home, StandardCopyOption.ATOMIC_MOVE);
            err.println("[fornax-studio] Moved " + old + ", from before the rename, to " + home);
            return home;
        } catch (IOException | UnsupportedOperationException | SecurityException e) {
            err.println("[fornax-studio] WARN: keeping " + old + " (from before the rename): it can't be moved to " + home + ": " + e);
            return old;
        }
    }

    /**
     * Where the backend keeps things (fornax-studio#321): {@code home}, whose {@code outputs} is the default folder for
     * what Studio makes; {@code state}, where its settings, notes, model summaries and usage, and its own server's
     * pins and keys are kept ({@code home} unless {@code FORNAX_STUDIO_STATE} names another, so a host can pass its
     * data folder for those while outputs go to the person's folders); and whether the person set
     * {@code FORNAX_STUDIO_HOME}, which keeps every output in {@code <home>/outputs} ({@link SaveFolders}).
     */
    record Locations(Path home, Path state, boolean homeSet) {
        Path outputs() { return home.resolve("outputs"); }

        Path settings() { return state.resolve(MemorySetting.FILE); }
    }

    /** {@link Locations}' state setting, as the property or environment names it. */
    static final String STATE = "FORNAX_STUDIO_STATE";

    /**
     * The locations from the start settings: {@code home} ({@code FORNAX_STUDIO_HOME}, "" for unset: then
     * {@link #defaultHome}) and {@code state} ({@code FORNAX_STUDIO_STATE}, "" for unset: then the home), each as given
     * (a folder's name may start or end with a space).
     *
     * @throws IllegalArgumentException for a state that isn't a full path, naming it as it was given
     */
    static Locations locations(String home, String state, Path userHome, PrintStream err) {
        Path h = home.isEmpty() ? defaultHome(userHome, err) : checked("FORNAX_STUDIO_HOME", home, "a folder", Path::of);
        Path s = state.isEmpty() ? h : checked(STATE, state, "a folder's full path", v -> {
            Path p = Path.of(v);
            if (!p.isAbsolute()) throw new IllegalArgumentException("not a full path");
            return p;
        });
        return new Locations(h, s, !home.isEmpty());
    }

    /** The longest idle time taken: what the pool's reaper can still take from the clock's {@link Instant} (it fails past it). */
    static final long MAX_IDLE_MINUTES = Instant.MAX.getEpochSecond() / 60;

    /** A setting taken as it is: its system property, else its environment variable, else {@code dflt}. */
    private static String setting(String property, String env, String dflt) {
        String v = System.getProperty(property);
        if (v == null || v.isBlank()) v = System.getenv(env);
        return v == null || v.isBlank() ? dflt : v;
    }

    /**
     * The pool's budget, and who chose it: the property, then the environment (a malformed one refused, as every start
     * setting is), then what Settings saved in {@code file} (one that can't be read passed over, with a warning), then
     * this machine's ({@link Budget#ofThisMachine}), which the status gives as {@code automatic} whichever is in force.
     */
    static MemorySetting memory(Path file, PrintStream err) { return memory(file, err, Budget::ofThisMachine); }

    /** {@link #memory(Path, PrintStream)}, with the machine's budget as {@code machine} works it out (a test's). */
    static MemorySetting memory(Path file, PrintStream err, Supplier<Budget> machine) {
        Budget automatic = machine.get();
        String property = System.getProperty("fornax.studio.budget"), env = System.getenv("FORNAX_STUDIO_BUDGET_GB");
        if (property != null && !property.isBlank() || env != null && !env.isBlank()) {
            long bytes = setting("fornax.studio.budget", "FORNAX_STUDIO_BUDGET_GB", "", "a number of GB above 0",
                    v -> MemorySetting.bytes(Double.parseDouble(v)));
            return new MemorySetting(file, Budget.set(bytes), property != null && !property.isBlank()
                    ? MemorySetting.Source.PROPERTY : MemorySetting.Source.ENVIRONMENT, automatic);
        }
        Double saved = MemorySetting.saved(file, err);
        return saved != null
                ? new MemorySetting(file, Budget.set(MemorySetting.bytes(saved)), MemorySetting.Source.SETTINGS, automatic)
                : new MemorySetting(file, automatic, MemorySetting.Source.of(automatic), automatic);
    }

    /**
     * A start setting: its system property, else its environment variable, else {@code dflt}, read by {@code parse}. A
     * value {@code parse} refuses (an {@link IllegalArgumentException}, a {@link NumberFormatException} among them) is
     * refused as {@link #refused} says, by the name it was given under.
     */
    static <T> T setting(String property, String env, String dflt, String expected, Function<String, T> parse) {
        String name = property, v = System.getProperty(property);
        if (v == null || v.isBlank()) {
            name = env;
            v = System.getenv(env);
        }
        if (v == null || v.isBlank()) return parse.apply(dflt);
        return checked(name, v, expected, parse);
    }

    /**
     * {@code value}, as it is (a folder's name may start or end with a space), read by {@code parse}; refused
     * ({@link #refused}) where {@code parse} refuses it.
     */
    static <T> T checked(String name, String value, String expected, Function<String, T> parse) {
        try { return parse.apply(value); }
        catch (IllegalArgumentException | ArithmeticException e) { throw refused(name, value, expected); }
    }

    /**
     * A malformed start setting's refusal, one line naming it and its value: {@code NAME is "value", not expected}.
     * Control characters in the value print as {@code ?}, so the line stays one.
     */
    static IllegalArgumentException refused(String name, String value, String expected) {
        return new IllegalArgumentException(name + " is \"" + value.strip().replaceAll("\\p{Cntrl}", "?") + "\", not " + expected);
    }

    /**
     * {@code value}, stripped, as a whole number from {@code min} to {@code max}; else an IllegalArgumentException (a
     * NumberFormatException among them), for {@link #checked}.
     */
    static long within(String value, long min, long max) {
        long v = Long.parseLong(value.strip());
        if (v < min || v > max) throw new IllegalArgumentException();
        return v;
    }

    // ---- routes ----

    private void health(HttpExchange ex) throws IOException {
        json(ex, 200, Json.obj("ok", true, "name", "fornax-studio-server", "java", Runtime.version().toString(),
                "fornaxLibraryPath", System.getProperty("fornax.library.path", System.getenv("FORNAX_LIBRARY_PATH")),
                "cacheRoot", studio.catalog().root().toString(), "stubs", studio.stubs().stream().map(Enum::name).sorted().toList(),
                "ffmpeg", ffmpeg, "fornaxVersion", StudioServer.class.getPackage().getImplementationVersion(),
                "gpuBackend", gpuBackend.exceptionally(e -> null).getNow(null), "fornaxCommit", BUILD.commit(),
                "engines", BUILD.shipped(BuildFacts::located).stream().map(e -> Json.obj("name", e.name(), "version", e.version())).toList(),
                "devices", devices.exceptionally(e -> List.of()).getNow(List.of()), "budget", studio.budget().json()));
    }

    /** What this jar is built from, for health. */
    private static final BuildFacts BUILD = BuildFacts.read();

    /**
     * The GPU runtimes these libraries are built for ("Vulkan", or "HIP (ROCm), Vulkan"), or null when none is found: CPU
     * builds, or libraries that can't be read, or that come from a natives jar ({@link NativeLibrary#locate}).
     */
    static String gpuBackend(List<String> libraries) {
        var found = new TreeSet<String>();
        for (String name : libraries) {
            try {
                NativeLibrary.locate(name).flatMap(NativeLibrary::gpuRuntime).ifPresent(found::add);
            } catch (UnsatisfiedLinkError | InvalidPathException e) {
                // A relative path, or no path at all, which loading refuses too: what it is built for isn't known.
            }
        }
        return found.isEmpty() ? null : String.join(", ", found);
    }

    /**
     * The devices models run on here ({@link #devices(Supplier)}), or none where models run on a server: About then says
     * the server's ({@link Placement#status}), and listing them would start this computer's GPU runtime for nothing (on
     * a CUDA or HIP build, a context on each GPU). The app starts the backend again when the server changes.
     */
    List<Map<String, Object>> devicesHere(Supplier<List<Devices.Device>> list) {
        return placement.onServer() ? List.of() : devices(list);
    }

    /**
     * The devices models run on here, as {@link Devices#list} reads them, in the shape a Fornax4j Server's
     * {@code /health} gives them ({@link Placement#devices}): {@code name}, {@code backend}, {@code type} ({@code cpu},
     * {@code gpu}, {@code integrated_gpu}, {@code accelerator} or {@code other}) and {@code label}, one line for people.
     * Empty where they can't be listed: no engine library, or one from before the list. {@code list} reads them
     * ({@link Devices#list}, or a test's own), and throws as it does.
     */
    static List<Map<String, Object>> devices(Supplier<List<Devices.Device>> list) {
        try {
            return list.get().stream().map(d -> Json.obj("name", d.name(), "backend", d.backend(),
                    "type", d.type().name().toLowerCase(Locale.ROOT), "label", d.label())).toList();
        } catch (IllegalStateException | LinkageError e) {
            System.err.println("[fornax-studio] the devices models run on can't be listed, so About can't say them: " + e.getMessage());
            return List.of();
        }
    }

    /** Loads a model where models run ({@link #models}); here, while models here are on ({@link Placement#requireLocal}). */
    private void load(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        String id = Json.str(req, "id", "");
        int contextLength = contextLength(req);
        if (!placement.onServer()) studio.catalog().find(id).ifPresent(placement::requireLocal);
        json(ex, 200, models().load(id, contextLength));
    }

    /** A load's or pin's {@code contextLength}: 0 when it says none (absent or null), else a whole number of tokens. */
    static int contextLength(Map<String, Object> req) {
        Object n = req.get("contextLength");
        return n == null ? 0 : tokens(n, "contextLength");
    }

    /** A context size as a request gives it: a whole number of tokens, from 1 to the largest int. */
    static int tokens(Object n, String field) {
        if (n instanceof Number num) {
            double d = num.doubleValue();
            if (d >= 1 && d <= Integer.MAX_VALUE && d == Math.rint(d)) return (int) d;
        }
        throw new IllegalArgumentException(field + ": a whole number of tokens, at least 1");
    }

    /**
     * {"id"} unloads that model. {"id": "*"} unloads every model not in use but the pinned ones, which a pin is for;
     * "includePinned": true unloads and unpins those too, once the app has asked whoever pinned them.
     */
    private void unload(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        json(ex, 200, models().unload(Json.str(req, "id", ""), Json.bool(req, "includePinned", false)));
    }

    /**
     * {"model": id, "messages": [{"role", "content"}], "maxTokens", "temperature", "seed", "think": false, "frequencyPenalty"}
     * think false asks the model to answer without reasoning (Options.withThinking), where its template can turn it off.
     * frequencyPenalty is worked out here ({@link #frequencyPenalty(Map, Catalog.Model, boolean)}), a chat being free
     * text: the request's, 0 included; else the model's own default (MedGemma's); else 0.
     * done's "ranOn" says where it ran: "this computer", or the Fornax4j Server's URL ({@link Placement}).
     */
    private void chat(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        var m = models().known(Json.str(req, "model", ""), Catalog.Kind.chat);
        List<LlamaModel.Message> messages = new ArrayList<>();
        for (Object o : Json.list(req, "messages")) {
            @SuppressWarnings("unchecked") var msg = (Map<String, Object>) o;
            messages.add(new LlamaModel.Message(Json.str(msg, "role", "user"), Json.str(msg, "content", "")));
        }
        if (messages.isEmpty()) throw new IllegalArgumentException("no messages");
        double penalty = frequencyPenalty(req, m, false);   // free text: this route takes no schema or tools
        var options = new LlamaModel.Options((int) Json.num(req, "maxTokens", 1024), (float) Json.dbl(req, "temperature", 0.7),
                (float) Json.dbl(req, "topP", 0.9), (float) Json.dbl(req, "minP", 0.05), (int) Json.num(req, "seed", -1),
                Json.bool(req, "think", true)).withFrequencyPenalty(penalty);
        var where = place(m, Capability.CHAT);

        try (var sse = new Sse(ex)) {
            try (var run = run(sse, m, where, Engines.Chat.class)) {
                var pieces = new AtomicInteger();
                var first = new AtomicLong();
                long t0 = System.nanoTime();
                // The page shows the reasoning from <think> tags in the text, as the model's raw output had them: the
                // reasoning, streamed apart from the answer now, goes inside them.
                var thinking = new java.util.concurrent.atomic.AtomicBoolean();
                java.util.function.Consumer<String> send = piece -> {
                    if (first.get() == 0) first.set(System.nanoTime());
                    pieces.incrementAndGet();
                    sse.stream("token", Json.obj("text", piece));
                };
                var r = run.model().chat(messages, options, piece -> {
                    if (thinking.getAndSet(false)) send.accept("\n</think>\n\n");   // the answer closes the reasoning
                    send.accept(piece);
                }, reasoning -> {
                    if (!thinking.getAndSet(true)) send.accept("<think>\n");
                    send.accept(reasoning);
                });
                if (thinking.get()) send.accept("\n</think>\n\n");
                String text = r.reasoning().isEmpty() ? r.text() : "<think>\n" + r.reasoning() + "\n</think>\n\n" + r.text();
                var finished = done(run, t0, first.get(), r.promptTokens(), r.generatedTokens(), Json.obj("text", text));
                sse.send("done", finished);
                used(m.id(), finished);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * The frequency penalty a chat Studio starts is run with (#835), worked out once, at the route, and sent as an
     * explicit number to the engine here and to a server alike, so the two answer alike and nothing below works it out
     * again: the request's own ({@link #frequencyPenalty(Map)}), 0 included; else, for free text, the model's own default
     * ({@code m}'s {@code frequencyPenalty} default, which only a model named by its catalogue name has: MedGemma's);
     * else 0. A {@code constrained} chat ({@link ModelSet.ChatDefaults#constrained}: a schema, tools it may call) gets
     * no default, as the runtime gives it none.
     *
     * <p>Studio's engines here are llama.cpp's, which take a penalty. A server's language engine may be jitllm, which
     * refuses one other than 0, but it runs no vision model, and only vision models have a default
     * ({@code JitLlmProviderTest}), so a default never reaches it; a value the page sends is refused there, as asked.
     */
    static double frequencyPenalty(Map<String, Object> req, Catalog.Model m, boolean constrained) {
        Double own = m.defaults().get("frequencyPenalty") instanceof Number n ? n.doubleValue() : null;
        Double penalty = new ModelSet.ChatDefaults(own).frequencyPenalty(frequencyPenalty(req), constrained);
        return penalty == null ? 0.0 : penalty;
    }

    /**
     * A request's {@code "frequencyPenalty"}, OpenAI's {@code frequency_penalty} from -2 to 2, as the page sends it: 0
     * included (off), null where it sends none (or null); anything else is a 400.
     */
    static Double frequencyPenalty(Map<String, Object> req) {
        Object p = req.get("frequencyPenalty");
        if (p == null) return null;
        if (p instanceof Number n && Math.abs(n.doubleValue()) <= org.fornax4j.api.internal.Requests.MAX_PENALTY)
            return n.doubleValue();
        throw new IllegalArgumentException("frequencyPenalty is a number from -2 to 2, or null for none");
    }

    /**
     * The tool-calling demo: {"model", "messages", "maxTokens", "temperature", "frequencyPenalty"}. The model is offered
     * {@link Tools}; each call it makes is run here and its answer given back, until it answers in words (at most six
     * rounds). Its tools constrain its output, so its frequency penalty is the request's or 0, never the model's default
     * ({@link #frequencyPenalty(Map, Catalog.Model, boolean)}).
     */
    @SuppressWarnings("unchecked")
    private void chatTools(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        var m = models().known(Json.str(req, "model", ""), Catalog.Kind.chat);
        List<Object> messages = new ArrayList<>(Json.list(req, "messages"));
        if (messages.isEmpty()) throw new IllegalArgumentException("no messages");
        // what each round asks with, but its messages: tools it may call, so constrained
        var asked = Json.obj("tools", Tools.DEFINITIONS, "tool_choice", "auto",
                "max_tokens", Json.num(req, "maxTokens", 1024), "temperature", Json.dbl(req, "temperature", 0.7));
        asked.put("frequency_penalty", frequencyPenalty(req, m, ModelSet.ChatDefaults.constrained(asked)));
        if (req.get("seed") != null) asked.put("seed", Json.num(req, "seed", -1));
        var where = place(m, Capability.CHAT);

        try (var sse = new Sse(ex)) {
            try (var run = run(sse, m, where, Engines.Chat.class)) {
                long t0 = System.nanoTime();
                var first = new AtomicLong();
                long prompt = 0, generated = 0;
                for (int round = 0; round < 6; round++) {
                    var call = Json.obj("messages", messages);
                    call.putAll(asked);
                    String reply = run.model().chatJson(Json.write(call), piece -> {
                        if (first.get() == 0) first.set(System.nanoTime());
                        sse.stream("token", Json.obj("text", piece));
                    });
                    Map<String, Object> r = Json.object(reply);
                    var usage = r.get("usage") instanceof Map<?, ?> u ? (Map<String, Object>) u : Map.<String, Object>of();
                    prompt += Json.num(usage, "prompt_tokens", 0);
                    generated += Json.num(usage, "completion_tokens", 0);
                    var message = (Map<String, Object>) r.getOrDefault("message", Json.obj("role", "assistant", "content", ""));
                    sse.send("assistant", Json.obj("message", message, "finishReason", r.get("finish_reason")));
                    List<Object> calls = Json.list(message, "tool_calls");
                    messages.add(message);
                    if (calls.isEmpty()) break;
                    for (Object c : calls) {
                        var tc = (Map<String, Object>) c;
                        var fn = (Map<String, Object>) tc.getOrDefault("function", Map.of());
                        String name = Json.str(fn, "name", "");
                        Object rawArgs = fn.get("arguments");
                        Map<String, Object> args;
                        try {
                            args = rawArgs instanceof Map<?, ?> a ? (Map<String, Object>) a
                                    : rawArgs == null || rawArgs.toString().isBlank() ? Map.of() : Json.object(rawArgs.toString());
                        } catch (IllegalArgumentException bad) {
                            args = Map.of();
                        }
                        String result = Tools.call(name, args);
                        sse.send("tool", Json.obj("id", tc.get("id"), "name", name, "arguments", args, "result", result));
                        messages.add(Json.obj("role", "tool", "tool_call_id", Json.str(tc, "id", name), "name", name, "content", result));
                    }
                }
                var done = done(run, t0, first.get(), prompt, generated, Json.obj());
                // chatJson streams only the reply's words, not its reasoning or tool calls: over the whole exchange, then.
                done.put("tokensPerSecond", generated / Math.max(1e-9, (double) done.get("seconds")));
                sse.send("done", done);
                // a use, but not its speeds: the exchange's take in its tool calls and each round's prompt, not the model's
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * {"model", "prompt", "width", "height", "steps", "cfg", "seed", "image"}: the preset's defaults for those left out.
     * {@code image} is the reference images, as OpenAI's images-edit request has them beside its prompt: one data: URL, or
     * a list of up to the preset's "maxRefImages" ({@link #MAX_REF_IMAGES} without one). A model that edits a picture
     * needs one, and one that takes none refuses them (the preset's "refImages" default says which). An empty string,
     * alone or in the list, is none. Without a width and height, an edit is the first reference's size
     * ({@link #refSide}). done: "url", "file", "width", "height", "steps",
     * "cfg", "seed", "seconds", "secondsPerStep", "refImages", "stub", "ranOn" ("this computer" or the server's URL),
     * "textEncoder" (as the request named it, or null for the model's own) and "revisedPrompt" (the prompt upsampler's
     * caption the image was drawn from, as the model gave it, or null where the request didn't ask for one).
     *
     * <p>{@code textEncoder} draws with another text encoder in place of the model's own (#813), such as a fine-tune of
     * it published as a language model (the chat models {@code /api/models} lists with {@code textEncoderFor}): an
     * {@code org/name[@commit][:TAG]} reference or a chat model's alias, as a server's {@code text_encoder} takes it.
     * Here it is found in this computer's cache and model folders alone ({@link #cachedTextEncoder}), and never
     * downloaded, as the request is for the image model, not for every file it names: one not there is a 404, and a
     * path a 400 whether or not a file is there, as on a server, so that the page and the server take the same names.
     * It is checked against the model's own encoder from the headers alone ({@link Studio#withTextEncoder}), a 400
     * naming both shapes, before the stream starts and anything loads; then drawn with the pool's variant of the model
     * with that file, which a plain request never shares. With a server it is sent as fornax-api's
     * {@code withTextEncoder}, and the server finds and checks it in its own cache, its refusal the stream's error.
     *
     * <p>{@code upsample} (a JSON boolean, false where left out) has the model's prompt upsampler rewrite the prompt,
     * and the reference images of an edit, into the detailed caption the model was trained on, which is drawn instead
     * (FLUX 3 Image Klein's, fornax4j#773; fornax-studio#226). Here its files are found on this computer's disk before
     * the stream starts and anything loads ({@link #upsamplerFiles}): a model whose set has none is a 400, and one whose
     * upsampler isn't downloaded a 404 (code model_not_found, field upsample) with the command that pulls it; it is never
     * downloaded for a request. In the stream, a status {@code {"state": "upsampling", "model", "sizeBytes", "ranOn"}}
     * comes first, then the upsampler is loaded, asked and freed, its memory held from the pool's budget meanwhile,
     * before the image model loads ({@link #upsampled}); a caption the model left empty, or one longer than an image
     * prompt may be, is the stream's error. One request upsamples at a time, the others waiting their turn, and the
     * upsampler's memory is refused (the stream's error), not waited for, when the pool can't make room for it. An
     * upsample can't be stopped once begun, as its engine has no stop hook: a page that leaves meanwhile is found gone
     * when it ends, and the image model isn't loaded for it. With a server it is sent as fornax-api's
     * {@code withUpsample}, which the server does as one call, its refusals (no upsampler, one not on its disk, a
     * caption too long) the stream's error, and {@code revisedPrompt} is the server's {@code revised_prompt}.
     *
     * <p>With a server the image is drawn there ({@link #imageOnServer}): by fornax-api's {@code ImageMaker}, or with
     * reference images its {@code ImageEditor}, on the model the server serves with that trait. A server's model that is
     * none of this computer's presets takes reference images as its traits there say, and its steps and guidance are its
     * own unless the request gives them.
     */
    private void image(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        SaveFolders.Folder out = saveTo(req, SaveFolders.Kind.IMAGE);   // before any work: a folder that can't be used refuses it
        boolean remote = placement.onServer();
        String id = Json.str(req, "model", "");
        var m = remote ? serverModels.known(id, Catalog.Kind.image) : studio.model(id, Catalog.Kind.image);
        var d = m.defaults();
        String prompt = Json.str(req, "prompt", "").trim();
        if (prompt.isEmpty()) throw new IllegalArgumentException("no prompt");
        // as fornax-server caps it: the prompt's encoding takes memory that grows with the square of its tokens
        Requests.imagePrompt(prompt);
        String textEncoder = textEncoder(req);
        boolean upsample = upsample(req);
        var served = remote ? placement.served() : null;
        List<BufferedImage> refs = refImages(req, m, refTakes(m, served));
        // without a size, an edit is the first reference's, as fornax image --ref has it
        BufferedImage first = refs.isEmpty() || req.containsKey("width") || req.containsKey("height") ? null : refs.get(0);
        int width = first != null ? refSide(first.getWidth()) : (int) Json.num(req, "width", Json.num(d, "width", 768));
        int height = first != null ? refSide(first.getHeight()) : (int) Json.num(req, "height", Json.num(d, "height", 768));
        long seed = Json.num(req, "seed", -1);
        if (seed < 0) seed = (long) (Math.random() * Integer.MAX_VALUE);
        if (width % 16 != 0 || height % 16 != 0 || width < 256 || height < 256 || width > 2048 || height > 2048) {
            throw new IllegalArgumentException("width and height are multiples of 16, from 256 to 2048");
        }
        if (remote) {
            // the server's own steps and guidance where neither the request nor a preset says: not Studio's guesses
            Integer steps = req.containsKey("steps") || d.containsKey("steps")
                    ? (int) Json.num(req, "steps", Json.num(d, "steps", 20)) : null;
            Double cfg = req.containsKey("cfg") || d.containsKey("cfg") ? Json.dbl(req, "cfg", Json.dbl(d, "cfg", 4.0)) : null;
            // checked as the server checks it (steps, guidance), a 400 here rather than an error once the stream has begun
            var request = Requests.image(new ImageRequest(prompt, width, height, 1, steps, cfg, seed).withTextEncoder(textEncoder)
                    .withUpsample(upsample));
            imageOnServer(ex, m, place(m, served, refs.isEmpty() ? Capability.IMAGE : Capability.IMAGE_EDIT), request, refs, out);
            return;
        }
        int steps = (int) Json.num(req, "steps", Json.num(d, "steps", 20));
        double cfg = Json.dbl(req, "cfg", Json.dbl(d, "cfg", 4.0));
        var request = new DiffusionModel.Request(prompt, width, height, steps, cfg, seed).withRefImages(refs);
        // found and checked before the stream starts: its refusals are the request's 400 or 404, and nothing has loaded
        Catalog.Model drawn = m;
        if (textEncoder != null) {
            placement.requireLocal(m);   // with this computer's models off, that is the refusal, not the encoder's
            drawn = studio.withTextEncoder(m, cachedTextEncoder(textEncoder));
        }
        // found before the stream starts too: a model without one is the request's 400, one not on disk its 404
        Map<String, Path> upsampler = null;
        if (upsample) {
            placement.requireLocal(m);
            upsampler = upsamplerFiles(m);
        }

        try (var sse = new Sse(ex)) {
            String caption = null;
            try {
                if (upsampler != null) {
                    caption = upsampled(sse, m, upsampler, prompt, refs);
                    request = request.withPrompt(caption);
                }
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
                return;
            }
            if (!sse.open()) return;   // the page left while the prompt was upsampled: the image model isn't loaded for it
            try (var lease = leaseSaying(sse, drawn, Engines.Painter.class)) {
                long t0 = System.nanoTime();
                var img = lease.model().paint(request, (s, n, secs) -> sse.stream("progress", Json.obj("step", s, "steps", n, "secondsPerStep", secs)));
                double seconds = (System.nanoTime() - t0) / 1e9;
                String name = "image-" + stamp() + ".png";
                // into the file made, not ImageIO.write(File), which deletes it and makes it again with the umask
                Path file = saved(out, name, f -> { try (var o = Files.newOutputStream(f)) { ImageIO.write(img, "png", o); } });
                sse.send("done", Json.obj("url", "/api/outputs/" + name, "file", file.toString(),
                        "width", width, "height", height, "steps", steps, "cfg", cfg, "seed", seed, "seconds", seconds,
                        "secondsPerStep", seconds / Math.max(1, steps), "refImages", refs.size(), "stub", studio.stubbed(Catalog.Kind.image),
                        "ranOn", Placement.THIS_COMPUTER, "textEncoder", textEncoder, "revisedPrompt", caption));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * The image drawn on the server ({@code /v1/images/generations}, or with reference images {@code /v1/images/edits},
     * each sent as a PNG), written to the outputs as one drawn here is. What a server run gives differently: no
     * {@code progress} (the server's progress is streamed, but not passed on here) and no load status (its model loads
     * inside the call), so {@code seconds} counts its load and any wait for its turn there, and {@code secondsPerStep}
     * with it; {@code steps} and {@code cfg} are null where the server chose them; {@code stub} is false. A page that
     * leaves hangs up, which stops a server that streams images at its next step (an older one draws on to the end, as
     * fornax-api says).
     */
    private void imageOnServer(HttpExchange ex, Catalog.Model m, Placement.Where where, ImageRequest request, List<BufferedImage> refs,
                               SaveFolders.Folder out) throws IOException {
        List<Image> pngs = new ArrayList<>();
        for (BufferedImage r : refs) pngs.add(RemoteChat.png(r));
        try (var sse = new Sse(ex)) {
            try {
                sse.send("status", Json.obj("state", "generating", "ranOn", where.ranOn()));
                long t0 = System.nanoTime();
                Image img = onServer(sse, () -> pngs.isEmpty()
                        ? placement.remote(where, ImageMaker.class).generateAsync(request)
                        : placement.remote(where, ImageEditor.class).editAsync(new ImageEditRequest(request.prompt(), pngs,
                                request.width(), request.height(), 1, request.steps(), request.cfgScale(), request.seed(),
                                request.textEncoder(), request.upsample())))
                        .getFirst();
                double seconds = (System.nanoTime() - t0) / 1e9;
                String name = "image-" + stamp() + ".png";
                Path file = saved(out, name, f -> Files.write(f, img.png()));
                Integer steps = request.steps();
                sse.send("done", Json.obj("url", "/api/outputs/" + name, "file", file.toString(),
                        "width", img.width(), "height", img.height(), "steps", steps, "cfg", request.cfgScale(),
                        "seed", request.seed(), "seconds", seconds,
                        "secondsPerStep", steps == null ? null : seconds / Math.max(1, steps),
                        "refImages", refs.size(), "stub", false, "ranOn", where.ranOn(), "textEncoder", request.textEncoder(),
                        "revisedPrompt", img.revisedPrompt()));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * The text encoder an image request names ({@code textEncoder}), checked as fornax-api checks a server's
     * {@code text_encoder} ({@link Requests#textEncoder}: not blank, not too long, no control character), in words that
     * name the field as this request has it; null where it names none.
     */
    static String textEncoder(Map<String, Object> req) {
        Object named = req.get("textEncoder");
        if (named == null) return null;
        if (!(named instanceof String s))
            throw new IllegalArgumentException("textEncoder is a string: an org/name:TAG reference or a chat model's alias");
        try { return Requests.textEncoder(s); }
        catch (IllegalArgumentException e) {
            String said = e.getMessage();
            throw new IllegalArgumentException(said.startsWith("text_encoder") ? "textEncoder" + said.substring("text_encoder".length()) : said);
        }
    }

    /**
     * Whether an image request asks for its prompt to be upsampled ({@code upsample}): a JSON boolean, false where it
     * is left out.
     */
    static boolean upsample(Map<String, Object> req) {
        Object asked = req.get("upsample");
        if (asked == null) return false;
        if (!(asked instanceof Boolean b)) throw new IllegalArgumentException("upsample is a boolean: true or false");
        return b;
    }

    /**
     * The prompt upsampler's files for a request to draw here with {@code m} ({@link PromptUpsampler#files}, by the
     * set the server finds it by), from this computer's disk alone: never downloaded for a request, as it is larger
     * than the image model. A model whose set has none is a 400 naming the sets that have one; one whose upsampler
     * isn't all on disk a 404 (code model_not_found, field upsample) saying how to pull it.
     *
     * @throws NotFound for one not (all) on disk
     */
    private Map<String, Path> upsamplerFiles(Catalog.Model m) {
        ModelSet set = Catalog.set(m);
        try { return PromptUpsampler.files(set != null ? set.id() : m.id(), pulls.hub()); }
        catch (org.fornax4j.api.UnknownModelException e) {
            throw new NotFound(e.getMessage() + ", or draw without upsample", "upsample");
        }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("upsample: " + e.getMessage(), e); }
    }

    /**
     * The upsampler's caption for the prompt and references, as the image is to be drawn from it
     * ({@link PromptUpsampler#drawable}): a status {@code upsampling} first, then the studio's turn to upsample
     * waited for, as one request upsamples at a time ({@link Studio#upsampling}), then the model loaded by the
     * studio's loader ({@link Studio#upsamplers}), asked, and freed before the image model is leased, with its memory
     * held from the pool's budget meanwhile: idle models unloaded to make room, as for a load, or refused, not waited
     * for, when there is none (another request's model drawing can't be unloaded). A page that leaves while the turn
     * is waited for gives it up; once the upsampler is asked it can't be stopped (its engine has no stop hook), so a
     * page that leaves then is found gone after it answers, and the image model isn't loaded for it. A page that closes
     * its connection is seen gone within about a tenth of a second on Linux and macOS ({@link Sse#open}). The caption
     * is the model's, as it gave it.
     *
     * @throws IllegalStateException for a caption the model left empty or one too long to draw, which is the
     *                               stream's error: the model's answer, not the request, was at fault
     */
    private String upsampled(Sse sse, Catalog.Model m, Map<String, Path> files, String prompt, List<BufferedImage> refs) {
        PromptUpsampler.Loader loader = studio.upsamplers();
        long bytes = PromptUpsampler.bytes(files, loader);
        sse.send("status", Json.obj("state", "upsampling", "model", m.id(), "sizeBytes", bytes, "ranOn", Placement.THIS_COMPUTER));
        // held before the image model's lease, against ModelPool.hold's order: the upsampler runs and is freed first
        try (var held = studio.upsampling(m.id() + " upsampling its prompt", bytes, sse::open)) {
            // the hold counts against the floor until the upsampler has loaded, its memory taken then (#1428)
            return PromptUpsampler.drawable(PromptUpsampler.upsample(files, prompt, refs, loader.allocating(held)));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * The text encoder a request to draw here names, in this computer's cache or model folders already
     * ({@link ImageGeneration#cachedTextEncoder}, by the rule a server takes {@code text_encoder} by): a name that is
     * no reference or alias (a path) is a 400 whether or not a file is there; one not on disk a 404, as nothing is
     * downloaded for it; a catalogue model of another kind a 400.
     *
     * @throws NotFound for one that isn't on disk
     */
    private Path cachedTextEncoder(String name) {
        if (!TextEncoders.namesCachedModel(name))
            throw new IllegalArgumentException("textEncoder names a model in this computer's cache, by org/name:TAG or a "
                    + "chat model's alias, not a path: " + name);
        try { return ImageGeneration.cachedTextEncoder(name, pulls.hub()); }
        catch (org.fornax4j.api.UnknownModelException e) { throw new NotFound(e.getMessage(), "textEncoder"); }
    }

    /**
     * A model a request names in a field other than its {@code model} that isn't on this computer, and that isn't
     * fetched for it (a text encoder): a 404 with the code a server gives it ({@code model_not_found}), and the field.
     */
    static final class NotFound extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String field;

        NotFound(String message, String field) {
            super(message);
            this.field = field;
        }
    }

    /**
     * What an image model takes of reference images: "required", "optional" or "" (none), as its preset says; for a
     * server's model that is none of this computer's presets, as its traits there say ({@code image_edit} alone,
     * both, or {@code image} alone). Null where that can't be told (a model the server doesn't list, which
     * {@link #place} then refuses), so that the request isn't refused for it first.
     */
    static String refTakes(Catalog.Model m, List<ModelInfo> served) {
        if (served == null || m.defaults().containsKey("refImages")) return Json.str(m.defaults(), "refImages", "");
        String name = Placement.serverName(m, served, Set.of());
        if (name == null) return null;
        Set<Capability> traits = served.stream().filter(s -> s.id().equals(name)).findFirst()
                .map(ModelInfo::capabilities).orElse(Set.of());
        if (!traits.contains(Capability.IMAGE_EDIT)) return "";
        return traits.contains(Capability.IMAGE) ? "optional" : "required";
    }

    /**
     * The most reference images an image request may send to a model whose preset doesn't say ("maxRefImages"): a
     * server's model with no preset here, which the server then holds to its own limit.
     */
    static final int MAX_REF_IMAGES = 4;
    /** A reference image's longest side as the engine gets it: a larger one is scaled down, keeping its shape. */
    static final int REF_IMAGE_MAX_SIDE = 2048;

    /** A side of an image sized from a reference: rounded down to a multiple of 16, from 256 to 2048. */
    static int refSide(int side) { return Math.clamp(side / 16 * 16, 256, 2048); }

    /**
     * An image request's reference images ({@code image}), checked against what the model takes ({@code takes}, as
     * {@link #refTakes} says; null to leave that unchecked), before any is decoded. An empty string is none, alone or in
     * a list.
     */
    private static List<BufferedImage> refImages(Map<String, Object> req, Catalog.Model m, String takes) throws IOException {
        Object sent = req.get("image");   // "" is none, as the video request's first frame
        if (sent != null && !(sent instanceof String) && !(sent instanceof List))
            throw new IllegalArgumentException("image is a data: URL or a list of them");
        List<Object> given = (sent instanceof String one ? List.<Object>of(one) : Json.list(req, "image")).stream()
                .filter(o -> !(o instanceof String s && s.isBlank())).toList();
        if (given.isEmpty() && "required".equals(takes))
            throw new IllegalArgumentException(m.name() + " edits an image: add a reference image");
        if (!given.isEmpty() && "".equals(takes)) throw new IllegalArgumentException(m.name() + " takes no reference image");
        // the set's own limit, as fornax server's /v1/images/edits refuses more (ImageGeneration.checkRefImages)
        int most = (int) Json.num(m.defaults(), "maxRefImages", MAX_REF_IMAGES);
        if (given.size() > most)
            throw new IllegalArgumentException(m.name() + " takes at most " + most + " reference image"
                    + (most == 1 ? "" : "s") + ", not " + given.size());
        List<BufferedImage> refs = new ArrayList<>();
        for (Object data : given) {
            BufferedImage img = data instanceof String s ? image(s) : null;
            if (img == null) throw new IllegalArgumentException("a reference image is empty or not a data: URL");
            refs.add(fit(img, REF_IMAGE_MAX_SIDE));
        }
        return refs;
    }

    /**
     * What a song request sent as it is may set: what the music is and how it is sampled. Not what the engine runs or
     * how much of it (its models, adapters and batch sizes above 1), which are the server's to choose. An engine's own
     * request, which Studio shows for copying, sets nothing else.
     */
    static final Set<String> ACE_FIELDS = Set.of("caption", "lyrics", "bpm", "duration", "keyscale", "timesignature", "vocal_language",
            "seed", "lm_seed", "inference_steps", "guidance_scale", "shift", "solver", "stork_substeps", "lm_mode", "lm_cfg_scale",
            "lm_negative_prompt", "lm_temperature", "lm_top_k", "lm_top_p", "task_type", "track", "audio_codes", "audio_cover_strength",
            "cover_noise_strength", "repainting_start", "repainting_end", "custom_timesteps", "use_cot_caption", "dcw_mode", "dcw_scaler",
            "dcw_high_scaler", "latent_rescale", "latent_shift", "peak_clip", "mp3_bitrate", "output_format");
    /** {@link #ACE_FIELDS}, for YuE2. */
    static final Set<String> YUE2_FIELDS = Set.of("style", "lyrics", "duration", "seed", "lm_seed", "steps", "cfg_scale", "cot", "abc",
            "semantic_tokens", "source_tokens", "source_start", "source_end", "abc_sampling", "semantic_sampling", "peak_clip", "mp3_bitrate", "output_format");

    /** A field not for a request to set, at the value an engine's own request has for it when nobody did. */
    private static boolean setsNothing(String field, Object value) {
        return switch (field) {
            case "adapter", "synth_model", "lm_model", "vae" -> "".equals(value);
            case "adapters" -> List.of().equals(value);
            case "adapter_scale", "lm_batch_size", "synth_batch_size" -> value instanceof Number n && n.doubleValue() == 1;
            default -> false;
        };
    }

    /**
     * {"model", "caption", "lyrics", "duration", "bpm", "keyscale", "seed", "steps", "cfg", "shift", "language"}, made into
     * the engine's own request (as fornax-examples' requests are), or {"request": {...}} to send one as it is. For YuE2 the
     * caption is its style (genre, voice, instruments, and the tempo and key in words), and only the lyrics, duration,
     * seed and steps go with it. done's "ranOn" says where it ran ("this computer" or the server's URL): with a server
     * it is made there ({@link #songOnServer}).
     */
    @SuppressWarnings("unchecked")   // see ACE_FIELDS
    private void song(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        SaveFolders.Folder out = saveTo(req, SaveFolders.Kind.SONG);   // before any work: a folder that can't be used refuses it
        if (placement.onServer()) {
            songOnServer(ex, req, out);
            return;
        }
        var m = studio.model(Json.str(req, "model", ""), Catalog.Kind.song);
        var d = m.defaults();
        boolean yue2 = m.engine().equals("yue2.cpp");
        Map<String, Object> ace;
        if (req.get("request") instanceof Map<?, ?> given) {
            ace = (Map<String, Object>) given;
            Set<String> fields = yue2 ? YUE2_FIELDS : ACE_FIELDS;
            for (String f : ace.keySet())
                if (!fields.contains(f) && !setsNothing(f, ace.get(f))) throw new IllegalArgumentException("the request can't set " + f + "; it can set: " + String.join(", ", new TreeSet<>(fields)));
        } else if (yue2) {
            String style = Json.str(req, "caption", "").trim();
            if (style.isEmpty()) throw new IllegalArgumentException("no style: describe the music");
            long seed = Json.num(req, "seed", -1);
            if (seed < 0) seed = (long) (Math.random() * Integer.MAX_VALUE);
            // yue2-rusty.json's fields; YuE2's own defaults for the rest (full chain of thought, 32 steps).
            ace = Json.obj("style", style, "lyrics", Json.str(req, "lyrics", ""),
                    "duration", Json.num(req, "duration", Json.num(d, "duration", 60)),
                    "seed", seed, "lm_seed", seed, "output_format", "wav16");
            if (req.get("steps") != null) ace.put("steps", Json.num(req, "steps", 32));
        } else {
            String caption = Json.str(req, "caption", "").trim();
            if (caption.isEmpty()) throw new IllegalArgumentException("no caption: describe the music");
            long seed = Json.num(req, "seed", -1);
            if (seed < 0) seed = (long) (Math.random() * Integer.MAX_VALUE);
            ace = Json.obj("caption", caption, "lyrics", Json.str(req, "lyrics", ""),
                    "bpm", Json.num(req, "bpm", Json.num(d, "bpm", 96)),
                    "duration", Json.num(req, "duration", Json.num(d, "duration", 60)),
                    "keyscale", Json.str(req, "keyscale", Json.str(d, "keyscale", "C major")),
                    "timesignature", "4", "vocal_language", Json.str(req, "language", "en"),
                    "seed", seed, "lm_seed", seed,
                    "inference_steps", Json.num(req, "steps", Json.num(d, "steps", 8)),
                    "guidance_scale", Json.dbl(req, "cfg", Json.dbl(d, "cfg", 1.0)),
                    "shift", Json.dbl(req, "shift", Json.dbl(d, "shift", 3.0)),
                    "output_format", "wav16");
        }
        if (Json.dbl(ace, "duration", 0) > 600) throw new IllegalArgumentException("at most 600 seconds");
        // The engine's one check of what it will read (YuE2's or ACE-Step's), on the request sent: a 400 here, not an
        // error once the stream has begun. The duration check above only names the field.
        String requestJson = yue2 ? Yue2Model.checked(Json.write(ace)) : AceStepModel.checked(Json.write(ace));

        try (var sse = new Sse(ex)) {
            try (var lease = leaseSaying(sse, m, Engines.Singer.class)) {
                sse.send("status", Json.obj("state", "generating"));
                long t0 = System.nanoTime();
                var r = lease.model().sing(requestJson);
                double seconds = (System.nanoTime() - t0) / 1e9;
                String name = "song-" + stamp();
                Path file = saved(out, name + ".wav", f -> r.audio().writeWav(f.toFile()));
                if (r.resolvedRequestJson() != null) saved(out, name + ".json", f -> Files.writeString(f, r.resolvedRequestJson()));
                if (r.score() != null) saved(out, name + ".abc", f -> Files.writeString(f, r.score()));
                sse.send("done", Json.obj("url", "/api/outputs/" + name + ".wav", "file", file.toString(),
                        "seconds", seconds, "audioSeconds", r.audio().seconds(), "realtime", r.audio().seconds() / Math.max(1e-9, seconds),
                        "request", Json.raw(r.resolvedRequestJson() != null ? r.resolvedRequestJson() : requestJson),
                        "score", r.score(), "license", m.license(), "stub", studio.stubbed(Catalog.Kind.song),
                        "ranOn", Placement.THIS_COMPUTER));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * A song made on the server ({@code /v1/audio/songs}, through fornax-api's {@code SongMaker}), on the model it serves
     * for songs, written to the outputs as one made here is. The server takes a song's style, lyrics, length, seed and
     * steps alone: the caption is the style (YuE2's too), "duration" the length in whole seconds, "steps" the request's
     * or the preset's (else the set's own), and the seed the request's or one picked here. What the page sends that a
     * server can't take (an ACE-Step bpm, key, cfg, shift or language) isn't sent, and the set's own are used; an
     * engine's own request ({"request": {...}}) is refused, as the server takes none. What a server run gives
     * differently: no load status, and {@code seconds} counts the server's load and any wait for its turn there;
     * {@code request} and {@code score} are null (the server says neither the engine's resolved request nor YuE2's
     * score); {@code seed} is the one the server made it with; {@code stub} is false. A page that leaves hangs up, but
     * the server goes on with the song, as fornax-api says.
     */
    private void songOnServer(HttpExchange ex, Map<String, Object> req, SaveFolders.Folder out) throws IOException {
        var m = serverModels.known(Json.str(req, "model", ""), Catalog.Kind.song);
        var d = m.defaults();
        if (req.get("request") != null)
            throw new IllegalArgumentException("a server makes a song from its caption, lyrics, duration, seed and steps,"
                    + " not from an engine's own request");
        String style = Json.str(req, "caption", "").trim();
        if (style.isEmpty()) throw new IllegalArgumentException("no caption: describe the music");
        long seed = Json.num(req, "seed", -1);
        if (seed < 0) seed = (long) (Math.random() * Integer.MAX_VALUE);
        long duration = Json.num(req, "duration", Json.num(d, "duration", 60));
        if (duration > 600) throw new IllegalArgumentException("at most 600 seconds");
        var song = new SongRequest(style, Json.str(req, "lyrics", ""), (int) Math.max(0, duration), seed,
                req.containsKey("steps") || d.containsKey("steps") ? (int) Json.num(req, "steps", Json.num(d, "steps", 8)) : null);
        var request = Requests.song(song);   // as the server checks it: a 400 here, not an error once the stream has begun
        var where = place(m, Capability.SONG);

        try (var sse = new Sse(ex)) {
            try {
                sse.send("status", Json.obj("state", "generating", "ranOn", where.ranOn()));
                long t0 = System.nanoTime();
                Song made = onServer(sse, () -> placement.remote(where, SongMaker.class).songAsync(request));
                double seconds = (System.nanoTime() - t0) / 1e9;
                String name = "song-" + stamp() + ".wav";
                Path file = saved(out, name, f -> Files.write(f, made.track().wav()));
                double audioSeconds = made.track().seconds();
                sse.send("done", Json.obj("url", "/api/outputs/" + name, "file", file.toString(),
                        "seconds", seconds, "audioSeconds", audioSeconds, "realtime", audioSeconds / Math.max(1e-9, seconds),
                        "request", null, "score", null, "license", m.license(), "stub", false, "seed", made.seed(),
                        "ranOn", where.ranOn()));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * {"model", "prompt", "image" (the first frame: a data: URL or base64 of a PNG or JPEG, of any size: it is cropped about
     * its centre to the clip's shape. Not one with a side under 64, or over 2.4 times the other), "endImage" (the end
     * frame, the clip's last, taken as the first is; the same picture for both makes a loop), "width", "height",
     * "frames", "fps", "steps", "cfg", "seed", "audio" (true), "twoStage" (the model's own), "strength"}: the preset's defaults for those left
     * out. The recipe is fornax-sd's ({@link VideoGeneration}), as fornax-api's {@code VideoMaker} renders it: two-stage
     * drafts at width x height with manual sigmas, upscales the latent x2 with the learned upscaler and refines, so the
     * clip is twice the size; otherwise one pass at width x height in steps. Without audio, the model is loaded without
     * its audio VAE ({@link Studio#silent}).
     *
     * <p>With a server the clip is made there ({@link #videoOnServer}), as a job, its progress told in the same events.
     */
    private void video(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        SaveFolders.Folder out = saveTo(req, SaveFolders.Kind.VIDEO);   // before any work: a folder that can't be used refuses it
        if (placement.onServer()) {
            videoOnServer(ex, req, out);
            return;
        }
        // the outputs keep a clip's frames when there is no ffmpeg to make its mp4; a place doesn't, so it would be lost
        if (!out.studioMade() && ffmpeg == null)
            throw new SaveFolders.Refused(SaveFolders.Refused.NEEDS_FFMPEG, out.place(), "Saving a video to " + out.path()
                    + " needs ffmpeg, which writes its mp4, and none was found: install ffmpeg (on the PATH, or set "
                    + "FORNAX_STUDIO_FFMPEG), or save it to Studio's outputs.");
        var m = studio.model(Json.str(req, "model", ""), Catalog.Kind.video);
        var d = m.defaults();
        String prompt = Json.str(req, "prompt", "").trim();
        if (prompt.isEmpty()) throw new IllegalArgumentException("no prompt");
        int width = (int) Json.num(req, "width", Json.num(d, "width", 672)), height = (int) Json.num(req, "height", Json.num(d, "height", 448));
        int frames = (int) Json.num(req, "frames", Json.num(d, "frames", 49)), fps = (int) Json.num(req, "fps", Json.num(d, "fps", 24));
        int steps = (int) Json.num(req, "steps", Json.num(d, "steps", 8));
        double cfg = Json.dbl(req, "cfg", Json.dbl(d, "cfg", 1.0));
        boolean canTwoStage = Json.bool(d, "twoStage", true);
        boolean twoStage = Json.bool(req, "twoStage", canTwoStage), audio = Json.bool(req, "audio", true);
        VideoGeneration.check(m.name(), canTwoStage, Json.bool(d, "cfgFixed", false), twoStage, cfg);
        long seed = Json.num(req, "seed", -1);
        if (seed < 0) seed = (long) (Math.random() * Integer.MAX_VALUE);
        Requests.videoSize(width, height);
        Requests.videoFrames(frames);
        Requests.videoFps(fps);
        BufferedImage first = image(Json.str(req, "image", "")), end = image(Json.str(req, "endImage", ""));
        // both shapes before any work: a bad end frame must not follow a first frame's trip through ffmpeg
        if (first != null) Requests.keyframeSize(Requests.FIRST_FRAME, first.getWidth(), first.getHeight());
        if (end != null) Requests.keyframeSize(Requests.END_FRAME, end.getWidth(), end.getHeight());

        var request = VideoGeneration.request(prompt, width, height, frames, fps, steps, cfg, seed, twoStage,
                Json.dbl(req, "strength", Json.dbl(d, "strength", 0.7)), twoStage ? m.path("upscaler") : null);
        if (first != null) request = request.withInitImage(keyframe(Requests.FIRST_FRAME, first, width, height, twoStage));
        if (end != null) request = request.withEndImage(keyframe(Requests.END_FRAME, end, width, height, twoStage));
        var model = audio ? m : studio.silent(m);

        try (var sse = new Sse(ex)) {
            try (var lease = leaseSaying(sse, model, Engines.Filmmaker.class)) {
                sse.send("status", Json.obj("state", "generating"));
                long t0 = System.nanoTime();
                // The draft's steps, then the refine's: each stage counts from 1 again.
                var stages = new VideoGeneration.Stages(request);
                var video = lease.model().film(request, (s, n, secs) -> {
                    int stage = stages.stage(s);
                    sse.stream("progress", Json.obj("step", s, "steps", n, "secondsPerStep", secs, "stage", stage,
                            "stages", twoStage ? 2 : 1));
                });
                double seconds = (System.nanoTime() - t0) / 1e9;
                if (video.frames().isEmpty()) throw new IllegalStateException("the model made no frames");
                sse.send("status", Json.obj("state", "encoding"));
                String name = "video-" + stamp() + ".mp4";
                Path file;
                try {
                    // in a place, made apart (Mp4.encode): Mp4.write's frames and sound would sit in the person's
                    // folder while it runs, and stay there should ffmpeg fail
                    file = saved(out, name, f -> {
                        if (out.studioMade()) Mp4.write(video, f, ffmpeg);
                        else Files.write(f, Mp4.encode(video, ffmpeg, true));   // ffmpeg checked before any work
                    });
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                var f0 = video.frames().get(0);
                sse.send("done", Json.obj("url", "/api/outputs/" + name, "file", file.toString(),
                        "width", f0.getWidth(), "height", f0.getHeight(), "frames", video.frames().size(), "fps", video.fps(),
                        "videoSeconds", video.seconds(), "audio", video.audio() != null, "steps", steps, "cfg", cfg, "seed", seed,
                        "twoStage", twoStage, "seconds", seconds, "stub", studio.stubbed(Catalog.Kind.video)));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * The clip made on the server (fornax4j#1206), as a job there ({@code POST /v1/videos}, through fornax-api's
     * {@code VideoMaker}), polled until it is done, its mp4 then fetched and written to the outputs as a clip made here
     * is. The request is the same, the model one the server serves ({@link ServerModels}: {@code video:ltx-2.5-distilled}
     * is the server's {@code ltx-2.5-distilled}), with what differs: the server makes each set's clip by its own recipe
     * (the distilled set's two-stage, dev's one pass), so a {@code twoStage} other than the model's own, or a
     * {@code strength} other than its default, is a 400 rather than ignored (a model with no preset here, such as a
     * fine-tune the server has and this computer hasn't, takes the request's {@code twoStage}, the server's check
     * refusing a wrong one); the steps are sent for one pass alone, and
     * with {@code cfg} only where the request or the preset gives them, else the server's own (each null in done). The
     * first and end frames go as PNGs, as they are: the server crops and scales them to the clip as this computer would.
     * Everything is checked as the server checks it before anything is sent, a 400 here rather than the stream's error.
     *
     * <p>The stream tells the job's progress as a clip made here does ({@link ServerVideo}), with a {@code queued}
     * status while it waits behind other clips there. done is a clip made here's, its size, frames, fps, length, sound
     * and seed the server's, {@code stub} false and {@code ranOn} the server's URL. A page that leaves deletes the job,
     * which stops the server's work. What the server refuses (a model not loaded where it loads models only when told,
     * a full line, ffmpeg missing there) or a server lost mid-job is the stream's error, naming the server, as an
     * image's is; nothing runs here instead.
     */
    private void videoOnServer(HttpExchange ex, Map<String, Object> req, SaveFolders.Folder out) throws IOException {
        var m = serverModels.known(Json.str(req, "model", ""), Catalog.Kind.video);
        var d = m.defaults();
        String prompt = Json.str(req, "prompt", "").trim();
        if (prompt.isEmpty()) throw new IllegalArgumentException("no prompt");
        int width = (int) Json.num(req, "width", Json.num(d, "width", VideoRequest.WIDTH));
        int height = (int) Json.num(req, "height", Json.num(d, "height", VideoRequest.HEIGHT));
        int frames = (int) Json.num(req, "frames", Json.num(d, "frames", VideoRequest.FRAMES));
        int fps = (int) Json.num(req, "fps", Json.num(d, "fps", VideoRequest.FPS));
        boolean canTwoStage = Json.bool(d, "twoStage", true);
        boolean twoStage = Json.bool(req, "twoStage", canTwoStage), audio = Json.bool(req, "audio", true);
        // a model with no preset here (a fine-tune the server has and this computer hasn't) has a recipe only the server
        // knows: its own check then refuses a wrong one
        if (d.containsKey("twoStage") && twoStage != canTwoStage)
            throw new IllegalArgumentException("a server makes " + m.name() + "'s clips by its own recipe, "
                    + (canTwoStage ? "two-stage" : "one pass") + ": leave twoStage out");
        if (req.containsKey("strength") && Json.dbl(req, "strength", 0) != Json.dbl(d, "strength", Double.NaN))
            throw new IllegalArgumentException("a server makes a clip at its model's own strength: leave strength out");
        Integer steps = !twoStage && (req.containsKey("steps") || d.containsKey("steps"))
                ? (int) Json.num(req, "steps", Json.num(d, "steps", 20)) : null;
        Double cfg = req.containsKey("cfg") || d.containsKey("cfg") ? Json.dbl(req, "cfg", Json.dbl(d, "cfg", 1.0)) : null;
        if (cfg != null) VideoGeneration.check(m.name(), canTwoStage, Json.bool(d, "cfgFixed", false), twoStage, cfg);
        long seed = Json.num(req, "seed", -1);
        if (seed < 0) seed = (long) (Math.random() * Integer.MAX_VALUE);
        BufferedImage first = image(Json.str(req, "image", "")), end = image(Json.str(req, "endImage", ""));
        var request = new VideoRequest(prompt, width, height, frames, fps, steps, cfg, seed,
                first == null ? null : RemoteChat.png(first), audio, end == null ? null : RemoteChat.png(end));
        Requests.video(request);   // as the server checks it: a 400 here, not an error once the stream has begun
        List<ModelInfo> served = placement.served();
        var where = place(m, served, Capability.VIDEO);
        Long size = served.stream().filter(s -> s.id().equals(where.serverName()) && s.diskBytes() > 0)
                .map(ModelInfo::diskBytes).findFirst().orElse(null);

        try (var sse = new Sse(ex)) {
            try {
                var told = new ServerVideo(sse, m.id(), size, where.ranOn());
                long t0 = System.nanoTime();
                Video clip = onServer(sse, () -> placement.remote(where, VideoMaker.class).videoAsync(request, told));
                double seconds = (System.nanoTime() - t0) / 1e9;
                String name = "video-" + stamp() + ".mp4";
                Path file = saved(out, name, f -> Files.write(f, clip.mp4()));
                sse.send("done", Json.obj("url", "/api/outputs/" + name, "file", file.toString(),
                        "width", clip.width(), "height", clip.height(), "frames", clip.frames(), "fps", clip.fps(),
                        "videoSeconds", clip.seconds(), "audio", clip.audio(), "steps", steps, "cfg", cfg, "seed", clip.seed(),
                        "twoStage", twoStage, "seconds", seconds, "stub", false, "ranOn", where.ranOn()));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /** An image's longest side, past which it is scaled down before a vision model sees it (its tokens grow with its area). */
    static final int INSPECT_MAX_SIDE = 1280;
    // A PaddleOCR-VL task prompt, as its model card lists them: "OCR:", "Table Recognition:", ...
    private static final Pattern OCR_TASK = Pattern.compile("[A-Za-z ]{2,32}:");

    /**
     * {"model", "image" (a data: URL or base64 of a PNG or JPEG), "prompt", "schema" (a JSON Schema, optional),
     * "maxTokens", "temperature", "frequencyPenalty"}: the preset's defaults for those left out, and its "prompt" when none is given.
     * Each chat it starts, the reader's and the filler's, is asked with a frequency penalty worked out here
     * ({@link #frequencyPenalty(Map, Catalog.Model, boolean)}): the request's, 0 included; else, for free text, the
     * model's default (MedGemma's), which a schema's JSON never gets; else 0. A preset
     * whose "thinking" default is false (OCRia-1, Qwen3.5) is asked with its template's thinking off, as the filler too. The reply streams as tokens; with a schema it
     * is constrained to it, and done carries it parsed as "json". An OCR model (PaddleOCR-VL) reads the image with its task
     * prompt ("OCR:" unless the prompt is one); with a schema, another vision model then fills it from the text read, as
     * Fornax's Invoice example does (with no server, the first downloaded here; with one, the first it serves, a 409
     * {@code model_not_served} when it serves none), and the stream says so with a "structuring" status between the two (its "ranOn"
     * where the filler runs, "readRanOn" where the text was read). done's
     * "ranOn" says where the answer was made ("this computer" or the server's URL: {@link Placement}), and "readRanOn"
     * where the text was read, when a filler made the answer.
     */
    @SuppressWarnings("unchecked")
    private void inspect(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex);
        var m = models().known(Json.str(req, "model", ""), Catalog.Kind.vision);
        var d = m.defaults();
        BufferedImage picture = image(Json.str(req, "image", ""));
        if (picture == null) throw new IllegalArgumentException("no image");
        picture = fit(picture, INSPECT_MAX_SIDE);
        String prompt = Json.str(req, "prompt", "").trim();
        if (prompt.isEmpty()) prompt = Json.str(d, "prompt", "");
        boolean ocr = Json.bool(d, "ocr", false);
        Object rawSchema = req.get("schema");
        Map<String, Object> schema = rawSchema instanceof Map<?, ?> given ? (Map<String, Object>) given
                : rawSchema instanceof String text && !text.isBlank() ? Json.object(text) : null;
        if (schema == null && rawSchema != null && !(rawSchema instanceof String)) {
            throw new IllegalArgumentException("the schema is a JSON object");
        }
        if (prompt.isEmpty() && !ocr) throw new IllegalArgumentException("no prompt: say what to look for");
        long maxTokens = Json.num(req, "maxTokens", Json.num(d, "maxTokens", 1024));
        double temperature = Json.dbl(req, "temperature", Json.dbl(d, "temperature", 0));
        var served = placement.served();   // the server's models, asked once for the reader and the filler; null for none
        var where = place(m, served, Capability.CHAT, Capability.VISION);   // the request's own model first
        Catalog.Model filler = null;
        Placement.Where fillerWhere = null;
        if (ocr && schema != null) {
            var fillers = studio.catalog().models().stream()
                    // not OCRia-1 either: it transcribes pages rather than following an instruction
                    .filter(v -> v.kind() == Catalog.Kind.vision && !Json.bool(v.defaults(), "ocr", false)
                            && !v.id().equals(Catalog.visionId(LlamaModel.Weights.OCRIA_1)))
                    .toList();
            if (served == null) {   // with no server, one downloaded here
                filler = fillers.stream().filter(Catalog.Model::available).findFirst()
                        .orElseThrow(() -> new IllegalArgumentException(m.name() + " reads text but doesn't fill a JSON schema"
                                + " well; download Qwen3-VL 4B to fill it from what it reads"));
            } else {   // with one, one it serves, downloaded here or not (fornax4j#417)
                var placed = placement.firstServed(fillers, Set.of(Capability.CHAT), served);
                if (placed == null) throw new Placement.InvalidServer(placement.server()
                        + " serves no vision model to fill the schema with; nothing ran on this computer instead",
                        Placement.MODEL_NOT_SERVED);
                filler = placed.model();
                fillerWhere = placed.where();
            }
        }
        // What the model is asked: an OCR model its task, and the text it reads then goes to the filler with the prompt.
        String look = !ocr ? prompt : OCR_TASK.matcher(prompt).matches() ? prompt : "OCR:";
        var images = List.of(LlamaModel.Image.of(picture));
        var ask = Json.obj("messages", List.of(Json.obj("role", "user", "content", List.of(
                        Json.obj("type", "image", "index", 0L), Json.obj("type", "text", "text", look)))),
                "max_tokens", maxTokens, "temperature", temperature);
        if (schema != null && filler == null) ask.put("json_schema", schema);
        if (!Json.bool(d, "thinking", true)) ask.put("enable_thinking", false);
        // the page's own, 0 included; else the preset's (MedGemma's), for free text only: a count-based penalty on a
        // schema's JSON would shift the repeated digits and keys it forces. An OCR model's read is free text, the schema
        // being the filler's.
        ask.put("frequency_penalty", frequencyPenalty(req, m, ModelSet.ChatDefaults.constrained(ask)));
        int width = picture.getWidth(), height = picture.getHeight();
        if (filler != null && fillerWhere == null) fillerWhere = place(filler, served, Capability.CHAT);

        try (var sse = new Sse(ex)) {
            try {
                String read = null, ranOn, readRanOn = null;
                double readSeconds = 0;
                List<Reply> replies;   // the server's, to time the answer by; null for a model here
                long t0 = System.nanoTime();
                var first = new AtomicLong();
                java.util.function.Consumer<String> onToken = piece -> {
                    if (first.get() == 0) first.set(System.nanoTime());
                    sse.stream("token", Json.obj("text", piece));
                };
                Map<String, Object> reply;
                try (var run = run(sse, m, where, Engines.Seer.class)) {
                    sse.send("status", Json.obj("state", "generating", "ranOn", run.ranOn()));
                    t0 = System.nanoTime();
                    reply = Json.object(run.model().look(Json.write(ask), images, onToken));
                    replies = run.remote() == null ? null : run.remote().replies();
                    ranOn = run.ranOn();
                }
                if (filler != null) {
                    read = content(reply);
                    readSeconds = replies != null ? generating(replies) : (System.nanoTime() - t0) / 1e9;
                    readRanOn = ranOn;
                    String fill = prompt.isEmpty() || OCR_TASK.matcher(prompt).matches() ? "Fill in the fields from this text." : prompt;
                    var structure = Json.obj("messages", List.of(Json.obj("role", "user", "content",
                                    fill + "\n\nThe text, as read from the image:\n\n" + read)),
                            "json_schema", schema, "max_tokens", maxTokens, "temperature", temperature);
                    if (!Json.bool(filler.defaults(), "thinking", true)) structure.put("enable_thinking", false);
                    structure.put("frequency_penalty", frequencyPenalty(req, filler, ModelSet.ChatDefaults.constrained(structure)));
                    sse.send("status", Json.obj("state", "structuring", "model", filler.id(), "read", read,
                            "readSeconds", readSeconds, "ranOn", fillerWhere.ranOn(), "readRanOn", readRanOn));
                    try (var run = run(sse, filler, fillerWhere, Engines.Seer.class)) {
                        first.set(0);
                        t0 = System.nanoTime();
                        reply = Json.object(run.model().look(Json.write(structure), List.of(), onToken));
                        replies = run.remote() == null ? null : run.remote().replies();
                        ranOn = run.ranOn();
                    }
                }
                var usage = reply.get("usage") instanceof Map<?, ?> u ? (Map<String, Object>) u : Map.<String, Object>of();
                String text = content(reply);
                Object parsed = schema == null ? null : jsonOrNull(text);
                var more = Json.obj("text", text, "json", parsed, "finishReason", reply.get("finish_reason"),
                        "width", width, "height", height, "read", read, "readSeconds", read == null ? null : readSeconds,
                        "filledBy", filler == null ? null : filler.id(), "stub", studio.stubbed(Catalog.Kind.vision),
                        "ranOn", ranOn, "readRanOn", readRanOn);
                long promptTokens = Json.num(usage, "prompt_tokens", 0), made = Json.num(usage, "completion_tokens", 0);
                var finished = replies == null ? timing(t0, first.get(), promptTokens, made, more) : timing(replies, promptTokens, made, more);
                sse.send("done", finished);
                // the answer's speed is the model's that made it: the filler's, when one filled the schema from what was read
                used(filler == null ? m.id() : filler.id(), finished);
                if (filler != null) used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * A model's answer to a JSON schema, parsed, or null when it isn't JSON: cut off by maxTokens, or nested past
     * {@link Json#parse}'s limit.
     */
    static Object jsonOrNull(String text) {
        try { return Json.parse(text); } catch (IllegalArgumentException notJson) { return null; }
    }

    /** The sample rates a WAV to transcribe may have, as FornaxServer takes: telephone audio's to studio audio's. */
    static final int MIN_SAMPLE_RATE = 8000, MAX_SAMPLE_RATE = 384_000;

    /**
     * The largest transcribe request, refused with a 413: 128 MB, 96 MB of WAV once out of base64, which is about 50
     * minutes of 16 kHz mono 16-bit (what the models hear) or 8 of 48 kHz stereo. It is held whole, then as floats.
     */
    static final long MAX_TRANSCRIBE_BYTES = 128L << 20;
    /** {@link #MAX_TRANSCRIBE_BYTES}; a test lowers it. */
    long maxTranscribeBytes = MAX_TRANSCRIBE_BYTES;

    /**
     * {"model", "audio" (a data: URL or base64 of a WAV, at any rate, mono or stereo), "language" (the one spoken, for
     * Whisper, or for a model with a "languages" default, LFM3-Audio, one of those by code or name; default, or "auto",
     * detected), "words" (true: each word's start and end, for Whisper)}. A model whose "words" default is false
     * (Qwen3-ASR, LFM3-Audio) gives text alone, and a request for words is refused before it loads, as is a language for
     * one that detects it itself (Qwen3-ASR) and one LFM3-Audio doesn't know, here or with a server (whose route takes
     * LFM3-Audio's since fornax4j#608). It hears long audio
     * in pieces cut at pauses ({@link SpeechRecognition}), and audio too short to hear anything in is the empty text,
     * without loading it. Streams status, progress ({"percent"}), then done: "text", "language" (null from Qwen3-ASR; from LFM3-Audio the name of the one asked for, null when it detects it or runs on a server),
     * "words" (null unless asked for: [{"start", "end", "text", "probability"}], in seconds), "seconds" (transcribing,
     * not loading), "audioSeconds", "realtime" (audio seconds per second taken; null when nothing was transcribed),
     * "cutShort" (true when a piece Qwen3-ASR heard may be cut short; always false from Whisper) and "stub". A page
     * that leaves stops it at its next progress (Whisper's, or Qwen3-ASR's next token). A request over
     * {@link #MAX_TRANSCRIBE_BYTES} is a 413. done's "ranOn" says where it ran ("this computer" or the server's URL).
     * Whisper here holds its copies of the audio against the budget while it runs, as a server's does (#670): with no
     * room for them, once its model is leased, the error event says what is held.
     *
     * <p>With a server it is transcribed there ({@code /v1/audio/transcriptions}, through fornax-api's
     * {@code Transcriber}), on the model it serves for transcription, the audio sent mixed down to mono at its own rate.
     * What a server run gives differently: no {@code progress} and no load status, so {@code seconds} counts the server's
     * load and any wait for its turn there; {@code words}, when asked for, are the server's ({@code verbose_json}'s
     * words), with a null {@code probability} as it gives none, and null where it timed none (Qwen3-ASR);
     * {@code cutShort} is null, as the server doesn't say; {@code stub} is false. A page that leaves hangs up, but the
     * server goes on to the end.
     */
    @SuppressWarnings("try")   // the hold is kept for the block, not used in it
    private void transcribe(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex, maxTranscribeBytes);
        boolean remote = placement.onServer();
        String id = Json.str(req, "model", "");
        var m = remote ? serverModels.known(id, Catalog.Kind.transcription) : studio.model(id, Catalog.Kind.transcription);
        boolean timed = Json.bool(m.defaults(), "words", true), words = Json.bool(req, "words", false);
        String language = Json.str(req, "language", "").strip();
        if (language.isEmpty() || language.equalsIgnoreCase("auto")) language = null;
        if (words && !timed)
            throw new IllegalArgumentException(m.name() + " gives text only, with no word times: choose a Whisper model for them");
        if (language != null && !timed) {   // LFM3-Audio's prompt names one; Qwen3-ASR's detects it
            // by the preset's id: a server's model of a preset has it, whatever the server calls it
            var recogniser = SpeechRecognition.Recogniser.of(ModelCatalog.byName(m.id()).orElse(null));
            if (!recogniser.takesLanguage())
                throw new IllegalArgumentException(m.name() + " detects the language itself: a language is for Whisper or LFM3-Audio");
            try {
                language = recogniser.spoken(language);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(m.name() + " doesn't know the language " + language + ": it knows "
                        + String.join(", ", recogniser.languages().values()), e);
            }
        }
        Audio audio = audio(Json.str(req, "audio", ""));
        req.remove("audio");   // not held while it is transcribed
        if (audio == null) throw new IllegalArgumentException("no audio");
        String spoken = language;
        if (remote) {
            boolean silent = !timed && SpeechRecognition.tooShort(audio);
            transcribeOnServer(ex, m, place(m, Capability.TRANSCRIPTION), audio, spoken, words, silent);
            return;
        }

        try (var sse = new Sse(ex)) {
            try {
                Engines.Heard heard;
                double seconds;
                if (!timed && SpeechRecognition.tooShort(audio)) {
                    heard = new Engines.Heard("", null, null, false);
                    seconds = 0;
                } else {
                    try (var lease = leaseSaying(sse, m, Engines.Scribe.class);
                         var held = studio.hold(m.id() + " " + Transcripts.transcribing(audio),
                                 lease.model().workingBytes(audio))) {
                        sse.send("status", Json.obj("state", "generating"));
                        long t0 = System.nanoTime();
                        heard = lease.model().transcribe(audio, spoken, percent -> sse.stream("progress", Json.obj("percent", (long) percent)));
                        seconds = (System.nanoTime() - t0) / 1e9;
                    }
                }
                List<Object> timings = null;
                if (words && heard.words() != null) {
                    timings = new ArrayList<>();
                    for (var w : heard.words())
                        timings.add(Json.obj("start", w.start(), "end", w.end(), "text", w.text().strip(), "probability", (double) w.probability()));
                }
                sse.send("done", Json.obj("text", heard.text(), "language", heard.language(), "words", timings, "seconds", seconds,
                        "audioSeconds", audio.seconds(), "realtime", seconds > 0 ? audio.seconds() / seconds : null,
                        "cutShort", heard.cutShort(), "stub", studio.stubbed(Catalog.Kind.transcription),
                        "ranOn", Placement.THIS_COMPUTER));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * {@link #transcribe} on the server ({@code where}): {@code silent} audio, too short to hear anything in, is the
     * empty text without asking it, as here. {@code words} asks for the times of the words it heard.
     */
    private void transcribeOnServer(HttpExchange ex, Catalog.Model m, Placement.Where where, Audio audio, String language, boolean words,
            boolean silent)
            throws IOException {
        float[] mono = audio.mono();
        Requests.audio(mono, audio.sampleRate());   // as the server checks it: a 400 here, not an error in the stream
        try (var sse = new Sse(ex)) {
            try {
                Transcription heard = null;
                double seconds = 0;
                if (!silent) {
                    sse.send("status", Json.obj("state", "generating", "ranOn", where.ranOn()));
                    long t0 = System.nanoTime();
                    heard = onServer(sse, () -> started(() -> placement.remote(where, Transcriber.class)
                            .transcribe(mono, audio.sampleRate(), language)));
                    seconds = (System.nanoTime() - t0) / 1e9;
                }
                sse.send("done", Json.obj("text", heard == null ? "" : heard.text(),
                        "language", heard == null ? null : heard.language(), "words", words ? timings(heard) : null, "seconds", seconds, "audioSeconds", audio.seconds(),
                        "realtime", seconds > 0 ? audio.seconds() / seconds : null, "cutShort", heard == null ? false : null,
                        "stub", false, "ranOn", where.ranOn()));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * A server's word times as the page takes them: null where it timed none (Qwen3-ASR, or nothing heard), and a null
     * {@code probability}, which a server doesn't give.
     */
    private static List<Object> timings(Transcription heard) {
        if (heard == null || heard.words().isEmpty()) return null;
        List<Object> timings = new ArrayList<>();
        for (var w : heard.words())
            timings.add(Json.obj("start", w.start(), "end", w.end(), "text", w.text(), "probability", null));
        return timings;
    }

    /**
     * {"model", "audio" (a data: URL or base64 of a 16-bit PCM WAV, at any rate the server takes, mono or stereo)}: the track split
     * into its stems on the server (fornax4j#1031), through its {@code /v1/audio/stems} (fornax-api's
     * {@code StemSeparator}), on the stems model it serves. Each stem is written to the outputs as a WAV at the track's
     * rate and length. Streams status, then done: "stems" ([{"name", "url", "file"}], in the model's order: drums, bass,
     * other and vocals for HTDemucs), "seconds" (the server's, its load and any wait for its turn there included),
     * "audioSeconds", "realtime", "license", "stub" (false) and "ranOn" (the server's URL). With no server it is
     * refused ({@link Features.Use#NEEDS_SERVER}): Studio's own pool has no stems engine yet. A request over
     * {@link #MAX_TRANSCRIBE_BYTES} is a 413, as a transcription's is; a track the server would refuse (no samples,
     * over 15 minutes, or more samples than 15 minutes' at 48 kHz, a rate outside 8 to 384 kHz) is a 400 before anything is sent. A page that
     * leaves hangs up, and the server stops with it.
     */
    private void stems(HttpExchange ex) throws IOException {
        Map<String, Object> req = body(ex, maxTranscribeBytes);
        SaveFolders.Folder out = saveTo(req, SaveFolders.Kind.STEM);   // before any work: a folder that can't be used refuses it
        var m = serverModels.known(Json.str(req, "model", ""), Catalog.Kind.stems);
        Track track = track(Json.str(req, "audio", ""));   // its WAV's bytes not held while it is split
        req.remove("audio");   // nor its base64
        if (track == null) throw new IllegalArgumentException("no audio");
        Requests.stems(track);   // as the server checks it: a 400 here, not an error in the stream
        var where = place(m, Capability.STEMS);
        try (var sse = new Sse(ex)) {
            try {
                sse.send("status", Json.obj("state", "generating", "ranOn", where.ranOn()));
                long t0 = System.nanoTime();
                Stems split = onServer(sse, () -> started(() -> placement.remote(where, StemSeparator.class).separate(track)));
                double seconds = (System.nanoTime() - t0) / 1e9;
                String name = "stems-" + stamp();
                List<Object> stems = new ArrayList<>();
                Set<String> files = new HashSet<>();
                for (String stem : split.names()) {
                    String file = name + "-" + safeName(stem) + ".wav";
                    // two names made one by safeName: the second numbered, not written over the first
                    for (int n = 2; !files.add(file); n++) file = name + "-" + safeName(stem) + "-" + n + ".wav";
                    var wav = split.get(stem).wav();
                    Path written = saved(out, file, f -> Files.write(f, wav));
                    stems.add(Json.obj("name", stem, "url", "/api/outputs/" + file, "file", written.toString()));
                }
                sse.send("done", Json.obj("stems", stems, "seconds", seconds, "audioSeconds", track.seconds(),
                        "realtime", track.seconds() / Math.max(1e-9, seconds), "license", m.license(), "stub", false,
                        "ranOn", where.ranOn()));
                used(m.id(), null);
            } catch (RuntimeException | LinkageError e) {
                sse.send("error", failed(e));
            }
        }
    }

    /**
     * A stem's name as part of a file's: letters, digits, {@code -} and {@code _} kept, anything else {@code _}, and at
     * most {@link #MAX_STEM_NAME} of them. The name is the server's, so it is kept to what a file name can hold: one
     * the disk refused would fail the split after it ran.
     */
    static String safeName(String stem) {
        String s = stem.replaceAll("[^A-Za-z0-9_-]", "_");
        if (s.length() > MAX_STEM_NAME) s = s.substring(0, MAX_STEM_NAME);
        return s.isEmpty() ? "stem" : s;
    }

    /** The longest stem name in a file's ({@link #safeName}): HTDemucs' longest is 6. */
    static final int MAX_STEM_NAME = 64;

    /**
     * A WAV sent in a request (a data: URL or bare base64), as fornax-api's {@link Track} reads it (16-bit PCM, mono or
     * stereo), or null for none. Its bytes are dropped once read, so a split holds the track's floats alone.
     */
    private static Track track(String data) {
        byte[] wav = wavBytes(data);
        if (wav == null) return null;
        try {
            return Track.of(wav);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException(notAWav(e), e);
        }
    }

    /** The words for audio that isn't a WAV that can be read, {@code e} saying why. */
    private static String notAWav(Exception e) {
        return "the audio is not a WAV (" + e.getMessage() + "); convert other formats first, e.g. ffmpeg -i in.mp3 in.wav";
    }

    /** A data: URL's or base64's bytes, or null for none: the WAV a request sends. */
    private static byte[] wavBytes(String data) {
        if (data.isBlank()) return null;
        String b64 = data.startsWith("data:") ? data.substring(data.indexOf(',') + 1) : data;
        try {
            return java.util.Base64.getMimeDecoder().decode(b64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the audio is not base64");
        }
    }

    /**
     * The work {@code call} starts on the server, waited for while the page is there: a page that leaves (its connection
     * seen closed, or its stream's keep-alive failing) cancels it, which hangs up. Its failure is the server's, as
     * {@link Placement#failure} reports it, as a chat's is ({@link RemoteChat}).
     */
    private <T> T onServer(Sse sse, Supplier<? extends Future<T>> call) {
        try {
            Future<T> work = call.get();
            while (true) {
                try {
                    return work.get(1, TimeUnit.SECONDS);
                } catch (TimeoutException stillWorking) {
                    if (!sse.open()) {
                        work.cancel(true);
                        throw new CancellationException("the page has gone");
                    }
                } catch (InterruptedException e) {
                    work.cancel(true);
                    Thread.currentThread().interrupt();
                    throw new CancellationException("interrupted while the server worked");
                } catch (ExecutionException e) {
                    Throwable cause = e.getCause() instanceof CompletionException c && c.getCause() != null
                            ? c.getCause() : e.getCause();
                    if (cause instanceof RuntimeException re) throw re;
                    if (cause instanceof Error err) throw err;
                    throw new IllegalStateException(cause);
                }
            }
        } catch (RuntimeException e) {
            throw placement.failure(e);
        }
    }

    /**
     * {@code call}, started on a virtual thread of its own: for a call fornax-api makes only blocking, which cancelling
     * the task interrupts, hanging up.
     */
    private static <T> Future<T> started(Callable<T> call) {
        var task = new FutureTask<>(call);
        Thread.ofVirtual().name("fornax-studio-server-call").start(task);
        return task;
    }

    /** A WAV sent in a request, as a data: URL or bare base64 (null for none), at a rate from telephone's to studio's. */
    private static Audio audio(String data) {
        byte[] bytes = wavBytes(data);
        if (bytes == null) return null;
        Audio audio;
        try { audio = Audio.readWav(bytes); }
        catch (IOException | RuntimeException e) {
            throw new IllegalArgumentException(notAWav(e));
        }
        // it is resampled to the model's 16 kHz, so a header's rate sizes the work: 1 Hz would be 16000 times the samples
        if (audio.sampleRate() < MIN_SAMPLE_RATE || audio.sampleRate() > MAX_SAMPLE_RATE)
            throw new IllegalArgumentException("the audio's sample rate must be from " + MIN_SAMPLE_RATE + " to " + MAX_SAMPLE_RATE
                    + " Hz, not " + audio.sampleRate());
        return audio;
    }

    @SuppressWarnings("unchecked")
    private static String content(Map<String, Object> reply) {
        var message = reply.get("message") instanceof Map<?, ?> msg ? (Map<String, Object>) msg : Map.<String, Object>of();
        return Json.str(message, "content", "");
    }

    /**
     * The image, scaled down (keeping its shape) so its longest side is at most max; as it is when it fits. One with
     * transparency is laid on white: the model sees RGB alone, and a transparent PNG's clear pixels would otherwise be
     * black, hiding black text.
     */
    static BufferedImage fit(BufferedImage img, int max) {
        int w = img.getWidth(), h = img.getHeight();
        boolean alpha = img.getColorModel().hasAlpha();
        if (Math.max(w, h) <= max && !alpha) return img;
        double k = Math.min(1, (double) max / Math.max(w, h));
        int nw = Math.max(1, (int) Math.round(w * k)), nh = Math.max(1, (int) Math.round(h * k));
        var out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        var g = out.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, nw, nh);
        g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION, java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING, java.awt.RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(img, 0, 0, nw, nh, null);
        g.dispose();
        return out;
    }

    /** The most pixels an image sent in a request may have (a 64 MP photo is 8000 × 8000). */
    static final long MAX_IMAGE_PIXELS = 64_000_000L;

    /**
     * A first or end frame as the engine gets it ({@link VideoGeneration#keyframe}): at the clip's size, so that the
     * engine scales nothing. Two-stage's is the refine's size, which the engine halves for the draft. LTX's sizes are
     * multiples of 32, and the engine rounds others to them (halves up), so this does too. {@code frame} names it in a
     * refusal of its shape ({@code Requests.FIRST_FRAME}, {@code Requests.END_FRAME}).
     */
    BufferedImage keyframe(String frame, BufferedImage picture, int width, int height, boolean twoStage) throws IOException {
        return VideoGeneration.keyframe(frame, picture, width, height, twoStage, ffmpeg);
    }

    /**
     * An image sent in a request, as a data: URL or bare base64 (null for none): a PNG or JPEG of 8 bits a channel, at most
     * {@link #MAX_IMAGE_PIXELS}. Its header is checked before it is decoded, so that a small file can't claim a raster large
     * enough to exhaust the heap that holds the models; one that can't be read (cut short, damaged, or a kind of JPEG Java
     * doesn't decode) is the request's fault, and refused in fixed words.
     */
    private static BufferedImage image(String data) throws IOException {
        if (data.isBlank()) return null;
        String b64 = data.startsWith("data:") ? data.substring(data.indexOf(',') + 1) : data;
        byte[] bytes;
        try { bytes = java.util.Base64.getMimeDecoder().decode(b64); }
        catch (IllegalArgumentException e) { throw new IllegalArgumentException("the image is not base64"); }
        BufferedImage img;
        try (var in = ImageIO.createImageInputStream(new java.io.ByteArrayInputStream(bytes))) {
            var readers = ImageIO.getImageReaders(in);
            if (!readers.hasNext()) throw new IllegalArgumentException("the image is not a PNG or JPEG");
            var reader = readers.next();
            try {
                String format = reader.getFormatName().toLowerCase(java.util.Locale.ROOT);
                if (!format.equals("png") && !format.equals("jpeg")) throw new IllegalArgumentException("the image is not a PNG or JPEG");
                reader.setInput(in, true, true);
                if ((long) reader.getWidth(0) * reader.getHeight(0) > MAX_IMAGE_PIXELS)
                    throw new IllegalArgumentException("the image is too large: at most " + MAX_IMAGE_PIXELS / 1_000_000 + " megapixels");
                // a 16-bit PNG decodes to a raster twice the size, and the engines take 8 bits a channel anyway
                var raw = reader.getRawImageType(0);
                if (raw != null && raw.getSampleModel().getDataType() != java.awt.image.DataBuffer.TYPE_BYTE)
                    throw new IllegalArgumentException("the image has more than 8 bits a channel: send an 8-bit PNG or a JPEG");
                img = reader.read(0);
            } finally { reader.dispose(); }
        } catch (IOException e) {   // in memory, so a decoder's: IIOException, or an EOFException from one
            throw new IllegalArgumentException("the image could not be read: it is cut short or damaged, or a kind of PNG or JPEG not supported");
        }
        return ExifOrientation.upright(img, ExifOrientation.of(bytes));
    }

    private void output(HttpExchange ex) throws IOException {
        String name = ex.getRequestURI().getPath().substring("/api/outputs/".length());
        if (!OUTPUT_NAME.matcher(name).matches()) { error(ex, 404, Json.obj("error", "not found")); return; }
        Path file = studio.outputs().resolve(name);
        if (!Files.isRegularFile(file)) {   // written to a place this run (saved), and not replaced there since
            Made made = madeElsewhere.get(name);
            file = made == null ? null : made.current();
        }
        if (file == null || !Files.isRegularFile(file)) { error(ex, 404, Json.obj("error", "not found")); return; }
        String type = name.endsWith(".png") ? "image/png" : name.endsWith(".wav") ? "audio/wav"
                : name.endsWith(".mp4") ? "video/mp4" : "application/json";
        long size = Files.size(file);
        var h = ex.getResponseHeaders();
        h.set("Content-Type", type);
        h.set("Accept-Ranges", "bytes");
        // One byte range, so the audio player can seek.
        String range = ex.getRequestHeaders().getFirst("Range");
        long from = 0, to = size - 1;
        int status = 200;
        if (range != null && range.startsWith("bytes=") && !range.contains(",")) {
            String[] fromTo = range.substring(6).split("-", 2);
            try {
                if (fromTo[0].isEmpty()) from = Math.max(0, size - Long.parseLong(fromTo[1]));
                else {
                    from = Long.parseLong(fromTo[0]);
                    if (fromTo.length > 1 && !fromTo[1].isEmpty()) to = Math.min(size - 1, Long.parseLong(fromTo[1]));
                }
                status = 206;
                h.set("Content-Range", "bytes " + from + "-" + to + "/" + size);
            } catch (NumberFormatException ignored) {
                from = 0;
                to = size - 1;
            }
        }
        long length = Math.max(0, to - from + 1);
        if ("HEAD".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(status, -1); ex.close(); return; }
        ex.sendResponseHeaders(status, length);
        try (InputStream in = Files.newInputStream(file); OutputStream out = ex.getResponseBody()) {
            in.skipNBytes(from);
            byte[] buf = new byte[1 << 16];
            long left = length;
            while (left > 0) {
                int n = in.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) break;
                out.write(buf, 0, n);
                left -= n;
            }
        }
    }

    private void pull(HttpExchange ex) throws IOException {
        var b = body(ex);
        String id = Json.str(b, "id", null), token = token(b);
        List<String> keep = strings(b, "keep");
        ModelDownloads downloads = downloads();
        downloads.id(id);   // an unknown id, or a token that isn't one, is a 400, before the stream begins
        List<String> with = groups(b, id);
        if (!keep.isEmpty() && org.fornax4j.hub.FineTuneRef.tryParse(id).isEmpty())
            throw new IllegalArgumentException("keep is for a fine-tune of a set (<set>+<org/name>[:variant]), not " + id.strip());
        if (!keep.isEmpty() && placement.onServer())
            throw new IllegalArgumentException("keep is for a fine-tune pulled to this computer; a Fornax4j Server's download "
                    + "takes the repo's part for every role it has");
        try (var sse = new Sse(ex)) {
            try {
                if (with.isEmpty()) downloads.pull(id, keep, token, sse);
                else pulls.pull(id, keep, with, token, sse);
            }
            catch (RuntimeException e) { sse.send("error", Json.obj("id", id, "message", message(e), "reason", "IO")); }
        }
    }

    /**
     * A fine-tune's plan ({@code {base, repo, revision?, variant?, keep?, token?}}): the anatomy of the set it would be,
     * each part with the repo's files that could be it ({@link Anatomy#plan}); a refusal beside the parts, in a 200.
     * Reads the Hub's file list and the files' headers with this computer's access, as a pull's planning does, with or
     * without a server; never downloads weights.
     */
    private void fineTunePlan(HttpExchange ex) throws IOException {
        var b = body(ex);
        String base = string(b, "base", true), repo = string(b, "repo", true), revision = string(b, "revision", false),
                variant = string(b, "variant", false), token = token(b);
        List<String> keep = strings(b, "keep");
        var ref = new org.fornax4j.hub.FineTuneRef(base.strip(), repo.strip(), revision, variant);   // a bad repo or revision: 400
        // the answer's id is what a pull sends back: a variant or revision its grammar can't spell (q8 0) is refused here
        if (org.fornax4j.hub.FineTuneRef.tryParse(ref.toString()).filter(ref::equals).isEmpty())
            throw new IllegalArgumentException("not a fine-tune reference: " + ref + " (<base set>+<owner>/<repo>[@revision][:variant])");
        FornaxHub hub = pulls.hub(token);
        ModelSet.Kind kind = hub.fineTuneBaseOf(ref).orElseThrow(() -> new NotFound("no model set named " + base.strip(), "base")).kind();
        String id = ref.toString();
        // the memory a set needs is this computer's to judge; a server's isn't known here (#976)
        java.util.function.LongFunction<MemoryCheck.Fit> fit = placement.onServer()
                ? bytes -> MemoryCheck.Fit.UNKNOWN : bytes -> fineTuneFit.apply(kind, bytes);
        try { json(ex, 200, anatomy.plan(hub.offerFineTune(ref, keep, fit))); }
        catch (HubException e) {   // as for a lookup: a gated repo's 403 carries where its terms are accepted
            Lookups.TokenRefused refused = lookups.tokenRefused(e, pulls.tokenSent(token));
            if (refused != null) { json(ex, 403, tokenRefused(id, refused)); return; }
            json(ex, switch (e.reason()) {
                case ACCESS_DENIED -> 403;
                case NOT_FOUND -> 404;
                case OFFLINE -> 503;
                default -> 502;
            }, hubFailure(id, e));
        }
    }

    /**
     * Whether a fine-tune's set of a kind, of so many bytes on disk, fits this computer now, as {@code fornax pull}'s
     * offer judges it ({@link FineTuneMemory#fit}): a test's own answer in place of this machine's.
     */
    java.util.function.BiFunction<ModelSet.Kind, Long, MemoryCheck.Fit> fineTuneFit = FineTuneMemory::fit;

    /** How many repos {@link #fineTuneBrowse} lists: a page to search in, not the Hub's whole list. */
    static final int BROWSE_LIMIT = 30;

    /**
     * The Hub's repos that may be fine-tunes of a set ({@code ?base=<set>&q=<words>}), for the person to search and open
     * one's plan from ({@link FornaxHub#fineTunesOf}): only what the Hub lists for what is searched, no list of Studio's own.
     * Asks the Hub's search with this computer's access, with or without a server; reads no repo.
     */
    private void fineTuneBrowse(HttpExchange ex) throws IOException {
        String base = query(ex, "base"), q = query(ex, "q");
        if (base == null || base.isBlank()) throw new IllegalArgumentException("base is required");
        FornaxHub hub = pulls.hub(null);
        if (hub.fineTuneBaseOf(new org.fornax4j.hub.FineTuneRef(base.strip(), "none/none", null, null)).isEmpty())
            throw new NotFound("no model set named " + base.strip(), "base");
        try {
            List<Object> repos = new ArrayList<>();
            for (var d : hub.fineTunesOf(base.strip(), q, BROWSE_LIMIT))
                repos.add(Json.obj("repo", d.repo(), "downloads", d.downloads(), "likes", d.likes(), "gated", d.gated(), "license", d.license()));
            json(ex, 200, Json.obj("base", base.strip(), "repos", repos));
        } catch (HubException e) {
            json(ex, switch (e.reason()) {
                case ACCESS_DENIED -> 403;   // the token refused, or none sent where the Hub wants one
                case OFFLINE -> 503;
                default -> 502;
            }, hubFailure(base.strip(), e));
        }
    }

    /** A string field of a body: required or not; anything but a string (or a blank required one) is a 400. */
    private static String string(Map<String, Object> body, String key, boolean required) {
        Object v = body.get(key);
        if (v != null && !(v instanceof String)) throw new IllegalArgumentException(key + " is a string");
        if (required && (v == null || ((String) v).isBlank())) throw new IllegalArgumentException(key + " is required");
        return (String) v;
    }

    /**
     * The optional groups a pull or plan asks for with its set ({@code with}, as {@code fornax pull <set> --with pup}
     * takes them; none where left out), checked before anything is asked of the Hub: a 400 for a list that isn't of
     * strings, an id that is no catalogue set, a group the set hasn't (naming those it has), or a server placement,
     * whose download route takes no optional group (the command is the server's to run there).
     */
    private List<String> groups(Map<String, Object> body, String id) {
        List<String> with = strings(body, "with");
        if (with.isEmpty()) return with;
        pulls.including(id, with);   // before the server's refusal, whose command would otherwise name what can't be got
        if (placement.onServer())
            throw new IllegalArgumentException("with is for a set pulled to this computer; a Fornax4j Server's download takes "
                    + "no optional group: run " + ModelCatalog.pullCommand(id == null ? "<set>" : id.strip(), with)
                    + " on the server");
        return with;
    }

    /** A list-of-strings field of a body, empty where it is absent or null; anything else is a 400. */
    private static List<String> strings(Map<String, Object> body, String key) {
        Object v = body.get(key);
        if (v == null) return List.of();
        if (!(v instanceof List<?> l) || !l.stream().allMatch(o -> o instanceof String))
            throw new IllegalArgumentException(key + " is a list of strings");
        return l.stream().map(o -> ((String) o).strip()).toList();
    }

    /** The Hub's refusal as the page reads it: its reason and words, under {@code error} as every route's are. */
    private Map<String, Object> hubFailure(String id, HubException e) {
        var f = pulls.failure(id, e);
        f.put("error", f.get("message"));
        return f;
    }

    /** A token the Hub refused for a repo that needs none, as the page is told it: no terms to accept, the token to change. */
    private static Map<String, Object> tokenRefused(String id, Lookups.TokenRefused e) {
        return Json.obj("id", id, "reason", Lookups.TOKEN_REFUSED, "message", e.getMessage(), "error", e.getMessage());
    }

    /**
     * {@code {repo, file}} deletes a cached file, {@code {repo, etag}} discards an interrupted download: {bytesFreed,
     * removed (how many files went)}; 409 (code DOWNLOADING) while a download holds it, (IN_USE) for a file a loaded
     * model uses, 404 when there was nothing to delete, 400 with a server or for a repo or path that isn't one.
     */
    private void deleteFile(HttpExchange ex) throws IOException {
        if (placement.onServer()) throw new IllegalArgumentException("with a server, its model files are on the server");
        var b = body(ex);
        // strings only: Json.str would make ["x.gguf"] or 123 a name, and look for (or delete) a file by it
        String repo = b.get("repo") instanceof String r ? r : null, file = b.get("file") instanceof String f ? f : null,
                etag = b.get("etag") instanceof String e ? e : null;
        if (repo == null || (file == null) == (etag == null) || b.get("file") != null && file == null
                || b.get("etag") != null && etag == null)
            throw new IllegalArgumentException("repo, and either file or etag, are required, as strings");
        Removal r;
        try { r = file != null ? files.delete(repo, file) : files.discard(repo, etag); }
        catch (CachedFiles.InUse e) { error(ex, 409, Json.obj("error", e.getMessage(), "code", "IN_USE")); return; }
        if (r.downloading()) {
            error(ex, 409, Json.obj("error", "it is downloading: cancel the download first", "code", "DOWNLOADING"));
        } else if (r.removed().isEmpty()) {
            error(ex, 404, Json.obj("error", file != null ? "no " + file + " of " + repo + " in the cache"
                    : "no interrupted download " + etag + " of " + repo));
        } else {
            json(ex, 200, Json.obj("bytesFreed", r.bytesFreed(), "removed", r.removed().size()));
        }
    }

    /**
     * The models listed and run: this computer's cache ({@link Studio}), or with a server, the server's
     * ({@link ServerModels}), as {@link #downloads} picks where they are got to ({@link Placement#onServer}).
     */
    private ModelListing models() { return placement.onServer() ? serverModels : studio; }

    /**
     * Where models are got to: this computer's cache ({@link Pulls}), or with a server, the server's disk
     * ({@link ServerDownloads}), nothing downloading here then, as nothing runs here ({@link Placement#onServer}).
     */
    private ModelDownloads downloads() { return placement.onServer() ? serverDownloads : pulls; }

    // ---- helpers ----

    /**
     * Records a request finished on model {@code id} in its usage ({@link ModelAbout#used}): for a chat or vision reply,
     * with the speeds its {@code done} event's timing gives ({@link #timing}), each only where it was measured (none for
     * a reply of no tokens, and no tokens per second for one of a single token, which {@link #timing} gives as 0);
     * {@code done} null for other kinds, which count their uses alone. Whatever goes wrong in it is warned about: the
     * request has finished all the same.
     */
    private void used(String id, Map<String, Object> done) {
        try {
            Double tps = null, first = null;
            if (done != null && Json.num(done, "generatedTokens", 0) > 0) {
                first = Json.dbl(done, "firstTokenSeconds", 0);
                tps = Json.dbl(done, "tokensPerSecond", 0);
            }
            about.used(id, tps, first);
        } catch (RuntimeException e) {
            System.err.println("[fornax-studio] WARN: " + id + "'s use couldn't be recorded: " + e);
        }
    }

    /** The Hub token a model's card is read with: the app's ({@link Pulls#token(String)}), else the Hub's own, or null. */
    private String hubToken() {
        String t = pulls.tokenOr(null);
        return t != null ? t : HubToken.find().orElse(null);
    }

    /**
     * A query parameter's value, decoded, or null where the query hasn't it.
     *
     * @throws IllegalArgumentException for a query that can't be decoded
     */
    static String query(HttpExchange ex, String name) {
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return null;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            String k = eq < 0 ? pair : pair.substring(0, eq);
            if (URLDecoder.decode(k, StandardCharsets.UTF_8).equals(name))
                return eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
        }
        return null;
    }

    /** A request's {@code token}, stripped, or null for none; one that isn't a string or a token is refused, unechoed. */
    private static String token(Map<String, Object> body) {
        Object t = body.get("token");
        if (t != null && !(t instanceof String)) throw new IllegalArgumentException("token is a string");
        return Pulls.checked((String) t);
    }

    /**
     * Borrows the model here, saying first when it has to be loaded, and how long that took; refused with a server, or
     * with none while models here are off ({@link Placement#requireLocal}).
     */
    private <M extends AutoCloseable> org.fornax4j.ModelPool.Lease<M> leaseSaying(Sse sse, Catalog.Model m, Class<M> type) {
        placement.requireLocal(m);
        boolean cold = !studio.isLoaded(m);   // a chat model a vision model answers for is loaded (#991)
        String here = Placement.THIS_COMPUTER;
        // a variant with another text encoder by the model it is a variant of: its own id has the encoder's path in it
        String shown = LocalModels.variantOf(m.id());
        if (cold) sse.send("status", Json.obj("state", "loading", "model", shown, "sizeBytes", m.sizeBytes(), "ranOn", here));
        var lease = studio.lease(m, type);
        if (cold) sse.send("status", Json.obj("state", "loaded", "model", shown, "loadSeconds", studio.loadSeconds(m.id()), "ranOn", here));
        return lease;
    }

    /**
     * Where a chat or vision request's model runs ({@link Placement#place}): with no server, here, where it needs its
     * files; with one, on the server, which needn't have it downloaded here at all (one it doesn't serve is refused).
     */
    private Placement.Where place(Catalog.Model m, Capability... needs) { return place(m, placement.served(), needs); }

    /** {@link #place}, by the server's models as {@link Placement#served} listed them for this request. */
    private Placement.Where place(Catalog.Model m, List<ModelInfo> served, Capability... needs) {
        var where = placement.place(m, Set.of(needs), served);
        if (!where.remote()) Studio.withFiles(m);
        return where;
    }

    /**
     * The model one request runs on, and where ({@code ranOn}): borrowed from the pool here, or the server's
     * ({@code remote}), whose replies time the request, as its model's load happens inside the call.
     */
    private record Run<M extends AutoCloseable>(M model, String ranOn, org.fornax4j.ModelPool.Lease<M> lease,
                                                RemoteChat remote) implements AutoCloseable {
        @Override public void close() { if (lease != null) lease.close(); }
    }

    /**
     * The model to run the request on: leased here ({@link #leaseSaying}), or on the server, whose load
     * ({@link ChatDelta.Kind#LOADING}, {@link ChatDelta.Kind#LOADED}) is streamed as the same status a load here is.
     */
    private <M extends AutoCloseable> Run<M> run(Sse sse, Catalog.Model m, Placement.Where where, Class<M> type) {
        if (!where.remote()) {
            var lease = leaseSaying(sse, m, type);
            return new Run<>(lease.model(), where.ranOn(), lease, null);
        }
        var remote = placement.remote(where, d -> sse.stream("status", d.kind() == ChatDelta.Kind.LOADING
                ? Json.obj("state", "loading", "model", m.id(), "ranOn", where.ranOn())
                : Json.obj("state", "loaded", "model", m.id(), "loadSeconds", d.load().toNanos() / 1e9, "ranOn", where.ranOn())));
        return new Run<>(type.cast(remote), where.ranOn(), null, remote);
    }

    /** done's times and where it ran: by this request's clock for a model here, by the server's replies for one there. */
    private static Map<String, Object> done(Run<?> run, long t0, long first, long promptTokens, long generated, Map<String, Object> more) {
        more.put("ranOn", run.ranOn());
        return run.remote() == null ? timing(t0, first, promptTokens, generated, more)
                : timing(run.remote().replies(), promptTokens, generated, more);
    }

    /** Seconds overall, to the first token, and tokens per second while generating (after the prompt is read). */
    private static Map<String, Object> timing(long t0, long first, long promptTokens, long generated, Map<String, Object> more) {
        long end = System.nanoTime();
        double seconds = (end - t0) / 1e9;
        double firstToken = first == 0 ? seconds : (first - t0) / 1e9;
        double generating = first == 0 ? 0 : (end - first) / 1e9;
        return timing(seconds, firstToken, generating, promptTokens, generated, more);
    }

    /**
     * {@link #timing(long, long, long, long, Map)}, from a server's replies: each timed from its model's load
     * ({@link Reply#load()}) as a request here is timed from its lease, so a load on the server counts no more than one
     * here, and the first token's time is the first reply's ({@link Reply#firstToken()}).
     */
    private static Map<String, Object> timing(List<Reply> replies, long promptTokens, long generated, Map<String, Object> more) {
        double seconds = generating(replies);
        double firstToken = replies.isEmpty() ? seconds : replies.getFirst().firstToken().toNanos() / 1e9;
        return timing(seconds, firstToken, seconds - firstToken, promptTokens, generated, more);
    }

    /** The seconds the replies took, their models' loads left out. */
    private static double generating(List<Reply> replies) {
        double seconds = 0;
        for (Reply r : replies) seconds += r.elapsed().minus(r.load()).toNanos() / 1e9;
        return seconds;
    }

    private static Map<String, Object> timing(double seconds, double firstToken, double generating, long promptTokens, long generated,
                                              Map<String, Object> more) {
        // The first token's time is the prompt's; the rest are generated in the time after it.
        double tps = generating > 0 && generated > 1 ? (generated - 1) / generating : 0;
        var out = Json.obj("seconds", seconds, "firstTokenSeconds", firstToken, "promptTokens", promptTokens,
                "generatedTokens", generated, "tokensPerSecond", tps);
        out.putAll(more);
        return out;
    }

    /**
     * Where a request's output of {@code kind} goes ({@link SaveFolders#resolve}): its {@code saveTo}, a place's id ("" or
     * none for no choice), checked before any work starts, so a folder that is gone or can't be written refuses it.
     */
    private SaveFolders.Folder saveTo(Map<String, Object> req, SaveFolders.Kind kind) throws IOException {
        Object to = req.get("saveTo");
        if (to != null && !(to instanceof String)) throw new IllegalArgumentException("saveTo is a place's id");
        return folders.resolve(kind, to == null || ((String) to).isBlank() ? null : (String) to);
    }

    /**
     * Writes the output {@code name} into {@code out} ({@link SaveFolders.Folder#write}: 0600 in a folder Studio made),
     * served by {@code /api/outputs/{name}} from there for as long as this backend runs.
     */
    private Path saved(SaveFolders.Folder out, String name, SaveFolders.Writer writer) throws IOException {
        Path file = out.write(name, writer);
        if (!out.path().equals(studio.outputs())) madeElsewhere.put(name, Made.of(file));
        return file;
    }

    private static String stamp() {
        return java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    /** The code a stream's error event carries for a request longer than the model's context: OpenAI's, as a server's. */
    static final String CONTEXT_FULL = "context_length_exceeded";

    /**
     * A failure as a stream's error event says it: its words ({@link #message}), and for a request longer than the
     * model's context, in-process or a server's ({@link ContextFullException}, wrapped or not), the code the page acts on
     * by offering a larger context.
     */
    static Map<String, Object> failed(Throwable e) {
        Map<String, Object> said = Json.obj("message", message(e));
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ContextFullException) {
                said.put("code", CONTEXT_FULL);
                break;
            }
        }
        return said;
    }

    /**
     * What went wrong, in words: the cause's, where Fornax wrapped a native failure in a RuntimeException of its own, or
     * where an engine's class failed to load before (NoClassDefFoundError, whose cause holds the first failure's words).
     * A refusal for memory names a variant with another text encoder by its model ({@link LocalModels#variantOf}), as
     * every listing does: its pool key has the encoder's path in it (#813).
     */
    private static String message(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && (t instanceof LinkageError || t.getMessage() == null
                || t.getMessage().equals(t.getCause().toString()))) t = t.getCause();
        if (t instanceof NoRoomException n && n.getMessage() != null) {
            String said = n.getMessage();
            List<String> keys = new ArrayList<>(List.of(n.key()));
            for (var h : n.holders()) keys.add(h.id());
            for (String k : keys) said = said.replace(k, LocalModels.variantOf(k));
            return said;
        }
        return t.getMessage() != null ? t.getMessage() : t.toString();
    }

    interface Handler { void handle(HttpExchange ex) throws IOException; }

    private void route(String path, String method, Handler h) {
        // createContext matches by prefix; a route is its path alone.
        http.createContext(path, ex -> {
            if (!ex.getRequestURI().getPath().equals(path)) { error(ex, 404, Json.obj("error", "not found")); return; }
            handle(ex, method, h);
        });
    }

    /** A route that answers GET (and HEAD) with {@code get} and POST with {@code post}. */
    private void route(String path, Handler get, Handler post) {
        http.createContext(path, ex -> {
            if (!ex.getRequestURI().getPath().equals(path)) { error(ex, 404, Json.obj("error", "not found")); return; }
            boolean posted = ex.getRequestMethod().equals("POST");
            handle(ex, posted ? "POST" : "GET", posted ? post : get);
        });
    }

    /**
     * A feature's route: refused, before its body is read, where the placement doesn't support it ({@link Features}),
     * so it never runs on this computer instead.
     */
    private void route(String path, String method, Feature feature, Handler h) {
        route(path, method, ex -> {
            Features.require(placement, feature);
            h.handle(ex);
        });
    }

    /**
     * Why the request is refused, or null: a Host that isn't this server's loopback address (DNS rebinding), an Origin
     * (a web page), or a missing or wrong secret. The reasons are generic, and never repeat what was sent.
     */
    String refusal(HttpExchange ex) {
        int port = http.getAddress().getPort();
        String host = ex.getRequestHeaders().getFirst("Host");
        if (!org.fornax4j.http.Loopback.host(host, port))
            return "only Fornax4j Studio may call this server (wrong Host)";
        if (ex.getRequestHeaders().containsKey("Origin")) return "only Fornax4j Studio may call this server (a web page's Origin)";
        if (secret != null && !ex.getRequestURI().getPath().equals("/api/health")) {
            String given = ex.getRequestHeaders().getFirst(SECRET_HEADER);
            if (given == null || !java.security.MessageDigest.isEqual(secret, given.getBytes(StandardCharsets.UTF_8)))
                return "only Fornax4j Studio may call this server (no studio secret)";
        }
        return null;
    }

    private void handle(HttpExchange ex, String method, Handler h) throws IOException {
        try {
            String refused = refusal(ex);
            if (refused != null) {
                error(ex, 403, Json.obj("error", refused));
                return;
            }
            String m = ex.getRequestMethod();
            if (!m.equals(method) && !(method.equals("GET") && m.equals("HEAD"))) {
                error(ex, 405, Json.obj("error", "method not allowed"));
                return;
            }
            h.handle(ex);
        } catch (NotFound e) {   // a model a field names that isn't here, as a server says it
            if (ex.getResponseCode() == -1)
                error(ex, 404, Json.obj("error", e.getMessage(), "code", Placement.REFUSED_NOT_FOUND, "field", e.field));
        } catch (IllegalArgumentException e) {
            tryJson(ex, 400, e);
        } catch (TooLarge e) {
            tryJson(ex, 413, e);
        } catch (Placement.ServerFailure e) {   // the Fornax4j Server failed, not this one: its message names it
            tryJson(ex, 502, e);
        } catch (ModelListing.ContextRefusal e) {   // a context size the model here refuses, with its sizes
            if (ex.getResponseCode() == -1) {
                var reply = Json.obj("error", e.getMessage(), "code", e.code);
                reply.putAll(e.details);
                error(ex, e.status, reply);
            }
        } catch (Placement.ServerRefusal e) {   // the server refused a model route: its words, under its name
            if (ex.getResponseCode() == -1) {
                var reply = Json.obj("error", e.getMessage(), "code", e.code, "server", placement.server());
                reply.putAll(e.details);
                error(ex, e.status, reply);
            }
        } catch (Placement.InvalidServer e) {   // with a server, what can't go there: nothing run here instead
            if (ex.getResponseCode() == -1) error(ex, 409, Json.obj("error", message(e), "code", e.code));
        } catch (NoRoomException e) {   // the pool's memory is held: its message says by what
            if (ex.getResponseCode() == -1) error(ex, 409, Json.obj("error", message(e), "code", INSUFFICIENT_MEMORY));
        } catch (SaveFolders.Refused e) {   // where it would save can't be used: nothing has started
            if (ex.getResponseCode() == -1) error(ex, 409, Json.obj("error", e.getMessage(), "code", e.code, "place", e.place));
        } catch (Features.NotSupported e) {   // no remote path yet: the page shows the same words
            error(ex, 409, Json.obj("error", e.getMessage(), "code", e.code, "feature", e.feature.key));
        } catch (RuntimeException | IOException | Error e) {
            System.err.println("[fornax-studio] " + ex.getRequestMethod() + " " + ex.getRequestURI() + ": " + e);
            tryJson(ex, 500, e);
        } finally {
            ex.close();
        }
    }

    // A failure before a reply has begun is sent as JSON; after (a stream under way), there is nothing more to send.
    private static void tryJson(HttpExchange ex, int status, Throwable e) {
        try { if (ex.getResponseCode() == -1) error(ex, status, Json.obj("error", message(e))); } catch (IOException | RuntimeException ignored) {}
    }

    /** The code of a 409 for a model the memory budget has no room for here: its words name what holds the memory. */
    static final String INSUFFICIENT_MEMORY = "insufficient_memory";

    /** The most of an unread request body read (and dropped) before an error reply; the JDK's own drain is the same. */
    static final int DRAIN_BYTES = 64 << 10;

    /**
     * Sends an error reply once the request's unread body has been read, up to {@link #DRAIN_BYTES}: a reply sent over
     * unread bytes can be lost to the reset the connection's close then sends, so the caller would see a reset instead
     * of the 403 (or 404, 405, 400, 500). Past that, the connection closes after the reply ({@code Connection: close}),
     * and a caller still sending may see the reset. (FornaxServer does the same.)
     */
    private static void error(HttpExchange ex, int status, Object body) throws IOException {
        if (!drained(ex)) ex.getResponseHeaders().set("Connection", "close");
        json(ex, status, body);
    }

    /** Reads what is left of the request body, up to {@link #DRAIN_BYTES}; whether it all was. */
    static boolean drained(HttpExchange ex) {
        try {
            InputStream in = ex.getRequestBody();
            byte[] buf = new byte[8192];
            long read = 0;
            for (int n; (n = in.read(buf)) != -1; ) {
                read += n;
                if (read > DRAIN_BYTES) return false;
            }
            return true;
        } catch (IOException e) {
            return true;   // read whole already (and closed), or the caller has gone: nothing to wait for
        }
    }

    /** The largest request body read, as FornaxServer's: parsing one takes several times its size in heap. */
    static final int MAX_BODY_BYTES = 64 << 20;

    private static Map<String, Object> body(HttpExchange ex) throws IOException { return body(ex, MAX_BODY_BYTES); }

    /** A request body of at most max bytes, refused (413) before it is read when it says it is larger. */
    private static Map<String, Object> body(HttpExchange ex, long max) throws IOException {
        String length = ex.getRequestHeaders().getFirst("Content-Length");
        try {
            if (length != null && Long.parseLong(length.strip()) > max) throw new TooLarge(max);
        } catch (NumberFormatException e) { throw new IllegalArgumentException("a bad Content-Length"); }
        byte[] read = ex.getRequestBody().readNBytes((int) Math.min(max + 1, Integer.MAX_VALUE - 8));   // one sent in chunks declares no length
        if (read.length > max) throw new TooLarge(max);
        String s = new String(read, StandardCharsets.UTF_8);
        return s.isBlank() ? new java.util.LinkedHashMap<>() : Json.object(s);
    }

    /** A request larger than its route takes: a 413. */
    static final class TooLarge extends RuntimeException {
        private static final long serialVersionUID = 1L;

        TooLarge(long max) { super("the request is larger than " + (max >> 20) + " MB"); }
    }

    private static void json(HttpExchange ex, int status, Object body) throws IOException {
        byte[] b = Json.write(body).getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        if ("HEAD".equals(ex.getRequestMethod())) { ex.sendResponseHeaders(status, -1); return; }
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(b); }
    }
}
