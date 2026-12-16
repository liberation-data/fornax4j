- A fine-tune pulled with `fornax pull` gets a short name to run it by in place of its long reference: its repo's
  name, made unique, or `--as NAME`. It works wherever a model's name does (commands, `fornax server -m`, the API's
  `model`), `fornax list` shows it beside the reference, and `fornax rm NAME` removes the set. The pull ends with
  `ready as "NAME"` and the command to run it. `FornaxHub.nameFineTune`, `fineTuneName` and `fineTuneNameRefusal` give
  the same to an app ([#931](https://github.com/liberation-data/fornax4j/issues/931)).
