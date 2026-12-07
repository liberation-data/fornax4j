- Fix: YuE2's song provider, the one Fornax4j Server makes `yue2` songs through, now refuses a request past the bounds
  its working memory is sized for, before it looks the model up, so that no song path relies on the server alone for
  them: a blank prompt or one longer than 2048 characters, lyrics longer than 8192, or a length outside 1 to 600
  seconds is an `IllegalArgumentException` worded as the server's 400 is. The server checks the prompt and lyrics with
  the same code.
