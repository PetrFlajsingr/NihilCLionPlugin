# Commit schema test corpus

Every parser of NihilEngine commit messages (this plugin, the `commit-msg` hook, the changelog generator) must pass
these cases, so the grammar can't drift between them. The engine keeps the original in `tools/commit-schema/tests/`;
the plugin's copy is compared with it whenever `NIHIL_ENGINE_DIR` is set.

- `schema.toml`: the schema every case is checked against.
- `cases/<name>.txt`: a commit message, byte for byte.
- `cases/<name>.expected`: the problem codes the message must produce, one per line, sorted; empty when it's valid.

The codes cover what the hook checks, from the message alone. Rules that need the commit's files (`tested-required`,
`backend-coverage`, `scope-coverage`) are the plugin's and aren't part of the corpus.
