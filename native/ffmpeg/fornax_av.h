// libfornax_av: the small, stable C ABI that fornax-av (org.fornax4j.av, Java, through FFM) calls to decode audio with
// ffmpeg's libraries (#894). Apache-2.0, like the rest of Fornax4j; it links ffmpeg's LGPL libraries dynamically.
//
// Java never sees an ffmpeg structure: it hands over callbacks (read, seek, interrupt), asks for what a stream is, and
// takes interleaved float PCM at the rate and channel count it asked for. Everything here runs in fornax-av's worker
// process, never in the application's: the confinement calls (memory limits, Landlock, the Windows job) set up that
// process before it reads its first input.
//
// Errors: a negative FORNAX_AV_E_* code, and fornax_av_last_error() says why, in this thread, in words that never
// quote the input. The ABI's version is FORNAX_AV_ABI: Java refuses a library whose fornax_av_abi() differs.
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#if defined(_WIN32)
#define FORNAX_AV_API __declspec(dllexport)
#else
#define FORNAX_AV_API __attribute__((visibility("default")))
#endif

#define FORNAX_AV_ABI 1

// Error codes, which fornax-av maps to AvException's reasons.
#define FORNAX_AV_E_UNSUPPORTED (-1)   // no allowed demuxer reads it, or its codec isn't allowed: UNSUPPORTED_FORMAT
#define FORNAX_AV_E_CORRUPT     (-2)   // the demuxer or decoder found invalid data: CORRUPT
#define FORNAX_AV_E_INTERRUPTED (-3)   // the interrupt callback said stop (the time limit, or the input's own end): TIMED_OUT
#define FORNAX_AV_E_NOMEM       (-4)   // an allocation failed (av_max_alloc's cap, or the rlimits): TOO_LARGE
#define FORNAX_AV_E_INPUT       (-5)   // the read callback failed (Java's own limit on input bytes): Java knows why
#define FORNAX_AV_E_INTERNAL    (-6)   // anything else
#define FORNAX_AV_E_ARGUMENT    (-7)   // a bad argument from Java

// Returns the number of bytes put in buf (1..size), 0 at the end of the input, or a negative number for a failure.
typedef int (*fornax_av_read_fn)(void * opaque, uint8_t * buf, int size);
// whence: 0 (SEEK_SET), 1 (SEEK_CUR), 2 (SEEK_END), or 0x10000 (AVSEEK_SIZE: the input's size). -1 when it can't
// (a stream). May be NULL: the input is not seekable.
typedef int64_t (*fornax_av_seek_fn)(void * opaque, int64_t offset, int whence);
// Nonzero: stop decoding now.
typedef int (*fornax_av_interrupt_fn)(void * opaque);

typedef struct fornax_av fornax_av;

/** FORNAX_AV_ABI, as this library was built. */
FORNAX_AV_API int fornax_av_abi(void);

/** This thread's error text for the last failing call, or "". */
FORNAX_AV_API const char * fornax_av_last_error(void);

/**
 * 0 when the ffmpeg libraries loaded have the major versions of the headers this library was built with; else -1, and
 * fornax_av_last_error() names the library and both versions. Call it before anything else.
 */
FORNAX_AV_API int fornax_av_check_versions(void);

/**
 * The process's own limits, set once in the worker before its first input: ffmpeg's largest single allocation
 * (av_max_alloc), and on Linux RLIMIT_AS and RLIMIT_DATA at what the process uses now plus extra_bytes. 0 on success,
 * 1 where the platform doesn't enforce the rlimits (macOS, Windows: nothing set but the allocation cap), -1 on a
 * failure (fornax_av_last_error()).
 */
FORNAX_AV_API int fornax_av_limit_memory(uint64_t max_alloc, uint64_t extra_bytes);

/**
 * Linux: the Landlock ABI the kernel offers (1 and up), 0 when Landlock is off, or -1 where there is none (another OS,
 * or a kernel built without it).
 */
FORNAX_AV_API int fornax_av_landlock_abi(void);

/**
 * Linux: confines this whole process (every thread, with LANDLOCK_RESTRICT_SELF_TSYNC) with Landlock, for good: no
 * file system access but reading under the read paths, and reading and writing files under the rw paths (the worker's
 * own shared-memory folder); running no program at all (no path has the execute right; mapping libraries isn't
 * running them); no TCP or UDP bind or connect; no abstract Unix sockets or signals outside it; no_new_privs. Every
 * right the kernel's ABI knows is handled. Returns 0 when every thread is confined; 1 when the kernel can't confine
 * every thread (no TSYNC) and allow_this_thread_only was nonzero, so only the calling thread (and threads it starts
 * from now on) is; -1 on a failure or when Landlock can't do it (ABI below 4, or no TSYNC without
 * allow_this_thread_only), with fornax_av_last_error(). Elsewhere: -1.
 */
FORNAX_AV_API int fornax_av_landlock(const char * const * read, int n_read, const char * const * rw, int n_rw,
                                     int allow_this_thread_only);

/**
 * Windows: puts this process in a job object of its own that it can't leave: no child processes, at most
 * memory_bytes of committed memory (0: no cap), no access to other processes' windows or the clipboard; then lowers
 * its own token to low integrity, so it can't write where the user's medium-integrity processes write. 0 on success,
 * -1 on a failure (fornax_av_last_error()). Elsewhere: 1, nothing done.
 */
FORNAX_AV_API int fornax_av_windows_confine(uint64_t memory_bytes);

/**
 * Opens an input through read (and seek, or NULL), allowing only the demuxers and decoders named (comma-separated,
 * configure's names; NULL or "" refuses everything). interrupt is asked before each read and between packets. Reads
 * the headers and finds the first audio stream. NULL on failure, with *error a FORNAX_AV_E_* code.
 */
FORNAX_AV_API fornax_av * fornax_av_open(fornax_av_read_fn read, fornax_av_seek_fn seek, fornax_av_interrupt_fn interrupt,
                                         void * opaque, const char * demuxers, const char * decoders, int * error);

/** The demuxer's name (as configure names it: "matroska" for WebM too). */
FORNAX_AV_API const char * fornax_av_container(const fornax_av * av);
/** The codec's name ("opus", "pcm_mulaw"). */
FORNAX_AV_API const char * fornax_av_codec(const fornax_av * av);
FORNAX_AV_API int fornax_av_channels(const fornax_av * av);
FORNAX_AV_API int fornax_av_sample_rate(const fornax_av * av);
/** The duration the container gives, in microseconds, or -1 when it doesn't. */
FORNAX_AV_API int64_t fornax_av_duration_us(const fornax_av * av);

/**
 * What fornax_av_next produces: rate in Hz (0: the stream's own) and channels, 1 or 2 (0: the stream's own, with more
 * than two mixed down to two). Call it once, before the first fornax_av_next. 0, or a FORNAX_AV_E_* code.
 */
FORNAX_AV_API int fornax_av_output(fornax_av * av, int rate, int channels);

/** The rate and channel count fornax_av_next produces, once fornax_av_output was called. */
FORNAX_AV_API int fornax_av_output_rate(const fornax_av * av);
FORNAX_AV_API int fornax_av_output_channels(const fornax_av * av);

/**
 * Decodes the next block: *pcm points at the frames, interleaved float, valid until the next call on av. Returns the
 * number of frames (more than 0), 0 at the end of the input, or a FORNAX_AV_E_* code.
 */
FORNAX_AV_API int fornax_av_next(fornax_av * av, const float ** pcm);

/** Frees av; NULL is fine. */
FORNAX_AV_API void fornax_av_close(fornax_av * av);

#ifdef __cplusplus
}
#endif
