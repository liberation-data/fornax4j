- Fix: Fornax4j Server took a song's `prompt` (`POST /v1/audio/songs`) of any length, while a song set's working memory
  is sized for bounded text. A `prompt` longer than 2048 characters is now a 400 on `prompt`, and ACE-Step's sets count
  their text encoder's working memory for the longest caption, and the caption's share of the DiT's cross-attention
  mask: `ace-step` is now sized at about 17 GiB (it was 16.5), `ace-step-turbo` at 11.9 GiB (11.4).
