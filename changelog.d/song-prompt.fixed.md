- Fix: Fornax4j Server took a song's `prompt` (`POST /v1/audio/songs`) of any length, while a song set's working memory
  is sized for bounded text. A `prompt` longer than 2048 characters is now a 400 on `prompt`, and ACE-Step's sets count
  their text encoder's working memory for the longest caption, and the caption's share of the DiT's cross-attention
  mask: `ace-step` is now sized at about 17 GiB (it was 16.5), `ace-step-turbo` at 11.9 GiB (11.4).
- Fix: a song whose prompt and lyrics don't fit the set's language model's context (ACE-Step's lyric LM, YuE2's) was a
  500 from Fornax4j Server; it is a 400 now, with OpenAI's `context_length_exceeded` code, as a chat prompt too long
  is. `AceStepModel` and `Yue2Model` throw a `ContextFullException`, an `IllegalArgumentException`, for it.
